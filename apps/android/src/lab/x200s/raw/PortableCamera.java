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

/** Standard Camera2 streams. An ordered RAW window overlaps exposure, callbacks and a single disk writer. */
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
    private boolean completed,serialFallback,lowMemory;
    private int speedMode=RawWindow.AUTO,readerDepth=1;
    private Pipeline pipeline;
    private boolean released;
    private Runnable afterRelease;
    private String fallbackReason="";
    void speed(int mode,boolean lowRam){
        speedMode=mode;lowMemory=lowRam;
    }

    private volatile PortableShot burst;
    private volatile long meteredNs;
    private long captureStarted;
    private String budgetKey;
    long meteredNs(){return meteredNs;}
    PortableShot activeShot(){return burst;}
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
    private volatile int requestedEv;
    interface Hud {
        void focus(PortableCamera source,int status,boolean center);
        void monitor(PortableCamera source,boolean available,boolean raw,String note);
        void exposureRejected(PortableCamera source,int previous);
    }
    private Hud hud;
    private int look;
    private PortableMonitor monitor;
    private Surface displayTarget;
    private MeteringRectangle[] focus;
    private long focusToken;
    private boolean tapping,scanning;
    private Float lockedDistance;
    private Runnable afterFocus;
    private Rect liveCrop;
    private int tapMode=-1;
    private float tapX,tapY;
    private boolean refocusOnRecord;
    private void recordStarted(String note){
        send(RECORDING,note);guard();
        if(refocusOnRecord){
            refocusOnRecord=false;
            if(!isolated||monitor!=null&&monitor.rawActive())focus(tapX,tapY);
        }
    }
    void hud(Hud ui,int id){hud=ui;look=id;}
    Surface previewDisplay(){return display;}
    void look(int id){h.post(()->{
        if(retired||disposed||monitor==null)return;
        look=id;monitor.look(id);
    });}
    private void monitorStatus(String note){
        if(hud!=null&&!retired&&!disposed)hud.monitor(this,monitor!=null&&monitor.available(),
            monitor!=null&&monitor.rawActive(),note);
    }
    private void monitorError(String reason){
        if(retired||disposed)return;
        monitorStatus(reason);
        if(state==READY&&monitor!=null&&!monitor.available()&&displayTarget!=display)configure();
    }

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
        serial++;shootNo++;waiting=false;liveCrop=null;
        if(burst==null){clearFocus();afterFocus=null;}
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
            if(monitor==null&&hud!=null)monitor=new PortableMonitor(texture,display,lens.angle,lens.front,profile,look,
                reason->h.post(()->monitorError(reason)));
            displayTarget=display;
            if(!rawSession){
                if(monitor!=null)displayTarget=monitor.prepare(preview.getWidth(),preview.getHeight());
                else texture.setDefaultBufferSize(preview.getWidth(),preview.getHeight());
                monitorStatus("");
            }
            List<OutputConfiguration> configs=new ArrayList<>();
            if(!rawSession&&!rawMovie)configs.add(new OutputConfiguration(displayTarget));
            if(!video&&(!isolated||rawSession)){
                readerDepth=depth();
                reader=ImageReader.newInstance(output.size.getWidth(),output.size.getHeight(),output.format,readerDepth+1);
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
                    if(rawSession){waiting=false;startStills();return;}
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
        // A combination failure need not mean the GPU preview is unsupported.
        // Give single-stream RAW a chance without permanently disabling monitoring.
        if(monitor!=null&&displayTarget!=null&&displayTarget!=display&&
                (video&&!isolated&&!(profile!=null&&preparing)||!video&&isolated&&burst==null)&&
                (streamRejected||reason.equals("取景启动超时"))){
            if(recorder!=null){recorder.discard();recorder=null;}
            if(monitor.bypass(reason)){h.post(this::configure);return;}
        }
        if(!video&&readerDepth>1&&!serialFallback&&(!isolated||burst!=null)){
            serialFallback=true;fallbackReason=reason;h.post(this::configure);return;
        }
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
        if(lockedDistance!=null){
            b.set(CaptureRequest.CONTROL_AF_MODE,CaptureRequest.CONTROL_AF_MODE_OFF);
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE,lockedDistance);
            return;
        }
        int mode=tapping?tapMode:PortableFocus.mode(modes,video,false);
        if(mode>=0)b.set(CaptureRequest.CONTROL_AF_MODE,mode);
        if(tapping)b.set(CaptureRequest.CONTROL_AF_TRIGGER,CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
        if(focus!=null)b.set(CaptureRequest.CONTROL_AF_REGIONS,focus);
    }
    private CaptureRequest.Builder liveRequest()throws Exception{
        CaptureRequest.Builder b=device.createCaptureRequest(recorder==null||profile!=null&&small>0?
                CameraDevice.TEMPLATE_PREVIEW:CameraDevice.TEMPLATE_RECORD);
        if(!(profile!=null&&isolated))b.addTarget(displayTarget);
        if(recorder!=null)b.addTarget(profile!=null?reader.getSurface():recorder.surface());
        apply(b);return b;
    }
    private void repeat()throws Exception{
        session.setRepeatingRequest(liveRequest().build(),liveCallback(focusToken),h);
    }
    private CameraCaptureSession.CaptureCallback liveCallback(long afId){
        final int token=serial;
        return new CameraCaptureSession.CaptureCallback(){
            @Override public void onCaptureCompleted(CameraCaptureSession s,CaptureRequest req,TotalCaptureResult r){
                if(token!=serial||retired||disposed)return;
                CaptureResult m=metadataFor(r);
                if(afId==focusToken){
                    liveCrop=m==null?null:m.get(CaptureResult.SCALER_CROP_REGION);
                    if(!video){
                        metering=m;
                        Long time=m==null?null:m.get(CaptureResult.SENSOR_EXPOSURE_TIME);
                        meteredNs=time==null?0:time;
                    }
                    checkFocus(afId,m,r);
                }
                if(profile!=null&&(filming||preparing)){
                    if(!finishing)logResult(token,r);
                    return;
                }
                lastFrame=SystemClock.elapsedRealtime();
                if(!waiting)return;
                waiting=false;
                if(preparing){
                    try{recorder.start();}
                    catch(Exception e){retry(token,why(e));return;}
                    preparing=false;filming=true;recordStarted((index>0?"已回退 · ":"")+option.label());
                    return;
                }
                String note=message;message="";
                if(note.isEmpty()&&isolated)note="单路 RAW · 拍摄时暂时停止取景";
                if(note.isEmpty()&&index>0&&!video)
                    note=output.raw()?"已切换到可用 RAW 尺寸":"RAW 组合不可用，当前为 JPEG";
                send(READY,note);
            }
            @Override public void onCaptureFailed(CameraCaptureSession s,CaptureRequest r,CaptureFailure f){
                if(token!=serial||retired||disposed)return;
                if(waiting)retry(token,"请求失败",true);
                else triggerFailed(afId);
            }
        };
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
                    if(monitor!=null&&monitor.available())renderer.monitor(monitor);
                    recorder.start();
                }
                if(!first&&time<=lastLog)continue;
                renderer.render(im,r);
            }
            lastFrame=SystemClock.elapsedRealtime();lastLog=time;logFrames++;
            if(first){
                firstLog=time;preparing=waiting=false;filming=true;
                monitorStatus("");
                recordStarted((isolated&&(monitor==null||!monitor.rawActive())?"单路 RAW · 取景已暂停\n":"")+profile.label+" · 8 位 · "+option.label());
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
    private final Runnable applyExposure=()->{
        if(retired||disposed||state!=READY||requestedEv==evSteps)return;
        int previous=evSteps;
        evSteps=requestedEv;
        metering=null;
        meteredNs=0;
        try{repeat();}
        catch(Exception e){
            evSteps=previous;
            if(hud!=null)hud.exposureRejected(this,previous);
            send(READY,"镜头不接受该曝光补偿");
        }
    };
    void ev(int steps){
        requestedEv=steps;
        h.removeCallbacks(applyExposure);
        h.post(applyExposure);
    }
    private void focusStatus(int status){
        if(hud!=null&&!retired&&!disposed)hud.focus(this,status,focus==null);
    }
    private void clearFocus(){
        focusToken++;tapping=scanning=false;focus=null;tapMode=-1;
        focusStatus(PortableFocus.HIDE);
    }
    private boolean focusLive(){
        return !retired&&!disposed&&session!=null&&!finishing&&(state==READY||state==RECORDING);
    }
    private void endScan(int status){
        if(!scanning)return;
        scanning=false;
        focusStatus(status);
        long id=focusToken;
        h.postDelayed(()->releaseFocus(id),status==PortableFocus.LOCKED?4200L:1800L);
        if(afterFocus!=null){Runnable queued=afterFocus;afterFocus=null;queued.run();}
    }
    private void releaseFocus(long id){
        if(focusToken!=id||retired||disposed||!tapping)return;
        // The shutter may have started an extended series. Never change AF mid-series.
        if(burst!=null||preparing||waiting){
            h.postDelayed(()->releaseFocus(id),400);return;
        }
        if(focusLive())try{trigger(CaptureRequest.CONTROL_AF_TRIGGER_CANCEL,-1);}catch(Exception ignored){}
        clearFocus();
        if(focusLive())try{repeat();}catch(Exception ex){lastError=why(ex);}
    }
    private void checkFocus(long id,CaptureResult m,TotalCaptureResult logical){
        if(id!=focusToken||!scanning)return;
        Integer af=m==null?null:m.get(CaptureResult.CONTROL_AF_STATE);
        if(af==null)af=logical.get(CaptureResult.CONTROL_AF_STATE);
        if(af==null)return;
        if(af==CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED)endScan(PortableFocus.LOCKED);
        else if(af==CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED)endScan(PortableFocus.MISSED);
    }
    private void trigger(int action,long id)throws Exception{
        CaptureRequest.Builder b=liveRequest();
        b.set(CaptureRequest.CONTROL_AF_TRIGGER,action);
        // One-shot Log requests also target RAW. Route their metadata to the same timestamp matcher.
        session.capture(b.build(),liveCallback(id),h);
    }
    private void triggerFailed(long id){
        if(!scanning||focusToken!=id||!focusLive())return;
        if(focus!=null){focus=null;startFocus();return;}
        endScan(PortableFocus.REJECTED);
        releaseFocus(id);
    }
    private void startFocus(){
        long id=++focusToken;
        tapping=scanning=true;
        focusStatus(PortableFocus.SCANNING);
        try{
            try{trigger(CaptureRequest.CONTROL_AF_TRIGGER_CANCEL,-1);}catch(Exception ignored){}
            trigger(CaptureRequest.CONTROL_AF_TRIGGER_START,id);
            repeat();
            h.postDelayed(()->{
                if(id==focusToken&&scanning&&!disposed&&!retired)endScan(PortableFocus.TIMEOUT);
            },2300L);
        }catch(Exception ex){lastError=why(ex);triggerFailed(id);}
    }
    void focus(float x,float y){h.post(()->{
        if(!focusLive()||preparing||waiting||afterFocus!=null)return;
        if(isolated&&profile!=null&&filming&&(monitor==null||!monitor.rawActive())){
            focusStatus(PortableFocus.REJECTED);return;
        }
        int[] modes=lens.info.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        tapMode=PortableFocus.mode(modes,video,true);
        if(tapMode<0){focusStatus(PortableFocus.FIXED);return;}
        tapX=x;tapY=y;focus=null;
        Rect r=lens.info.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        Integer max=lens.info.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
        if(r!=null&&max!=null&&max>0){
            int left=r.left,top=r.top,right=r.right,bottom=r.bottom;
            if(liveCrop!=null&&liveCrop.width()>0&&liveCrop.height()>0){
                left=Math.max(left,liveCrop.left);top=Math.max(top,liveCrop.top);
                right=Math.min(right,liveCrop.right);bottom=Math.min(bottom,liveCrop.bottom);
            }
            int[] area=PortableFocus.region(x,y,left,top,right-left,bottom-top,preview.getWidth(),preview.getHeight());
            if(area!=null)focus=new MeteringRectangle[]{
                new MeteringRectangle(area[0],area[1],area[2],area[2],1000)};
        }
        startFocus();
    });}
    private Float holdDistance(){
        if(metering==null||lens.physical!=null||!PortableFocus.has(
                lens.info.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES),CaptureRequest.CONTROL_AF_MODE_OFF))return null;
        try{
            Integer state=metering.get(CaptureResult.CONTROL_AF_STATE);
            Float limit=lens.info.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
            Float d=metering.get(CaptureResult.LENS_FOCUS_DISTANCE);
            if(state==null||state!=CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED&&
                    state!=CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED||limit==null||limit<=0||
                    d==null||!Float.isFinite(d)||d<0||d>limit)return null;
            if(lens.info.getAvailableCaptureRequestKeys().contains(CaptureRequest.LENS_FOCUS_DISTANCE))return d;
        }catch(RuntimeException ignored){}
        return null;
    }
    void shoot(int degrees,int count){shoot(degrees,count,1);}
    void shoot(int degrees,int count,int stops){
        h.post(()->{
            if(retired||disposed||state!=READY)return;
            if(scanning){
                if(afterFocus==null){
                    afterFocus=()->shoot(degrees,count,stops);
                    // Keep READY internally so focus callbacks remain valid until the deferred shoot.
                    listener.update(this,SAVING,"正在等镜头对焦…",output,option,preview);
                }
                return;
            }
            if(!RawHistory.beginWrite()){send(READY,"请等待清理完成");return;}
            lease=true;rotation=degrees;actual="";
            try{
                if(Take.root(app).getUsableSpace()<CaptureBudget.RESERVE)throw new IOException("存储空间不足");
                if(hot())throw new IOException("设备温度过高，请先降温");
                if(video){
                    refocusOnRecord=tapping;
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
                        if(Take.root(app).getUsableSpace()<need+CaptureBudget.RESERVE)
                            throw new IOException("超分空间不足 · 请预留 "+CaptureBudget.bytes(need+CaptureBudget.RESERVE));
                        if(bracket==null&&lens.manual&&metering!=null){
                            fixedTime=metering.get(CaptureResult.SENSOR_EXPOSURE_TIME);
                            fixedIso=metering.get(CaptureResult.SENSOR_SENSITIVITY);
                        }
                    }
                    captureStarted=SystemClock.elapsedRealtime();
                    budgetKey=CaptureBudget.timingKey(lens.key,output.key(),count,stops,speedMode);
                    burst=new PortableShot(app,lens.info,lens.key,output.format,output.size.getWidth(),output.size.getHeight(),degrees);
                    if(shift)burst.beginShift(lens,goal,bracket==null?1:bracket.stops,h);
                    else if(bracket!=null)burst.beginHdr();
                    if(shift||bracket!=null){
                        lockedDistance=holdDistance();
                        if(lockedDistance!=null&&!isolated){
                            // Interleaved preview requests must hold the same focus as the stills.
                            try{repeat();}catch(Exception e){lockedDistance=null;}
                        }
                    }
                    if(isolated)configure();else startStills();
                }
            }catch(Exception|OutOfMemoryError ex){endBurst(why(ex));}
        });
    }
    private CaptureRequest stillRequest(int lane,Object tag)throws Exception{
        CaptureRequest.Builder b=device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
        b.addTarget(reader.getSurface());apply(b);
        if(bracket!=null||fixedTime!=null&&fixedIso!=null){
            b.set(CaptureRequest.CONTROL_AE_MODE,CaptureRequest.CONTROL_AE_MODE_OFF);
            b.set(CaptureRequest.FLASH_MODE,CaptureRequest.FLASH_MODE_OFF);
            b.set(CaptureRequest.SENSOR_SENSITIVITY,bracket!=null?bracket.iso:fixedIso);
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME,bracket!=null?bracket.shutter[lane]:fixedTime);
            long ns=bracket!=null?bracket.shutter[lane]:fixedTime;
            long duration=RawWindow.duration(lens.minFrameNs(output),
                lens.info.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION),ns);
            b.set(CaptureRequest.SENSOR_FRAME_DURATION,duration);
        }else if(shift&&Boolean.TRUE.equals(lens.info.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE))){
            b.set(CaptureRequest.CONTROL_AE_LOCK,true);
        }
        if(!output.raw())b.set(CaptureRequest.JPEG_ORIENTATION,rotation);
        if(tag!=null)b.setTag(tag);
        return burst.request(b,askOis);
    }
    private int depth(){
        if(video||!output.raw()||serialFallback)return 1;
        return RawWindow.depth(speedMode,DeviceCatalog.pixels(output.size),Runtime.getRuntime().maxMemory(),lowMemory);
    }
    private void startStills(){
        if(retired||disposed||burst==null)return;
        int depth=goal==0?readerDepth:Math.min(readerDepth,goal);
        try{
            burst.queueInfo(speedMode,depth,lens.minFrameNs(output),lens.stallNs(output),fallbackReason);
            if(depth==1||!output.raw()){next();return;}
            pipeline=new Pipeline(depth);
            pipeline.start();
        }catch(Exception|OutOfMemoryError e){
            if(pipeline!=null)pipeline.reject(why(e));
            else endBurst(why(e));
        }
    }
    // All state transitions run on h. Only the writer accesses the DNG/cache
    // while a pair is in flight. Its ImageReader stays alive through acknowledgement.
    private final class Pipeline extends CameraCaptureSession.CaptureCallback {
        private final RawWindow<Image,TotalCaptureResult> queue;
        private final HandlerThread disk=new HandlerThread("RAW sequential writer");
        private final PortableShot target=burst;
        private final int depth;
        private final long deadline;
        private Handler writer;
        private long lastProgress;
        private boolean stopping,retrySingle,started;
        private String reason="";
        Pipeline(int capacity){
            depth=capacity;queue=new RawWindow<>(depth,goal);
            long shutter=bracket!=null?bracket.duration:fixedTime!=null?fixedTime:0L;
            long frameMs=Math.max(shutter,lens.minFrameNs(output))/1_000_000L+
                Math.max(0L,lens.stallNs(output))/1_000_000L;
            deadline=Math.max(2500L,1500L+Math.min(120000L,frameMs)*3);
        }
        void start()throws Exception{
            disk.start();started=true;writer=new Handler(disk.getLooper());
            lastProgress=SystemClock.elapsedRealtime();
            send(CAPTURING,(shift?"超分 · ":bracket!=null?"HDR · ":"")+"连拍 "+depth+" 帧队列 · 请持稳");
            submit();
            h.postDelayed(this::check,deadline);
        }
        private void check(){
            if(this!=pipeline||stopping||retired||disposed)return;
            long elapsed=SystemClock.elapsedRealtime()-lastProgress;
            if(!queue.writing()&&elapsed>=deadline){reject("RAW 图像和时间戳配对超时");return;}
            h.postDelayed(this::check,queue.writing()?deadline:Math.max(50L,deadline-elapsed));
        }
        private void submit()throws Exception{
            if(stopping||retired||disposed)return;
            int count=queue.available();
            if(count<=0)return;
            List<CaptureRequest> batch=new ArrayList<>(count);
            for(int j=0;j<count;j++){
                RawWindow.Slot<TotalCaptureResult> slot=queue.reserve();
                batch.add(stillRequest(slot.index%3,slot));
            }
            // First submit a contiguous burst, then replenish every available
            // slot as writes finish. No fixed inter-frame delay or 30 fps limit.
            if(batch.size()==1)session.capture(batch.get(0),this,h);
            else session.captureBurst(batch,this,h);
        }
        @SuppressWarnings("unchecked")
        @Override public void onCaptureCompleted(CameraCaptureSession s,CaptureRequest req,TotalCaptureResult result){
            if(this!=pipeline||stopping||retired||disposed)return;
            try{
                CaptureResult selected=metadataFor(result);
                Long ns=selected==null?null:selected.get(CaptureResult.SENSOR_TIMESTAMP);
                if(ns==null)throw new IOException("镜头未提供 RAW 传感器时间戳");
                queue.result((RawWindow.Slot<TotalCaptureResult>)req.getTag(),ns,result);
                pump();
            }catch(Exception|OutOfMemoryError e){reject(why(e));}
        }
        @Override public void onCaptureFailed(CameraCaptureSession s,CaptureRequest req,CaptureFailure f){
            if(this==pipeline&&!stopping)reject("镜头拒绝连续 RAW 请求");
        }
        void image(Image im){
            if(stopping||retired||disposed){im.close();return;}
            try{queue.image(im.getTimestamp(),im);}
            catch(Exception|OutOfMemoryError e){im.close();reject(why(e));return;}
            pump();
        }
        private void pump(){
            if(stopping||retired||disposed)return;
            RawWindow.Pair<Image,TotalCaptureResult> pair=queue.take();
            if(pair==null)return;
            lastProgress=SystemClock.elapsedRealtime();
            try{
                CaptureResult selected=metadataFor(pair.result);
                if(shift)target.motionFrame(pair.index,selected,pair.result);
                if(!writer.post(()->write(pair,selected)))throw new IOException("写盘线程已停止");
            }catch(Exception|OutOfMemoryError e){
                pair.image.close();queue.committed();halt(why(e),false);
            }
        }
        private void write(RawWindow.Pair<Image,TotalCaptureResult> pair,CaptureResult selected){
            String name="",error=null;
            try(Image im=pair.image){
                if(target.saved!=pair.index)throw new IOException("RAW 顺序不符");
                name=target.save(im,selected);
                target.recordInput(selected,bracket);
            }catch(Exception|OutOfMemoryError e){error=why(e);}
            final String storage=name,failure=error;
            h.post(()->written(storage,failure));
        }
        private void written(String storage,String error){
            if(this!=pipeline)return;
            queue.committed();
            if(!storage.isEmpty())actual=storage;
            if(error!=null){
                if(stopping)reason=error;
                halt(error,false);return;
            }
            if(stopping||retired||disposed){halt("已停止",false);return;}
            if(queue.done()){
                pipeline=null;disk.quitSafely();queue.clear(Image::close);
                completeStills();return;
            }
            if(hot()){halt("温度过高",false);return;}
            lastProgress=SystemClock.elapsedRealtime();
            try{
                submit();
                int n=queue.written();
                String label=shift?(bracket!=null?"HDR 超分":"超分"):bracket!=null?"HDR":"RAW";
                send(CAPTURING,label+" · 已保存 "+n+(goal>0?" / "+goal:"")+" 张"+
                    (n>1?"\n"+target.rate():""));
                pump();
            }catch(Exception|OutOfMemoryError e){halt(why(e),false);}
        }
        void reject(String error){
            lastError=error;
            halt(error,queue.written()==0&&!queue.writing());
        }
        void halt(String error,boolean retry){
            if(this!=pipeline)return;
            if(!stopping){
                stopping=true;reason=error;retrySingle=retry;
                queue.clear(Image::close);
                try{if(session!=null)session.abortCaptures();}catch(Exception ignored){}
            }
            if(queue.writing())return;
            if(started)disk.quitSafely();
            pipeline=null;
            if(retrySingle&&!disposed&&!retired&&target.saved==0){
                // Never pair late frames from a rejected burst with the retry.
                serialFallback=true;fallbackReason=reason;askOis=false;isolated=true;lockedDistance=null;
                configure();return;
            }
            endBurst(reason);
            if(disposed)releaseCamera();
        }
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
            session.capture(stillRequest(lane,null),new CameraCaptureSession.CaptureCallback(){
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
        if(lockedDistance!=null&&burst!=null&&burst.saved==0&&frame==null){
            lockedDistance=null;isolated=true;configure();return;
        }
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
            if(pipeline!=null){pipeline.image(image);return;}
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
            if(shift)burst.motionFrame(burst.saved-1,metadata,total);
            burst.recordInput(metadata,bracket);
        }catch(Exception|OutOfMemoryError e){endBurst(why(e));return;}
        if(goal>0&&burst.saved>=goal)completeStills();else h.post(this::next);
    }
    private void completeStills(){
        long duration=SystemClock.elapsedRealtime()-captureStarted;
        if(output.raw()&&goal>0&&burst.saved==goal&&duration>0){
            burst.captureElapsedMs=duration;
            app.getSharedPreferences(PREF,0).edit().putLong(budgetKey,duration).apply();
        }
        if((shift||bracket!=null)&&burst.saved==goal){
            try{
                actual="原片 · "+burst.enqueue();
            }catch(Exception|OutOfMemoryError e){
                endBurst("原片已保留 · "+why(e));
                return;
            }
        }
        endBurst("");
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
        if(pipeline!=null){pipeline.halt(reason,false);return;}
        shootNo++;
        if(frame!=null){frame.close();frame=null;}
        int n=burst==null?0:burst.saved;
        String rate=n>1?burst.rate():"";
        if(burst!=null)try{burst.finish(reason);}catch(Exception e){reason+=" · 报告未写完";}
        burst=null;bracket=null;shift=false;fixedTime=null;fixedIso=null;releaseLease();
        boolean held=lockedDistance!=null;
        lockedDistance=null;
        if(disposed||retired)return;
        if((held||tapping)&&!video){
            if(tapping&&session!=null&&!isolated)try{trigger(CaptureRequest.CONTROL_AF_TRIGGER_CANCEL,-1);}catch(Exception ignored){}
            clearFocus();
            if(session!=null&&!isolated&&reason.isEmpty())try{repeat();}catch(Exception ex){reason="请重新打开镜头对焦";}
        }
        String msg=(n>0?"已保存 "+n+" 张 "+actual+"  ":"")+reason+
            (rate.isEmpty()?"":"\n"+rate)+(n>1&&serialFallback?" · 已回退兼容单发":"");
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
                    JSONObject info=new JSONObject().put("version","1.18.0").put("id",movieId).put("cameraId",lens.key)
                        .put("codec",option.hevc?"HEVC":"H.264").put("width",option.width).put("height",option.height)
                        .put("targetFps",option.fps).put("targetBitrate",recorder.bitrate()).put("rotation",rotation)
                        .put("profile",mode).put("uri",saved.toString()).put("interrupted",interrupted)
                        .put("monitorLutBaked",false).put("lastMonitorLook",look);
                    if(profile!=null){
                        info.put("gamut",profile.gamut).put("rgbInputBits",8).put("colorRange",recorder.colorRange())
                            .put("raw",output.key()).put("rendered",logFrames).put("firstSensorNs",firstLog)
                            .put("usedNeutral",neutral).put("usedForwardMatrix",forward).put("rawOnly",isolated)
                            .put("lastSensorNs",lastLog);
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
        if(!h.post(()->{
            if(released){after.run();return;}
            afterRelease=after;
            dispose();
        }))after.run();
    }
    void close(){
        retired=true;
        h.post(this::dispose);
    }
    private void dispose(){
        if(disposed)return;
        disposed=true;
        if(filming||preparing)endMovie();
        if(pipeline!=null){pipeline.halt("已离开拍摄页面",false);return;}
        if(burst!=null)endBurst("已离开拍摄页面");
        releaseCamera();
    }
    private void releaseCamera(){
        releaseLease();stopSession();
        if(device!=null){device.close();device=null;}
        if(monitor!=null){monitor.close();monitor=null;}
        display.release();released=true;worker.quitSafely();
        Runnable done=afterRelease;afterRelease=null;
        if(done!=null)done.run();
    }
}
