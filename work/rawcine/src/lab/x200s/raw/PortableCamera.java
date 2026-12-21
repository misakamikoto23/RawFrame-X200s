package lab.x200s.raw;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.*;
import android.hardware.camera2.*;
import android.hardware.camera2.params.*;
import android.media.*;
import android.os.*;
import android.util.*;
import android.view.Surface;
import java.io.*;
import java.text.SimpleDateFormat;
import java.util.*;
import org.json.JSONObject;
import static lab.x200s.raw.DeviceCatalog.*;

/** Standard Camera2 streams. A single in-flight still gives bounded memory and disk backpressure. */
final class PortableCamera {
    static final int HDR3=-3;
    static final int OPENING=0,READY=1,CAPTURING=2,RECORDING=3,ERROR=4,SAVING=5;
    interface Listener {
        void update(PortableCamera sender,int state,String status,Output photo,PortableVideo.Option movie,Size preview);
    }
    final Lens lens;
    final boolean video;
    private final Listener listener;
    private final HandlerThread worker=new HandlerThread("Portable Camera2");
    private final Handler h;
    private final Context app;
    private final SurfaceTexture texture;
    private final Surface display;
    private final List<Output> stills=new ArrayList<>();
    private final List<PortableVideo.Option> movies=new ArrayList<>();
    private int index,small,serial,shootNo,state,rotation,goal;
    private volatile boolean retired;
    private boolean disposed,lease,filming,preparing,waiting,isolated,finishing;
    private long lastFrame;
    private CameraDevice device;
    private CameraCaptureSession session;
    private ImageReader reader;
    private Image frame;
    private CaptureResult metadata;
    private TotalCaptureResult total;
    private boolean completed;
    private volatile PortableShot burst;
    private boolean shift,askOis;
    private Long fixedTime;
    private Integer fixedIso;
    private PortableVideo recorder;
    private final LogProfile profile;
    private PortableLog renderer;
    private final LinkedHashMap<Long,CaptureResult> results=new LinkedHashMap<>();
    private final ArrayDeque<Image> images=new ArrayDeque<>();
    private long firstLog,lastLog;
    private int logFrames;
    private CaptureResult metering;
    private ShiftBracket bracket;
    private String interrupted="";
    private Output output;
    private PortableVideo.Option option;
    private Size preview;
    private String movieId,actual="",message="";
    private volatile String lastError="";
    private int evSteps;
    private MeteringRectangle[] focus;
    private long focusToken;

    PortableCamera(Context context,SurfaceTexture t,Lens l,Output selected,PortableVideo.Option clip,
                   int ev,LogProfile curve,Listener ui){
        app=context.getApplicationContext();texture=t;display=new Surface(t);
        lens=l;listener=ui;video=clip!=null;output=selected;option=clip;evSteps=ev;
        profile=video?curve:null;
        if(video){
            movies.add(clip);
            if(profile==null&&!clip.hlg){
                // Only SDR may switch encoders. Neither Log nor HLG should turn into an SDR take.
                if(clip.hevc)for(PortableVideo.Option o:l.video)
                    if(!o.hevc&&o.width==clip.width&&o.height==clip.height)movies.add(o);
                for(PortableVideo.Option o:l.video)if(!movies.contains(o)&&(!o.hevc||clip.hevc)&&
                    (long)o.width*o.height<=(long)clip.width*clip.height)movies.add(o);
            }
        }else{
            stills.add(selected);
            for(Output o:l.outputs)if(o!=selected&&o.raw()==selected.raw())stills.add(o);
            if(selected.raw())for(Output o:l.outputs)if(!o.raw())stills.add(o);
        }
        worker.start();h=new Handler(worker.getLooper());
    }
    private void send(int s,String msg){
        state=s;
        if(!retired)listener.update(this,s,msg,output,option,preview);
    }
    static String why(Throwable t){
        String msg=t.getMessage();
        return msg==null||msg.isEmpty()?t.getClass().getSimpleName():msg;
    }
    private void fail(String reason){
        if(disposed)return;
        send(ERROR,reason);dispose();
    }
    @SuppressLint("MissingPermission")
    void open(){
        h.post(()->{
            if(retired||disposed)return;
            send(OPENING,"正在打开 "+lens.name);
            try{
                app.getSystemService(CameraManager.class).openCamera(lens.id,task->{if(!h.post(task))task.run();},new CameraDevice.StateCallback(){
                    @Override public void onOpened(CameraDevice d){
                        if(retired||disposed){d.close();return;}
                        device=d;configure();
                    }
                    @Override public void onDisconnected(CameraDevice d){d.close();fail("镜头已断开，请重试");}
                    @Override public void onError(CameraDevice d,int error){d.close();fail("镜头不可用 · "+error+"，可切换镜头");}
                });
                h.postDelayed(()->{if(!retired&&!disposed&&device==null)fail("镜头启动超时，请重试");},8000);
            }catch(Exception ex){fail("无法打开镜头 · "+why(ex));}
        });
    }
    private void stopSession(){
        serial++;shootNo++;waiting=false;
        results.clear();
        while(!images.isEmpty())images.remove().close();
        if(renderer!=null){renderer.close();renderer=null;}
        if(session!=null){
            try{session.stopRepeating();}catch(Exception ignored){}
            try{session.close();}catch(RuntimeException ignored){}
            session=null;
        }
        if(frame!=null){frame.close();frame=null;}
        if(reader!=null){reader.close();reader=null;}
    }
    private void configure(){
        if(retired||disposed||device==null)return;
        stopSession();final int token=serial;
        if(video)option=movies.get(index);else output=stills.get(index);
        double aspect=video?option.width/(double)option.height:output.size.getWidth()/(double)output.size.getHeight();
        List<Size> sizes=lens.previewSizes(aspect);
        preview=sizes.get(Math.min(small,sizes.size()-1));
        boolean rawSession=isolated&&burst!=null;
        boolean rawMovie=isolated&&profile!=null&&preparing;
        send(rawSession?CAPTURING:preparing?SAVING:OPENING,rawSession?"单路 RAW · 正在切换…":
            rawMovie?"双路取景不可用 · 尝试单路 RAW 录像":
            preparing?"正在准备 "+option.label():"正在匹配 "+(video?"视频预览":output.label()));
        try{
            texture.setDefaultBufferSize(preview.getWidth(),preview.getHeight());
            List<OutputConfiguration> configs=new ArrayList<>();
            if(!rawSession&&!rawMovie)configs.add(new OutputConfiguration(display));
            if(!video&&(!isolated||rawSession)){
                reader=ImageReader.newInstance(output.size.getWidth(),output.size.getHeight(),output.format,2);
                reader.setOnImageAvailableListener(r->onImage(token,r),h);
                configs.add(new OutputConfiguration(reader.getSurface()));
            }else if(preparing){
                recorder=new PortableVideo(app,option,rotation,movieId);
                if(profile!=null){
                    reader=ImageReader.newInstance(output.size.getWidth(),output.size.getHeight(),output.format,4);
                    reader.setOnImageAvailableListener(r->logImage(token,r),h);
                    configs.add(new OutputConfiguration(reader.getSurface()));
                }else{
                    configs.add(new OutputConfiguration(recorder.surface()));
                    if(option.hlg)PortableHlg.configure(lens.info,configs.get(0),configs.get(1));
                }
            }
            if(lens.physical!=null)for(OutputConfiguration cfg:configs)cfg.setPhysicalCameraId(lens.physical);
            waiting=true;
            device.createCaptureSession(new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,configs,
                task->{if(!h.post(task))task.run();},new CameraCaptureSession.StateCallback(){
                @Override public void onConfigured(CameraCaptureSession s){
                    if(token!=serial||disposed||retired){s.close();return;}
                    session=s;
                    if(rawSession){waiting=false;next();return;}
                    try{
                        repeat();
                    }catch(Exception ex){retry(token,why(ex));}
                }
                @Override public void onConfigureFailed(CameraCaptureSession s){
                    s.close();retry(token,"镜头拒绝这组输出",true);
                }
                @Override public void onReady(CameraCaptureSession s){
                    if(token==serial&&finishing&&!disposed)endMovie();
                }
            }));
            h.postDelayed(()->{if(waiting&&serial==token)retry(token,"取景启动超时");},5500);
        }catch(Exception|OutOfMemoryError ex){retry(token,why(ex));}
    }
    private void retry(int token,String reason){
        retry(token,reason,false);
    }
    private void retry(int token,String reason,boolean streamRejected){
        if(retired||disposed||serial!=token)return;
        lastError=reason;
        stopSession();
        if(isolated&&burst!=null){shotFailure(reason);return;}
        if(recorder!=null){recorder.discard();recorder=null;}
        int alternatives=lens.previewSizes(video?option.width/(double)option.height:
            output.size.getWidth()/(double)output.size.getHeight()).size();
        small++;
        if((isolated&&profile!=null)||small>=alternatives){
            small=0;
            if(profile!=null&&preparing&&!isolated&&streamRejected){
                isolated=true;h.post(this::configure);return;
            }
            if(!video&&output.raw()&&!isolated){
                isolated=true;h.post(this::configure);return;
            }
            isolated=false;index++;
            if(index>=(video?(preparing?movies.size():1):stills.size())){
                if(preparing){
                    preparing=false;releaseLease();index=0;message="录像启动失败 · "+reason;
                    h.post(this::configure);return;
                }
                fail("当前组合不可用 · "+reason+"，请切换镜头或模式");return;
            }
        }
        h.post(this::configure);
    }
    private void apply(CaptureRequest.Builder b){
        Range<Integer> range=lens.info.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
        if(evSteps!=0&&range!=null)b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,range.clamp(evSteps));
        if(video&&(preparing||filming)&&profile==null)b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,option.aeRange);
        int[] modes=lens.info.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        int desired=focus!=null?CaptureRequest.CONTROL_AF_MODE_AUTO:video?
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO:CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE;
        if(modes!=null)for(int m:modes)if(m==desired)b.set(CaptureRequest.CONTROL_AF_MODE,m);
        if(focus!=null)b.set(CaptureRequest.CONTROL_AF_REGIONS,focus);
    }
    private CaptureRequest.Builder liveRequest()throws Exception{
        CaptureRequest.Builder b=device.createCaptureRequest(recorder==null||profile!=null&&small>0?
                CameraDevice.TEMPLATE_PREVIEW:CameraDevice.TEMPLATE_RECORD);
        if(!(profile!=null&&isolated))b.addTarget(display);
        if(recorder!=null)b.addTarget(profile!=null?reader.getSurface():recorder.surface());
        apply(b);return b;
    }
    private void repeat()throws Exception{
        final int token=serial;
        session.setRepeatingRequest(liveRequest().build(),new CameraCaptureSession.CaptureCallback(){
            @Override public void onCaptureCompleted(CameraCaptureSession s,CaptureRequest req,TotalCaptureResult r){
                if(token!=serial||retired||disposed)return;
                if(profile!=null&&(filming||preparing)){
                    if(!finishing)logResult(token,r);
                    return;
                }
                if(!video)metering=metadataFor(r);
                lastFrame=SystemClock.elapsedRealtime();
                if(!waiting)return;
                waiting=false;
                if(preparing){
                    try{recorder.start();}
                    catch(Exception e){retry(token,why(e));return;}
                    preparing=false;filming=true;send(RECORDING,(index>0?"已回退 · ":"")+option.label());
                    guard();return;
                }
                String note=message;message="";
                if(note.isEmpty()&&isolated)note="单路 RAW · 拍摄时暂时停止取景";
                if(note.isEmpty()&&index>0&&!video)
                    note=output.raw()?"已切换到可用 RAW 尺寸":"RAW 组合不可用，当前为 JPEG";
                send(READY,note);
            }
            @Override public void onCaptureFailed(CameraCaptureSession s,CaptureRequest r,CaptureFailure f){
                if(token==serial&&waiting)retry(token,"请求失败",true);
            }
        },h);
    }
    private CaptureResult metadataFor(TotalCaptureResult r){
        return lens.physical==null?r:r.getPhysicalCameraResults().get(lens.physical);
    }
    private void logResult(int token,TotalCaptureResult r){
        try{
            CaptureResult m=metadataFor(r);
            Long ns=m==null?null:m.get(CaptureResult.SENSOR_TIMESTAMP);
            if(ns==null)throw new IOException("缺少该镜头的 RAW 时间戳");
            results.put(ns,m);
            if(results.size()>12)results.remove(results.keySet().iterator().next());
            logPair(token);
        }catch(Exception|OutOfMemoryError e){logFailure(token,e);}
    }
    private void logImage(int token,ImageReader r){
        if(token!=serial||disposed||retired||r!=reader||finishing)return;
        try{
            Image next=r.acquireLatestImage();
            if(next==null)return;
            images.add(next);
            if(images.size()>2)images.remove().close();
            logPair(token);
        }catch(Exception|OutOfMemoryError e){logFailure(token,e);}
    }
    private void logPair(int token)throws Exception{
        // Both callback orders occur in practice. Never reuse a neighbouring frame's WB or black level.
        while(!images.isEmpty()){
            long time=images.element().getTimestamp();
            CaptureResult r=results.remove(time);
            if(r==null){
                if(images.size()<2||!results.containsKey(images.getLast().getTimestamp()))return;
                images.remove().close();continue;
            }
            boolean first=preparing;
            try(Image im=images.remove()){
                if(first){
                    renderer=new PortableLog(recorder.surface(),lens.info,output.format,
                        output.size.getWidth(),output.size.getHeight(),option.width,option.height,profile.ordinal());
                    recorder.start();
                }
                if(!first&&time<=lastLog)continue;
                renderer.render(im,r);
            }
            lastFrame=SystemClock.elapsedRealtime();lastLog=time;logFrames++;
            if(first){
                firstLog=time;preparing=waiting=false;filming=true;
                send(RECORDING,(isolated?"单路 RAW · 取景已暂停\n":"")+profile.label+" · 8 位 · "+option.label());guard();
            }
        }
    }
    private void logFailure(int token,Throwable e){
        if(serial!=token||retired||disposed||finishing)return;
        lastError=why(e);
        if(preparing)retry(token,"Log 启动失败 · "+lastError);
        else if(filming){interrupted="Log 中止 · "+lastError;requestEnd();}
    }
    private ShiftBracket planHdr(int stops)throws IOException{
        if(!lens.canHdr(output))throw new IOException(lens.hdrReason());
        Long t=metering==null?null:metering.get(CaptureResult.SENSOR_EXPOSURE_TIME);
        Integer iso=metering==null?null:metering.get(CaptureResult.SENSOR_SENSITIVITY);
        if(t==null||iso==null)throw new IOException("请等待该镜头返回快门和 ISO 后重试");
        Range<Long> times=lens.info.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        Range<Integer> gains=lens.info.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        return new ShiftBracket(t,iso,times.getLower(),times.getUpper(),
            lens.info.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION),gains.getLower(),gains.getUpper(),stops);
    }
    void ev(int steps){h.post(()->{
        if(disposed||state!=READY)return;
        evSteps=steps;metering=null;
        try{repeat();}catch(Exception e){evSteps=0;send(READY,"镜头不接受该曝光补偿");}
    });}
    void focus(float x,float y){h.post(()->{
        if(disposed||state!=READY)return;
        try{
            Rect r=lens.info.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            Integer max=lens.info.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
            if(r==null||max==null||max<1){send(READY,"当前镜头不支持区域对焦");return;}
            int side=Math.max(1,Math.min(r.width(),r.height())/9);
            int a=r.left+Math.min(r.width()-side,Math.max(0,Math.round(x*r.width())-side/2));
            int b=r.top+Math.min(r.height()-side,Math.max(0,Math.round(y*r.height())-side/2));
            focus=new MeteringRectangle[]{new MeteringRectangle(a,b,side,side,900)};
            CaptureRequest.Builder request=liveRequest();
            request.set(CaptureRequest.CONTROL_AF_TRIGGER,CaptureRequest.CONTROL_AF_TRIGGER_START);
            session.capture(request.build(),null,h);repeat();
            long id=++focusToken;
            h.postDelayed(()->{
                if(focusToken!=id||disposed)return;
                focus=null;if(state==READY)try{repeat();}catch(Exception ignored){}
            },3000);
        }catch(Exception e){focus=null;send(READY,"镜头不接受区域对焦");}
    });}
    void shoot(int degrees,int count){shoot(degrees,count,1);}
    void shoot(int degrees,int count,int stops){
        h.post(()->{
            if(retired||disposed||state!=READY)return;
            if(!RawHistory.beginWrite()){send(READY,"请等待清理完成");return;}
            lease=true;rotation=degrees;actual="";
            try{
                if(Take.root(app).getUsableSpace()<256L*1024*1024)throw new IOException("存储空间不足");
                if(hot())throw new IOException("设备温度过高，请先降温");
                if(video){
                    logFrames=0;firstLog=lastLog=0;interrupted="";
                    movieId="RFVIDEO_"+new SimpleDateFormat("yyyyMMdd_HHmmss_SSS",Locale.US).format(new Date())
                        +(profile!=null?"_"+profile.name():option.hlg?"_HLG10":"");
                    preparing=true;configure();
                }else{
                    // Negative counts are computational stills. Positive 16 remains an originals-only burst.
                    shift=count<0&&ShiftBracket.valid(-count);
                    goal=shift?-count:count==HDR3?3:output.raw()?count:1;
                    bracket=count==HDR3?planHdr(1):shift&&goal==ShiftBracket.HDR?planHdr(stops):null;
                    fixedTime=null;fixedIso=null;askOis=shift;
                    if(shift){
                        if(!lens.canShift(output,goal))throw new IOException("所选 RAW 与超分档位不匹配");
                        long need=PortableShift.bytes(output.size.getWidth(),output.size.getHeight(),goal);
                        if(Take.root(app).getUsableSpace()<need+(256L<<20))
                            throw new IOException("超分空间不足 · 请预留 "+(256+(need>>20)+1)+" MiB");
                        if(bracket==null&&lens.manual&&metering!=null){
                            fixedTime=metering.get(CaptureResult.SENSOR_EXPOSURE_TIME);
                            fixedIso=metering.get(CaptureResult.SENSOR_SENSITIVITY);
                        }
                    }
                    burst=new PortableShot(app,lens.info,lens.key,output.format,output.size.getWidth(),output.size.getHeight(),degrees);
                    if(shift)burst.beginShift(lens,degrees,goal,bracket==null?1:bracket.stops,h,progress->send(SAVING,progress));
                    else if(bracket!=null)burst.beginHdr(degrees);
                    if(isolated)configure();else next();
                }
            }catch(Exception|OutOfMemoryError ex){endBurst(why(ex));}
        });
    }
    private void next(){
        if(retired||disposed||burst==null)return;
        if(hot()){endBurst("温度过高");return;}
        final int n=++shootNo;
        completed=false;metadata=null;total=null;
        int lane=burst.saved%3;
        send(CAPTURING,shift||bracket!=null?(bracket!=null?"HDR ":"")+(shift?"超分":"")+" · 请持稳  "+
            (burst.saved+1)+" / "+goal+(bracket==null?"":"  ·  "+(lane==2?"+":"")+bracket.ev[lane]+" EV"):
            "已保存 "+burst.saved+(goal>0?" / "+goal:"")+" 张  "+actual);
        try{
            CaptureRequest.Builder b=device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            b.addTarget(reader.getSurface());apply(b);
            if(bracket!=null||fixedTime!=null&&fixedIso!=null){
                b.set(CaptureRequest.CONTROL_AE_MODE,CaptureRequest.CONTROL_AE_MODE_OFF);
                b.set(CaptureRequest.FLASH_MODE,CaptureRequest.FLASH_MODE_OFF);
                b.set(CaptureRequest.SENSOR_SENSITIVITY,bracket!=null?bracket.iso:fixedIso);
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME,bracket!=null?bracket.shutter[lane]:fixedTime);
                long duration=bracket!=null?bracket.duration:Math.min(
                    lens.info.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION),
                    Math.max(33_333_333L,fixedTime+1_000_000L));
                b.set(CaptureRequest.SENSOR_FRAME_DURATION,duration);
            }else if(shift&&Boolean.TRUE.equals(lens.info.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE))){
                b.set(CaptureRequest.CONTROL_AE_LOCK,true);
            }
            if(!output.raw())b.set(CaptureRequest.JPEG_ORIENTATION,rotation);
            session.capture(burst.request(b,askOis),new CameraCaptureSession.CaptureCallback(){
                @Override public void onCaptureCompleted(CameraCaptureSession s,CaptureRequest q,TotalCaptureResult r){
                    if(n!=shootNo||burst==null||retired)return;
                    total=r;metadata=metadataFor(r);
                    completed=true;pair();
                }
                @Override public void onCaptureFailed(CameraCaptureSession s,CaptureRequest r,CaptureFailure f){
                    if(n==shootNo&&burst!=null)shotFailure("镜头拒绝拍摄请求");
                }
            },h);
            h.postDelayed(()->{
                if(shootNo==n&&burst!=null){
                    if(frame!=null){metadata=null;completed=true;pair();}
                    else shotFailure("等待原片超时");
                }
            },bracket==null?6500L:Math.max(6500L,3000L+bracket.duration/500000L));
        }catch(Exception ex){shotFailure(why(ex));}
    }
    private void shotFailure(String reason){
        lastError=reason;
        if(shift&&askOis&&burst!=null&&frame==null&&session!=null){
            // Statistics are optional. Replace the reader before retrying to exclude any stale image.
            askOis=false;
            if(burst.saved==0){isolated=true;configure();return;}
        }
        if(!isolated&&output.raw()&&burst!=null&&burst.saved==0&&frame==null){
            isolated=true;configure();return;
        }
        if(output.raw()&&burst!=null&&burst.saved==0&&index+1<stills.size()){
            // The original shutter press never silently turns into a JPEG or a different RAW size.
            index++;small=0;isolated=false;
            reason="拍摄失败，已改选 "+stills.get(index).label()+"，请重新按快门";
        }
        endBurst(reason);
    }
    private void onImage(int token,ImageReader r){
        if(token!=serial||retired||disposed||r!=reader)return;
        try{
            Image image=r.acquireNextImage();if(image==null)return;
            if(frame!=null||burst==null){image.close();return;}
            frame=image;pair();
        }catch(Exception ex){endBurst(why(ex));}
    }
    private void pair(){
        if(frame==null||!completed||burst==null)return;
        shootNo++;
        try(Image im=frame){
            frame=null;
            actual=burst.save(im,metadata);
            if(shift)burst.addShift(im,metadata,total);
            else if(bracket!=null)burst.addHdr(im,metadata,bracket);
        }catch(Exception|OutOfMemoryError e){endBurst(why(e));return;}
        if(shift&&burst.saved==goal){
            send(SAVING,"已保存 "+goal+" 张原片 · 正在配准超分…");
            stopSession();
            try{
                if(retired||hot())throw new IOException("退出拍摄或设备温度过高");
                actual=burst.finishShift();
            }catch(Exception|OutOfMemoryError e){endBurst("超分未完成 · "+why(e));return;}
        }else if(!shift&&bracket!=null&&burst.saved==3){
            send(SAVING,"3 张原片已保存 · 正在对齐并融合 HDR…");
            try{
                if(retired||hot())throw new IOException("退出拍摄或设备温度过高");
                actual=burst.finishHdr();
            }catch(Exception|OutOfMemoryError e){endBurst("HDR 未完成 · "+why(e));return;}
        }
        if(goal>0&&burst.saved>=goal)endBurst("");else h.post(this::next);
    }
    private boolean hot(){
        return app.getSystemService(PowerManager.class).getCurrentThermalStatus()>=PowerManager.THERMAL_STATUS_CRITICAL;
    }
    private void guard(){
        final int token=serial;
        h.postDelayed(()->{
            if(token!=serial||!filming||retired||finishing)return;
            try{
                if(!recorder.error().isEmpty()||SystemClock.elapsedRealtime()-lastFrame>4500L||hot()||Take.root(app).getUsableSpace()<160L*1024*1024){
                    interrupted=recorder.error().isEmpty()?"因断流、高温或空间不足停止":recorder.error();
                    requestEnd();return;
                }
            }catch(IOException e){endMovie();return;}
            guard();
        },1500);
    }
    private void releaseLease(){if(lease){RawHistory.endWrite();lease=false;}}
    private void endBurst(String reason){
        shootNo++;
        if(frame!=null){frame.close();frame=null;}
        int n=burst==null?0:burst.saved;
        if(burst!=null)try{burst.finish(reason);}catch(Exception e){reason+=" · 报告未写完";}
        burst=null;bracket=null;shift=false;fixedTime=null;fixedIso=null;releaseLease();
        if(disposed||retired)return;
        String msg=(n>0?"已保存 "+n+" 张 "+actual+"  ":"")+reason;
        if((reason.isEmpty()&&!isolated&&session!=null)||video)send(READY,msg);
        else{message=msg;configure();}
    }
    private void requestEnd(){
        if(finishing)return;
        if(!filming||session==null){endMovie();return;}
        finishing=true;send(SAVING,"正在封装录像…");
        int token=serial;
        try{session.stopRepeating();}
        catch(Exception e){endMovie();return;}
        h.postDelayed(()->{if(token==serial&&finishing)endMovie();},1300);
    }
    private void endMovie(){
        finishing=false;
        if(!disposed)send(SAVING,"正在封装录像…");
        boolean neutral=renderer!=null&&renderer.usedNeutral,forward=renderer!=null&&renderer.usedForward;
        stopSession();
        if(filming){
            try{
                android.net.Uri saved=recorder.finish();
                String mode=profile!=null?profile.label:option.hlg?"HLG10":"SDR";
                message=(interrupted.isEmpty()?"":interrupted+"\n")+"已存至相册 · "+(option.hlg?"":mode+" · ")+option.label();
                try{
                    File dir=new File(MovieTake.reports(app),movieId);
                    if(!dir.mkdir())throw new IOException();
                    JSONObject info=new JSONObject().put("version","1.15.0").put("id",movieId).put("cameraId",lens.key)
                        .put("codec",option.hevc?"HEVC":"H.264").put("width",option.width).put("height",option.height)
                        .put("targetFps",option.fps).put("targetBitrate",recorder.bitrate()).put("rotation",rotation)
                        .put("profile",mode).put("uri",saved.toString()).put("interrupted",interrupted);
                    if(profile!=null){
                        info.put("gamut",profile.gamut).put("rgbInputBits",8).put("colorRange",recorder.colorRange())
                            .put("raw",output.key()).put("rendered",logFrames).put("firstSensorNs",firstLog)
                            .put("usedNeutral",neutral).put("usedForwardMatrix",forward).put("rawOnly",isolated)
                            .put("lastSensorNs",lastLog).put("monitorLutBaked",false);
                        if(lastLog>firstLog)info.put("renderFps",(logFrames-1)*1e9/(lastLog-firstLog));
                    }
                    MovieTake.json(dir,"movie.json",info);
                }catch(Exception e){message+=" · 报告未保存";}
            }catch(Exception e){message="录像未保存 · "+why(e);}
        }else if(recorder!=null)recorder.discard();
        recorder=null;filming=preparing=isolated=false;releaseLease();
        if(!disposed&&!retired)configure();
    }
    void stop(){h.post(()->{
        if(filming||preparing)requestEnd();
        else if(burst!=null){
            // Drop any outstanding request and retire its reader before allowing a new burst.
            endBurst("已停止");
        }
    });}
    String diagnostic(){return lastError;}
    void replace(Runnable after){
        retired=true;
        if(!h.post(()->{dispose();after.run();}))after.run();
    }
    void close(){
        retired=true;
        PortableShot pending=burst;
        if(pending!=null)pending.cancelShift();
        h.post(this::dispose);
    }
    private void dispose(){
        if(disposed)return;
        disposed=true;
        if(filming||preparing)endMovie();
        if(burst!=null)endBurst("已离开拍摄页面");
        releaseLease();stopSession();
        if(device!=null){device.close();device=null;}
        display.release();worker.quitSafely();
    }
}
