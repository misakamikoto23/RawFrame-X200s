package lab.x200s.raw;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.*;
import android.graphics.*;
import android.hardware.camera2.*;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.media.*;
import android.os.*;
import android.util.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static android.hardware.camera2.CameraCharacteristics.*;

/** All camera state and pairing live on one looper. Only the file worker owns queued images. */
final class Engine {
    interface Listener { void notice(String msg); }
    final boolean tele;
    final String lensId,lensName;
    volatile LogProfile profile;
    private LogProfile idleProfile;
    final Context context;final LiveView view;final Listener listener;
    final HandlerThread events=new HandlerThread("RAW Camera"),display=new HandlerThread("Viewfinder");
    final Handler cam,preview;
    final ExecutorService disk=Executors.newSingleThreadExecutor(),writer=Executors.newSingleThreadExecutor();
    final TreeMap<Long,Image> pictures=new TreeMap<>();
    final TreeMap<Long,TotalCaptureResult> meta=new TreeMap<>();
    final AtomicInteger backlog=new AtomicInteger();
    volatile int fps,iso;
    volatile long exposure,free,started;
    volatile boolean ready,saving,dead,thermalHold;
    volatile Take take;
    final LogMonitor screen;
    volatile MovieTake movie;
    volatile boolean cine,starting;
    volatile int manualIso,manualDen;
    volatile int monitorLook;volatile boolean monitorWave;
    volatile int monitorZebra;
    private LogGpu idle;
    private final java.util.concurrent.atomic.AtomicBoolean previewBusy=new java.util.concurrent.atomic.AtomicBoolean();
    private int previewFailures;
    boolean recording(){return take!=null||movie!=null;}
    boolean busy(){return recording()||saving||starting;}
    void controls(int look,boolean wave,int zebra){
        monitorLook=look;monitorWave=wave;monitorZebra=zebra;
        MovieTake m=movie;
        if(m!=null){m.look=look;m.wave=wave;m.zebra=zebra;}
    }
    void select(boolean isCine,LogProfile next){
        if(busy())return;
        profile=next;cine=isCine;
        cam.post(()->{
            if(dead||stopping)return;
            releasePictures();
            disk.execute(this::stopPreview);
        });
    }
    void manual(int sensitivity,int denominator){
        manualIso=sensitivity;manualDen=denominator;
        cam.post(this::repeat);
    }
    private void setExposure(){
        if(manualIso>0&&manualDen>0){
            int gain=info.get(SENSOR_INFO_SENSITIVITY_RANGE).clamp(manualIso);
            long length=Math.round(1e9/fps);
            long shutter=info.get(SENSOR_INFO_EXPOSURE_TIME_RANGE).clamp(
                Math.min(length,Math.round(1e9/manualDen)));
            req.set(CaptureRequest.CONTROL_AE_MODE,CaptureRequest.CONTROL_AE_MODE_OFF);
            req.set(CaptureRequest.SENSOR_SENSITIVITY,gain);
            req.set(CaptureRequest.SENSOR_EXPOSURE_TIME,shutter);
            req.set(CaptureRequest.SENSOR_FRAME_DURATION,length);
        }else{
            req.set(CaptureRequest.CONTROL_AE_MODE,CaptureRequest.CONTROL_AE_MODE_ON);
            req.set(CaptureRequest.SENSOR_SENSITIVITY,null);
            req.set(CaptureRequest.SENSOR_EXPOSURE_TIME,null);
            req.set(CaptureRequest.SENSOR_FRAME_DURATION,null);
        }
    }
    volatile String error="";
    CameraCharacteristics info;
    CameraDevice device; CameraCaptureSession session;
    ImageReader raw,yuv;
    CaptureRequest.Builder req;
    File root;
    int lost,afToken;
    long lastRaw,lastMatch,limit,lastTelePair;
    volatile boolean stopping,seenPreview;
    Engine(Context context,LiveView view,LogMonitor screen,Listener listener,int fps,boolean cine,int manualIso,int manualDen,boolean tele,LogProfile profile){
        this.tele=tele;this.lensId=tele?"3":"2";this.lensName=tele?"3× 长焦":"1× 主摄";this.profile=profile;
        this.screen=screen;this.cine=cine;this.manualIso=manualIso;this.manualDen=manualDen;
        this.context=context.getApplicationContext();this.view=view;this.listener=listener;this.fps=fps;
        events.start();display.start();cam=new Handler(events.getLooper());preview=new Handler(display.getLooper());
        cam.post(this::open);
    }
    private static String why(Throwable ex){
        String s=ex.getMessage();return s==null?ex.getClass().getSimpleName():s;
    }
    private boolean thermalStop(){
        int status=context.getSystemService(PowerManager.class).getCurrentThermalStatus();
        if(status<PowerManager.THERMAL_STATUS_CRITICAL)return false;
        thermalHold=true;
        fail("系统温度过高，已关闭相机。请等待降温后重试。");
        return true;
    }
    private void fail(String msg){
        if(dead||stopping)return;error=msg;ready=false;shutdown();
    }
    @SuppressLint("MissingPermission")
    private void open(){
        if(dead)return;
        try{
            if(thermalStop())return;
            root=Take.root(context);free=root.getUsableSpace();
            CameraManager manager=context.getSystemService(CameraManager.class);
            CameraCharacteristics logical=manager.getCameraCharacteristics("0");
            if(tele&&!logical.getPhysicalCameraIds().contains(lensId))throw new IOException("系统未开放 3× 长焦");
            info=tele?manager.getCameraCharacteristics(lensId):logical;
            CinemaDng.check(info);
            if(tele){
                float[] mm=info.get(LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
                if(mm==null||mm.length==0||Math.abs(mm[0]-13.3f)>.3f||
                   info.get(SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)!=SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG)
                    throw new IOException("3× 长焦标定与本机不匹配");
            }
            android.hardware.camera2.params.StreamConfigurationMap map=info.get(SCALER_STREAM_CONFIGURATION_MAP);
            if(map==null||!Arrays.asList(map.getOutputSizes(ImageFormat.RAW_SENSOR)).contains(new Size(CinemaDng.W,CinemaDng.H)))
                throw new IOException(lensName+"没有 4096 × 3072 RAW 输出");
            int rot=info.get(SENSOR_ORIENTATION);
            view.post(()->{if(!dead)view.setRotationDegrees(rot);});
            raw=ImageReader.newInstance(CinemaDng.W,CinemaDng.H,ImageFormat.RAW_SENSOR,9);
            if(!tele)yuv=ImageReader.newInstance(640,480,ImageFormat.YUV_420_888,3);
            raw.setOnImageAvailableListener(this::onRaw,cam);
            if(!tele)yuv.setOnImageAvailableListener(reader->{
                try(Image im=reader.acquireLatestImage()){
                    if(im!=null&&!dead&&!stopping){
                        if(!cine)view.push(im);
                        if(!seenPreview){seenPreview=true;cam.post(()->{if(!dead&&!stopping&&lastRaw>0)ready=true;});}
                    }
                }catch(Exception e){cam.post(()->fail("取景失败 · "+why(e)));}
            },preview);
            manager.openCamera("0",new CameraDevice.StateCallback(){
                @Override public void onOpened(CameraDevice d){
                    if(dead||stopping){d.close();return;}device=d;configure();
                }
                @Override public void onDisconnected(CameraDevice d){d.close();fail("相机已断开");}
                @Override public void onError(CameraDevice d,int e){d.close();fail("相机被占用或不可用 ("+e+")");}
            },cam);
            cam.postDelayed(this::watch,1000);
            cam.postDelayed(()->{if(!dead&&!ready&&!stopping)fail(lensName+"启动超时，未匹配取景帧");},9000);
        }catch(Exception ex){fail(why(ex));}
    }
    private void watch(){
        if(dead||stopping)return;
        if(thermalStop())return;
        free=root.getUsableSpace();
        long now=SystemClock.elapsedRealtime();
        MovieTake clip=movie;
        if(clip!=null){
            if(free<Take.RESERVE)end("存储空间不足");
            else if(now-Math.max(lastMatch,started)>5000)end("未收到可编码帧");
        }
        if(take!=null&&take.bench&&context.getSystemService(PowerManager.class).getCurrentThermalStatus()>=PowerManager.THERMAL_STATUS_SEVERE)end("温度较高，已停止测速");
        if(take!=null&&now-Math.max(lastMatch,started)>3000)end("未收到匹配的 RAW 帧");
        if(tele&&(saving||starting))lastTelePair=now;
        if(tele&&ready&&!saving&&!starting&&now-lastTelePair>5000){fail("3× 长焦帧与参数不同步");return;}
        if(lastRaw>0&&now-lastRaw>5000){fail("相机输出已中断");return;}
        cam.postDelayed(this::watch,1000);
    }
    private void configure(){
        try{
            req=device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            req.addTarget(raw.getSurface());if(!tele)req.addTarget(yuv.getSurface());
            req.set(CaptureRequest.CONTROL_MODE,CaptureRequest.CONTROL_MODE_AUTO);
            if(!tele)req.set(CaptureRequest.CONTROL_ZOOM_RATIO,1f);
            req.set(CaptureRequest.CONTROL_AE_MODE,CaptureRequest.CONTROL_AE_MODE_ON);
            req.set(CaptureRequest.CONTROL_AWB_MODE,CaptureRequest.CONTROL_AWB_MODE_AUTO);
            req.set(CaptureRequest.FLASH_MODE,CaptureRequest.FLASH_MODE_OFF);
            req.set(CaptureRequest.CONTROL_AF_MODE,CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
            req.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
            CameraCaptureSession.StateCallback configured=new CameraCaptureSession.StateCallback(){
                @Override public void onConfigured(CameraCaptureSession s){
                    if(dead||stopping){s.close();return;}session=s;repeat();
                }
                @Override public void onConfigureFailed(CameraCaptureSession s){s.close();fail(tele?"3× 长焦无法建立 RAW 通道":"主摄无法同时输出 RAW 和取景流");}
            };
            if(tele){
                // One physically addressed stream. Both finders use the same RAW pixels.
                OutputConfiguration out=new OutputConfiguration(raw.getSurface());
                out.setPhysicalCameraId(lensId);
                out.setTimestampBase(OutputConfiguration.TIMESTAMP_BASE_SENSOR);
                device.createCaptureSession(new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                    Collections.singletonList(out),cam::post,configured));
            }else device.createCaptureSession(Arrays.asList(raw.getSurface(),yuv.getSurface()),configured,cam);
        }catch(Exception e){fail(why(e));}
    }
    private void repeat(){
        if(session==null||dead||stopping)return;
        try{
            setExposure();
            // Neither camera advertises [18,18]. For manual exposure the
            // requested SENSOR_FRAME_DURATION is 55.56 ms. Auto uses 30 Hz.
            boolean manual=manualIso>0&&manualDen>0;
            Range<Integer> range=fps==18?(manual?new Range<>(15,20):new Range<>(30,30)):new Range<>(fps,fps);
            req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,range);
            req.set(CaptureRequest.CONTROL_AF_TRIGGER,CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
            session.setRepeatingRequest(req.build(),callback,cam);
        }catch(Exception e){fail("无法配置"+lensName+" · "+why(e));}
    }
    void changeRate(int value){
        cam.post(()->{if(!busy()&&!dead&&!stopping){
            fps=value;ready=false;repeat();
        }});
    }
    void focus(float x,float y){
        cam.post(()->{
            if(!ready||session==null||dead||stopping)return;
            try{
                Rect r=info.get(SENSOR_INFO_ACTIVE_ARRAY_SIZE);
                int w=r.width()/8,h=r.height()/8;
                int left=r.left+Math.max(0,Math.min(r.width()-w,(int)(r.width()*x)-w/2));
                int top=r.top+Math.max(0,Math.min(r.height()-h,(int)(r.height()*y)-h/2));
                MeteringRectangle[] area={new MeteringRectangle(left,top,w,h,900)};
                if(info.get(CONTROL_MAX_REGIONS_AF)>0)req.set(CaptureRequest.CONTROL_AF_REGIONS,area);
                if(info.get(CONTROL_MAX_REGIONS_AE)>0)req.set(CaptureRequest.CONTROL_AE_REGIONS,area);
                req.set(CaptureRequest.CONTROL_AF_MODE,CaptureRequest.CONTROL_AF_MODE_AUTO);
                req.set(CaptureRequest.CONTROL_AF_TRIGGER,CaptureRequest.CONTROL_AF_TRIGGER_START);
                session.capture(req.build(),callback,cam);repeat();
                int serial=++afToken;
                cam.postDelayed(()->{if(serial==afToken)resetFocus();},2800);
            }catch(Exception e){resetFocus();listener.notice("点按对焦暂不可用");}
        });
    }
    private void resetFocus(){
        if(session==null||dead||stopping)return;
        req.set(CaptureRequest.CONTROL_AF_MODE,CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
        req.set(CaptureRequest.CONTROL_AF_REGIONS,null);req.set(CaptureRequest.CONTROL_AE_REGIONS,null);
        repeat();
    }
    private final CameraCaptureSession.CaptureCallback callback=new CameraCaptureSession.CaptureCallback(){
        @Override public void onCaptureCompleted(CameraCaptureSession s,CaptureRequest q,TotalCaptureResult total){
            if(dead||stopping)return;
            TotalCaptureResult r=physical(total);
            if(r==null){fail("无法确认 3× 镜头，已停止采集");return;}
            Long exposureNs=r.get(CaptureResult.SENSOR_EXPOSURE_TIME);Integer sensitivity=r.get(CaptureResult.SENSOR_SENSITIVITY);
            if(exposureNs!=null)exposure=exposureNs;if(sensitivity!=null)iso=sensitivity;
            String sensor=r.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID);
            if(!tele&&sensor!=null&&!lensId.equals(sensor)){fail("主摄已切换，已停止采集");return;}
            Long ts=r.get(CaptureResult.SENSOR_TIMESTAMP);
            if(ts!=null){
                meta.put(ts,total);while(meta.size()>32)meta.pollFirstEntry();pair();
            }
        }
        @Override public void onCaptureFailed(CameraCaptureSession s,CaptureRequest q,CaptureFailure e){
            if(recording())lost++;
        }
    };
    private TotalCaptureResult physical(TotalCaptureResult total){
        if(!tele)return total;
        TotalCaptureResult r=total.getPhysicalCameraTotalResults().get(lensId);
        if(r==null){
            if(!lensId.equals(total.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)))return null;
            r=total;
        }
        Float mm=r.get(CaptureResult.LENS_FOCAL_LENGTH);
        if(mm==null)return r==total?null:r;
        if(!Float.isFinite(mm)||Math.abs(mm-13.3f)>.3f)return null;
        return r;
    }
    private void onRaw(ImageReader source){
        if(dead||stopping)return;
        try{
            Image im=source.acquireNextImage();if(im==null)return;
            lastRaw=SystemClock.elapsedRealtime();
            if(!tele&&seenPreview&&!ready)ready=true;
            if(saving||starting||(!recording()&&!cine&&!tele)){im.close();return;}
            if(!recording()&&previewBusy.get()){im.close();return;}
            if(backlog.get()>=5){lost++;im.close();return;}
            Image dup=pictures.put(im.getTimestamp(),im);
            if(dup!=null){dup.close();lost++;}
            pair();
        }catch(Exception e){fail("RAW 缓冲异常 · "+why(e));}
    }
    private void pair(){
        while(!pictures.isEmpty()&&(recording()||((cine||tele)&&!saving&&!starting))){
            long ts=pictures.firstKey();
            TotalCaptureResult total=meta.remove(ts),r=total==null?null:physical(total);
            if(r==null&&pictures.size()<3)return;
            Image image=pictures.pollFirstEntry().getValue();
            if(r==null||backlog.get()>=5){image.close();lost++;continue;}
            if(tele){
                lastTelePair=SystemClock.elapsedRealtime();
                ready=true;
                if(!cine){
                    try{view.pushTeleRaw(image,r,total,info);}
                    catch(RuntimeException ex){image.close();fail("长焦取景失败 · "+why(ex));return;}
                    if(take==null){image.close();continue;}
                }
            }
            if(cine){
                MovieTake clip=movie;
                if(clip==null){
                    if(!previewBusy.compareAndSet(false,true)){image.close();continue;}
                    disk.execute(()->{
                        try{
                            if(cine&&!dead&&!stopping&&!starting&&!saving){
                                LogProfile selected=profile;
                                if(idle==null||idleProfile!=selected){
                                    stopPreview();idleProfile=selected;
                                    idle=new LogGpu(info,true,selected);idle.setMonitor(screen);idle.openPreview();
                                }
                                idle.sensor(image,r,total);previewFailures=0;
                            }
                        }catch(Throwable ex){
                            stopPreview();
                            if(++previewFailures==3)cam.post(()->fail("Log 取景失败 · "+why(ex)));
                        }finally{image.close();previewBusy.set(false);}
                    });
                }else{
                    int depth=backlog.incrementAndGet();
                    lastMatch=SystemClock.elapsedRealtime();
                    disk.execute(()->{
                        try{if(clip.problem.isEmpty())clip.push(image,r,total,depth);}
                        catch(Throwable ex){
                            clip.markError(ex);
                            cam.post(()->{if(movie==clip)end(clip.problem);});
                        }finally{image.close();backlog.decrementAndGet();}
                    });
                }
                continue;
            }
            Take dest=take;
            if(dest==null){image.close();continue;}
            lastMatch=SystemClock.elapsedRealtime();
            int depth=backlog.incrementAndGet();
            int sequence=dest.pending++;
            disk.execute(()->{
                PixelCodec.Bank encoded=null;
                try{
                    if(dest.problem.isEmpty())encoded=dest.codec.encode(image,dest.bench&&sequence%150==0);
                }catch(Throwable ex){
                    dest.problem="编码停止 · "+why(ex);
                    cam.post(()->{if(take==dest)end(dest.problem);});
                }
                final PixelCodec.Bank body=encoded;
                writer.execute(()->{
                    try{
                        if(body!=null&&dest.problem.isEmpty())dest.save(image,r,total,info,body,depth);
                    }catch(Exception ex){
                        dest.problem="写入停止 · "+why(ex);
                    }finally{
                        if(body!=null)dest.codec.release(body);
                        image.close();backlog.decrementAndGet();
                    }
                    if(!dest.problem.isEmpty())cam.post(()->{if(take==dest)end(dest.problem);});
                });
            });
        }
    }
    private void stopPreview(){
        if(idle!=null){try{idle.close();}catch(Throwable ignored){}idle=null;}
    }
    private void beginMovie(int rotation,boolean trial,boolean bench){
        lost=0;
        starting=true;
        releasePictures();
        final int angle=(info.get(SENSOR_ORIENTATION)+rotation)%360;
        disk.execute(()->{
            stopPreview();
            MovieTake result=null;
            try{
                result=new MovieTake(context,fps,angle,bench,screen,lensId,profile);
                result.look=monitorLook;result.wave=monitorWave;result.zebra=monitorZebra;
                result.start(info);
                final MovieTake clip=result;
                if(!dead&&!stopping){
                    started=SystemClock.elapsedRealtime();lastMatch=started;
                    movie=clip;starting=false;
                    cam.post(()->{
                        if(dead||stopping||movie!=clip)return;
                        if(trial||bench)cam.postDelayed(()->{if(movie==clip)end("");},bench?600000:2000);
                    });
                }else{
                    clip.finish("录制已取消",0);starting=false;
                }
            }catch(Throwable ex){
                if(result!=null)result.finish(why(ex),0);
                starting=false;listener.notice("无法开始 · "+why(ex));
            }
        });
    }
    void record(int rotation,boolean trial,int mode,boolean bench){
        cam.post(()->{
            if(dead||stopping||!ready||busy()||thermalStop())return;
            if(cine){beginMovie(rotation,trial,bench);return;}
            try{
                lost=0;
                Take t=new Take(root,fps,CinemaDng.orientation(info.get(SENSOR_ORIENTATION)+rotation),
                    mode,bench,context.getSystemService(PowerManager.class),lensId);
                started=SystemClock.elapsedRealtime();lastMatch=started;take=t;
                if(trial||bench)cam.postDelayed(()->{if(take==t)end("");},bench?30000:2000);
            }catch(Throwable e){listener.notice(why(e));}
        });
    }
    void stop(){cam.post(()->end(""));}
    private void end(String reason){
        MovieTake clip=movie;
        if(clip!=null){
            pair();
            saving=true;movie=null;
            int missed=lost+pictures.size();
            releasePictures();
            disk.execute(()->{
                String result=clip.finish(reason,missed);
                saving=false;listener.notice(result);
            });
            return;
        }
        Take t=take;if(t==null)return;
        pair();
        saving=true;take=null;
        final int missed=lost;
        releasePictures();
        disk.execute(()->writer.execute(()->{
            String msg=t.finish(reason,missed);
            saving=false;listener.notice(msg);
        }));
    }
    private void releasePictures(){for(Image i:pictures.values())i.close();pictures.clear();meta.clear();}
    void close(){
        dead=true;ready=false;cam.post(this::shutdown);
    }
    private void shutdown(){
        if(stopping)return;
        stopping=true;ready=false;
        end(!error.isEmpty()?error:movie!=null&&movie.test?"退出前台":"");
        releasePictures();
        if(session!=null)session.close();
        if(device!=null)device.close();
        if(raw!=null)raw.setOnImageAvailableListener(null,null);
        if(yuv!=null)yuv.setOnImageAvailableListener(null,null);
        preview.post(()->{if(yuv!=null)yuv.close();display.quitSafely();});
        disk.execute(()->{
            stopPreview();
            if(movie!=null){movie.finish("前台已关闭",lost);movie=null;}
            writer.execute(()->{if(raw!=null)raw.close();});writer.shutdown();
        });disk.shutdown();
        events.quitSafely();
    }
}
