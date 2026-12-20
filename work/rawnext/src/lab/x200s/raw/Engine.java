package lab.x200s.raw;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.*;
import android.graphics.*;
import android.hardware.camera2.*;
import android.hardware.camera2.params.MeteringRectangle;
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
    final Context context;final LiveView view;final Listener listener;
    final HandlerThread events=new HandlerThread("RAW Camera"),display=new HandlerThread("Viewfinder");
    final Handler cam,preview;
    final ExecutorService disk=Executors.newSingleThreadExecutor(),writer=Executors.newSingleThreadExecutor();
    final TreeMap<Long,Image> pictures=new TreeMap<>();
    final TreeMap<Long,TotalCaptureResult> meta=new TreeMap<>();
    final AtomicInteger backlog=new AtomicInteger();
    volatile int fps,iso;
    volatile long exposure,free,started;
    volatile boolean ready,saving,dead;
    volatile Take take;
    volatile String error="";
    CameraCharacteristics info;
    CameraDevice device; CameraCaptureSession session;
    ImageReader raw,yuv;
    CaptureRequest.Builder req;
    File root;
    int lost,afToken;
    long lastRaw,lastMatch,limit;
    boolean stopping,seenPreview,focused;
    Engine(Context context,LiveView view,Listener listener,int fps){
        this.context=context.getApplicationContext();this.view=view;this.listener=listener;this.fps=fps;
        events.start();display.start();cam=new Handler(events.getLooper());preview=new Handler(display.getLooper());
        cam.post(this::open);
    }
    private static String why(Throwable ex){
        String s=ex.getMessage();return s==null?ex.getClass().getSimpleName():s;
    }
    private void fail(String msg){
        if(dead||stopping)return;error=msg;ready=false;shutdown();
    }
    @SuppressLint("MissingPermission")
    private void open(){
        if(dead)return;
        try{
            root=Take.root(context);free=root.getUsableSpace();
            CameraManager manager=context.getSystemService(CameraManager.class);
            info=manager.getCameraCharacteristics("0");CinemaDng.check(info);
            android.hardware.camera2.params.StreamConfigurationMap map=info.get(SCALER_STREAM_CONFIGURATION_MAP);
            if(map==null||!Arrays.asList(map.getOutputSizes(ImageFormat.RAW_SENSOR)).contains(new Size(CinemaDng.W,CinemaDng.H)))
                throw new IOException("主摄没有 4096 × 3072 RAW 输出");
            int rot=info.get(SENSOR_ORIENTATION);
            view.post(()->{if(!dead)view.setRotationDegrees(rot);});
            raw=ImageReader.newInstance(CinemaDng.W,CinemaDng.H,ImageFormat.RAW_SENSOR,9);
            yuv=ImageReader.newInstance(640,480,ImageFormat.YUV_420_888,3);
            raw.setOnImageAvailableListener(this::onRaw,cam);
            yuv.setOnImageAvailableListener(reader->{
                try(Image im=reader.acquireLatestImage()){
                    if(im!=null&&!dead&&!stopping){
                        view.push(im);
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
            cam.postDelayed(()->{if(!dead&&!ready&&!stopping&&lastRaw==0)fail("主摄启动超时");},9000);
        }catch(Exception ex){fail(why(ex));}
    }
    private void watch(){
        if(dead||stopping)return;
        free=root.getUsableSpace();
        long now=SystemClock.elapsedRealtime();
        if(take!=null&&take.bench&&context.getSystemService(PowerManager.class).getCurrentThermalStatus()>=PowerManager.THERMAL_STATUS_SEVERE)end("温度较高，已停止测速");
        if(take!=null&&now-Math.max(lastMatch,started)>3000)end("未收到匹配的 RAW 帧");
        if(lastRaw>0&&now-lastRaw>5000){fail("相机输出已中断");return;}
        cam.postDelayed(this::watch,1000);
    }
    private void configure(){
        try{
            req=device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            req.addTarget(raw.getSurface());req.addTarget(yuv.getSurface());
            req.set(CaptureRequest.CONTROL_MODE,CaptureRequest.CONTROL_MODE_AUTO);
            req.set(CaptureRequest.CONTROL_ZOOM_RATIO,1f);
            req.set(CaptureRequest.CONTROL_AE_MODE,CaptureRequest.CONTROL_AE_MODE_ON);
            req.set(CaptureRequest.CONTROL_AWB_MODE,CaptureRequest.CONTROL_AWB_MODE_AUTO);
            req.set(CaptureRequest.FLASH_MODE,CaptureRequest.FLASH_MODE_OFF);
            req.set(CaptureRequest.CONTROL_AF_MODE,CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
            req.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
            device.createCaptureSession(Arrays.asList(raw.getSurface(),yuv.getSurface()),new CameraCaptureSession.StateCallback(){
                @Override public void onConfigured(CameraCaptureSession s){
                    if(dead||stopping){s.close();return;}session=s;repeat();
                }
                @Override public void onConfigureFailed(CameraCaptureSession s){s.close();fail("主摄无法同时输出 RAW 和取景流");}
            },cam);
        }catch(Exception e){fail(why(e));}
    }
    private void repeat(){
        if(session==null||dead||stopping)return;
        try{
            req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,new Range<Integer>(fps,fps));
            req.set(CaptureRequest.CONTROL_AF_TRIGGER,CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
            session.setRepeatingRequest(req.build(),callback,cam);
        }catch(Exception e){fail("无法配置主摄 · "+why(e));}
    }
    void changeRate(int value){
        cam.post(()->{if(take==null&&!saving&&!dead&&!stopping){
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
        @Override public void onCaptureCompleted(CameraCaptureSession s,CaptureRequest q,TotalCaptureResult r){
            if(dead||stopping)return;
            Long exposureNs=r.get(CaptureResult.SENSOR_EXPOSURE_TIME);Integer sensitivity=r.get(CaptureResult.SENSOR_SENSITIVITY);
            if(exposureNs!=null)exposure=exposureNs;if(sensitivity!=null)iso=sensitivity;
            String sensor=r.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID);
            if(sensor!=null&&!"2".equals(sensor)){fail("主摄已切换，已停止采集");return;}
            Long ts=r.get(CaptureResult.SENSOR_TIMESTAMP);
            if(ts!=null){
                meta.put(ts,r);while(meta.size()>32)meta.pollFirstEntry();pair();
            }
        }
        @Override public void onCaptureFailed(CameraCaptureSession s,CaptureRequest q,CaptureFailure e){
            if(take!=null)lost++;
        }
    };
    private void onRaw(ImageReader source){
        if(dead||stopping)return;
        try{
            Image im=source.acquireNextImage();if(im==null)return;
            lastRaw=SystemClock.elapsedRealtime();
            if(seenPreview&&!ready)ready=true;
            if(take==null||saving){im.close();return;}
            if(backlog.get()>=5){lost++;im.close();return;}
            Image dup=pictures.put(im.getTimestamp(),im);
            if(dup!=null){dup.close();lost++;}
            pair();
        }catch(Exception e){fail("RAW 缓冲异常 · "+why(e));}
    }
    private void pair(){
        while(!pictures.isEmpty()&&take!=null){
            long ts=pictures.firstKey();
            TotalCaptureResult r=meta.remove(ts);
            if(r==null&&pictures.size()<3)return;
            Image image=pictures.pollFirstEntry().getValue();
            if(r==null||backlog.get()>=5){image.close();lost++;continue;}
            Take dest=take;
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
                        if(body!=null&&dest.problem.isEmpty())dest.save(image,r,info,body,depth);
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
    void record(int rotation,boolean trial,int mode,boolean bench){
        cam.post(()->{
            if(dead||stopping||!ready||saving||take!=null)return;
            try{
                lost=0;
                Take t=new Take(root,fps,CinemaDng.orientation(info.get(SENSOR_ORIENTATION)+rotation),
                    mode,bench,context.getSystemService(PowerManager.class));
                started=SystemClock.elapsedRealtime();lastMatch=started;take=t;
                if(trial||bench)cam.postDelayed(()->{if(take==t)end("");},bench?30000:2000);
            }catch(Throwable e){listener.notice(why(e));}
        });
    }
    void stop(){cam.post(()->end(""));}
    private void end(String reason){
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
        end(error);
        releasePictures();
        if(session!=null)session.close();
        if(device!=null)device.close();
        if(raw!=null)raw.setOnImageAvailableListener(null,null);
        if(yuv!=null)yuv.setOnImageAvailableListener(null,null);
        preview.post(()->{if(yuv!=null)yuv.close();display.quitSafely();});
        disk.execute(()->{writer.execute(()->{if(raw!=null)raw.close();});writer.shutdown();});disk.shutdown();
        events.quitSafely();
    }
}
