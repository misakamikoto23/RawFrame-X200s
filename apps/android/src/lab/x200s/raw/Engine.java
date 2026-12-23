package lab.x200s.raw;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.*;
import android.graphics.*;
import android.hardware.camera2.*;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.RggbChannelVector;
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
    volatile ShiftShot shift;
    final LogMonitor screen;
    volatile MovieTake movie;
    volatile boolean cine,still,starting;
    volatile int manualIso,manualDen;
    private final ExposureControl controller=new ExposureControl();
    private ExposureControl.Settings setting=new ExposureControl.Settings(false,0,0);
    private int bias,transition,cfaIndex,whiteReference;
    private final int[] fixedBlack=new int[4];
    private final float[] meterBlack=new float[4];
    private Range<Integer> evRange;
    private float evUnit;
    private int sensorErrors,rejectedMetering;
    volatile boolean speedUnavailable;
    volatile float systemStep;
    volatile int systemLow,systemHigh;
    volatile int lastAeSteps;
    volatile boolean aeReported;
    volatile float appliedLogEv;
    volatile int monitorLook;volatile boolean monitorWave;
    volatile int monitorZebra;
    private LogGpu idle;
    private final java.util.concurrent.atomic.AtomicBoolean previewBusy=new java.util.concurrent.atomic.AtomicBoolean();
    private int previewFailures;
    boolean recording(){ShiftShot b=shift;return take!=null||movie!=null||b!=null&&b.capturing;}
    boolean busy(){return recording()||saving||starting||shift!=null;}
    void controls(int look,boolean wave,int zebra){
        monitorLook=look;monitorWave=wave;monitorZebra=zebra;
        MovieTake m=movie;
        if(m!=null){m.look=look;m.wave=wave;m.zebra=zebra;}
    }
    void select(boolean isCine,boolean isStill,LogProfile next){
        if(busy())return;
        boolean modeChanged=cine!=isCine||still!=isStill;
        profile=next;cine=isCine;still=isStill;
        cam.post(()->{
            if(dead||stopping)return;
            if(modeChanged){
                controller.reset();rejectedMetering=sensorErrors=0;
                setting=new ExposureControl.Settings(manualIso>0,cine?bias:0,
                    cine&&(manualIso>0||!speedUnavailable)?transition:0);
                repeat();
            }
            releasePictures();
            disk.execute(this::stopPreview);
        });
    }
    private boolean useRamp(){return cine&&manualIso==0&&transition>0&&!speedUnavailable;}
    private final Runnable refresh=this::repeat;
    void exposureSettings(int sensitivity,int denominator,int ev,int speed){
        cam.post(()->{
            if(dead||stopping)return;
            boolean reset=sensitivity!=manualIso||denominator!=manualDen||
                (transition==0)!=(speed==0)||setting.manual!=(sensitivity>0);
            if(reset){controller.reset();rejectedMetering=sensorErrors=0;}
            manualIso=sensitivity;manualDen=denominator;
            bias=ExposureControl.limit(ev);transition=ExposureControl.speed(speed);
            setting=new ExposureControl.Settings(manualIso>0,cine?bias:0,
                cine&&(manualIso>0||!speedUnavailable)?transition:0);
            // Manual EV is incorporated before the Log transfer on each frame.
            // For custom AE only a change to time or ISO needs a new request.
            if(!reset&&(manualIso>0||useRamp()))return;
            if(!cam.hasCallbacks(refresh))cam.postDelayed(refresh,32);
        });
    }
    private void setExposure(CaptureRequest.Builder req){
        boolean driven=useRamp()&&controller.shutter>0;
        req.setTag(setting);
        if(evRange!=null&&evUnit>0){
            int steps=manualIso>0||!cine||driven?0:ExposureControl.steps(bias,evUnit,evRange.getLower(),evRange.getUpper());
            req.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,steps);
        }
        if((manualIso>0&&manualDen>0)||driven){
            int gain=info.get(SENSOR_INFO_SENSITIVITY_RANGE).clamp(driven?controller.iso:manualIso);
            long length=Math.round(1e9/fps);
            long shutter=info.get(SENSOR_INFO_EXPOSURE_TIME_RANGE).clamp(
                Math.min(length,driven?controller.shutter:Math.round(1e9/manualDen)));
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
    private void fallbackAe(){
        if(!useRamp()||stopping||dead)return;
        speedUnavailable=true;controller.reset();
        setting=new ExposureControl.Settings(false,bias,0);
        listener.notice("RAW 测光不可用，已切回系统自动曝光");
        repeat();
    }
    private boolean drivenRequest(CaptureRequest request){
        Object tag=request.getTag();
        return useRamp() && tag instanceof ExposureControl.Settings && ((ExposureControl.Settings)tag).mode()==1
            && Integer.valueOf(CaptureRequest.CONTROL_AE_MODE_OFF).equals(request.get(CaptureRequest.CONTROL_AE_MODE));
    }
    private void measure(Image im,TotalCaptureResult r,TotalCaptureResult total){
        long ts=im.getTimestamp();
        if(!useRamp()||!controller.due(ts)||session==null||stopping||dead)return;
        try{
            Long ns=r.get(CaptureResult.SENSOR_EXPOSURE_TIME);
            Integer gain=r.get(CaptureResult.SENSOR_SENSITIVITY);
            Integer white=r.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL);
            float[] black=r.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL);
            if(white==null||white<=0)white=whiteReference;
            for(int i=0;i<4;i++)meterBlack[i]=black!=null&&black.length==4&&black[i]>=0&&black[i]<white?
                black[i]:fixedBlack[i];
            RggbChannelVector wb=r.get(CaptureResult.COLOR_CORRECTION_GAINS);
            if(wb==null)wb=total.get(CaptureResult.COLOR_CORRECTION_GAINS);
            Image.Plane plane=im.getPlanes()[0];
            double gray=controller.meter(plane.getBuffer(),plane.getRowStride(),(im.getWidth()-3840)/2,
                (im.getHeight()-2160)/2,cfaIndex,meterBlack,white,
                wb==null?1:wb.getGreenEven(),wb==null?1:wb.getGreenOdd());
            if(ns==null||gain==null||ns<=0||gain<=0||!Double.isFinite(gray))
                throw new IllegalArgumentException("RAW metering");
            Range<Integer> isoRange=info.get(SENSOR_INFO_SENSITIVITY_RANGE);
            Range<Long> times=info.get(SENSOR_INFO_EXPOSURE_TIME_RANGE);
            sensorErrors=0;
            if(controller.update(ts,gray,ns,gain,bias,transition,times.getLower(),
                Math.min(times.getUpper(),Math.round(1e9/fps)),isoRange.getLower(),
                Math.min(6400,isoRange.getUpper())))repeat();
        }catch(RuntimeException error){
            if(++sensorErrors>=6)fallbackAe();
        }
    }
    volatile String error="";
    CameraCharacteristics info,logical,selectedSensor;
    CameraDevice device; CameraCaptureSession session;
    ImageReader raw,yuv;
    CaptureRequest.Builder req;
    File root;
    int lost,afToken;
    long lastRaw,lastMatch,limit,lastTelePair;
    volatile boolean stopping,seenPreview;
    Engine(Context context,LiveView view,LogMonitor screen,Listener listener,int fps,boolean cine,boolean still,int manualIso,int manualDen,boolean tele,LogProfile profile){
        this.tele=tele;this.lensId=tele?"3":"2";this.lensName=tele?"3× 长焦":"1× 主摄";this.profile=profile;
        this.screen=screen;this.cine=cine;this.still=still;this.manualIso=manualIso;this.manualDen=manualDen;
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
            logical=manager.getCameraCharacteristics("0");
            if(tele&&!logical.getPhysicalCameraIds().contains(lensId))throw new IOException("系统未开放 3× 长焦");
            info=tele?manager.getCameraCharacteristics(lensId):logical;
            selectedSensor=info;
            if(!tele&&logical.getPhysicalCameraIds().contains(lensId)){
                try{selectedSensor=manager.getCameraCharacteristics(lensId);}
                catch(Exception ignored){} // the logical main stream remains usable
            }
            CinemaDng.check(info);
            evRange=logical.get(CONTROL_AE_COMPENSATION_RANGE);
            Rational step=logical.get(CONTROL_AE_COMPENSATION_STEP);
            if(evRange!=null&&step!=null&&step.floatValue()>0&&Float.isFinite(step.floatValue())){
                evUnit=step.floatValue();
                systemLow=evRange.getLower();systemHigh=evRange.getUpper();systemStep=evUnit;
            }
            cfaIndex=info.get(SENSOR_INFO_COLOR_FILTER_ARRANGEMENT);
            whiteReference=info.get(SENSOR_INFO_WHITE_LEVEL);
            info.get(SENSOR_BLACK_LEVEL_PATTERN).copyTo(fixedBlack,0);
            speedUnavailable=info.get(SENSOR_INFO_EXPOSURE_TIME_RANGE)==null||
                info.get(SENSOR_INFO_SENSITIVITY_RANGE)==null||cfaIndex<0||cfaIndex>3;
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
            view.post(()->{
                if(!dead){
                    view.setRotationDegrees(rot);
                    screen.setRotationDegrees(rot);
                }
            });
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
        if(shift!=null){
            if(shift.capturing&&free<Take.RESERVE)finishShift(shift,"存储空间不足");
            else if(shift.capturing&&now-lastMatch>shift.timing.stallMs)
                finishShift(shift,"未收到匹配曝光的 RAW，已停止连拍");
            cam.postDelayed(this::watch,1000);return;
        }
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
    private CaptureRequest.Builder previewRequest()throws CameraAccessException{
        CaptureRequest.Builder req=device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
        req.addTarget(raw.getSurface());if(!tele)req.addTarget(yuv.getSurface());
        req.set(CaptureRequest.CONTROL_MODE,CaptureRequest.CONTROL_MODE_AUTO);
        if(!tele)req.set(CaptureRequest.CONTROL_ZOOM_RATIO,1f);
        req.set(CaptureRequest.CONTROL_AE_MODE,CaptureRequest.CONTROL_AE_MODE_ON);
        req.set(CaptureRequest.CONTROL_AWB_MODE,CaptureRequest.CONTROL_AWB_MODE_AUTO);
        req.set(CaptureRequest.FLASH_MODE,CaptureRequest.FLASH_MODE_OFF);
        req.set(CaptureRequest.CONTROL_AF_MODE,CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
        req.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
        return req;
    }
    private void configure(){
        try{
            req=previewRequest();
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
                if(Build.VERSION.SDK_INT>=33)out.setTimestampBase(OutputConfiguration.TIMESTAMP_BASE_SENSOR);
                device.createCaptureSession(new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                    Collections.singletonList(out),cam::post,configured));
            }else device.createCaptureSession(Arrays.asList(raw.getSurface(),yuv.getSurface()),configured,cam);
        }catch(Exception e){fail(why(e));}
    }
    private void repeat(){
        if(session==null||dead||stopping||shift!=null)return;
        try{
            setExposure(req);
            // Keep the viewfinder responsive. The burst uses its own builder, ISO and shutter.
            if(still&&manualIso>0&&manualDen>0&&manualDen<30){
                int limit=info.get(SENSOR_INFO_SENSITIVITY_RANGE).getUpper();
                req.set(CaptureRequest.SENSOR_SENSITIVITY,ShiftTiming.previewGain(manualIso,manualDen,limit));
            }
            // Neither camera advertises [18,18]. For manual exposure the
            // requested SENSOR_FRAME_DURATION is 55.56 ms. Auto uses 30 Hz.
            boolean manual=(manualIso>0&&manualDen>0)||(useRamp()&&controller.shutter>0);
            Range<Integer> range=fps==18?(manual?new Range<>(15,20):new Range<>(30,30)):new Range<>(fps,fps);
            req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,range);
            req.set(CaptureRequest.CONTROL_AF_TRIGGER,CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
            session.setRepeatingRequest(req.build(),callback,cam);
        }catch(Exception e){
            if(useRamp()){fallbackAe();return;}
            fail("无法配置"+lensName+" · "+why(e));
        }
    }
    void changeRate(int value){
        cam.post(()->{if(!busy()&&!dead&&!stopping){
            controller.reset();fps=value;ready=false;repeat();
        }});
    }
    void focus(float x,float y){
        cam.post(()->{
            if(!ready||session==null||dead||stopping||shift!=null)return;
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
            if(drivenRequest(q)){
                Long askedTime=q.get(CaptureRequest.SENSOR_EXPOSURE_TIME);
                Integer askedGain=q.get(CaptureRequest.SENSOR_SENSITIVITY);
                Integer actualMode=r.get(CaptureResult.CONTROL_AE_MODE);
                // Some logical devices accept manual requests but ignore them on a
                // physical output. Compare each result with its own request.
                boolean match=exposureNs!=null&&sensitivity!=null&&askedTime!=null&&askedGain!=null&&
                    (actualMode==null||actualMode==CaptureResult.CONTROL_AE_MODE_OFF)&&
                    ExposureControl.matches(exposureNs,sensitivity,askedTime,askedGain);
                if(match)rejectedMetering=0;
                else if(++rejectedMetering>=8)fallbackAe();
            }
            if(exposureNs!=null)exposure=exposureNs;if(sensitivity!=null)iso=sensitivity;
            Integer compensation=total.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION);
            aeReported=compensation!=null;
            if(compensation!=null)lastAeSteps=compensation;
            String sensor=r.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID);
            if(!tele&&sensor!=null&&!lensId.equals(sensor)){fail("主摄已切换，已停止采集");return;}
            Long ts=r.get(CaptureResult.SENSOR_TIMESTAMP);
            if(ts!=null){
                meta.put(ts,total);while(meta.size()>32)meta.pollFirstEntry();pair();
            }
        }
        @Override public void onCaptureFailed(CameraCaptureSession s,CaptureRequest q,CaptureFailure e){
            if(recording())lost++;
            if(!dead&&!stopping&&drivenRequest(q)&&++rejectedMetering>=6)fallbackAe();
        }
    };
    private TotalCaptureResult physical(TotalCaptureResult total){
        if(!tele)return total;
        TotalCaptureResult r=Build.VERSION.SDK_INT>=31?total.getPhysicalCameraTotalResults().get(lensId):null;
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
                    if(take==null&&shift==null){image.close();continue;}
                }
            }
            ShiftShot burst=shift;
            if(burst!=null){
                if(!burst.capturing||ts<=burst.lastStamp||!burst.problem.isEmpty()){
                    image.close();continue;
                }
                int index=burst.count;
                try{
                    if(!burst.accept(total.getRequest().getTag(),r)){
                        image.close();
                        if(burst.timing.consecutive>=3||burst.hdr!=null&&burst.hdr.badRun>=(burst.timing.slow()?3:10)){
                            if(index==0&&!burst.retry)retryShift(burst);
                            else finishShift(burst,burst.hdr==null?"镜头未执行设定的慢快门，已停止连拍":"镜头未按 ±"+burst.hdr.stops+" EV 曝光，已停止 HDR");
                        }
                        continue;
                    }
                    burst.motion.onFrame(index,r,total);
                    lastMatch=SystemClock.elapsedRealtime();
                    burst.lastStamp=ts;burst.count=index+1;backlog.incrementAndGet();
                    disk.execute(()->{
                        try{burst.save(index,image,r,total);}
                        catch(Throwable ex){
                            if(burst.problem.isEmpty())burst.problem="原片写入失败 · "+why(ex);
                            cam.post(()->finishShift(burst,burst.problem));
                        }finally{image.close();backlog.decrementAndGet();}
                    });
                }catch(Exception ex){
                    image.close();finishShift(burst,why(ex));return;
                }
                if(burst.count==burst.target){finishShift(burst,"");return;}
                continue;
            }
            if(cine){
                measure(image,r,total);
                if(dead||stopping){image.close();return;}
                Object tag=total.getRequest().getTag();
                ExposureControl.Settings sent=tag instanceof ExposureControl.Settings?
                    (ExposureControl.Settings)tag:setting;
                ExposureControl.Frame levels=controller.gain(ts,
                    sent.mode()==setting.mode()&&setting.mode()!=0?setting:sent);
                appliedLogEv=levels.logEv;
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
                                idle.manualEv=levels.logEv;
                                idle.sensor(image,r,total);previewFailures=0;
                            }
                        }catch(Throwable ex){
                            stopPreview();
                            if(++previewFailures==3)cam.post(()->fail("Log 取景失败 · "+why(ex)));
                        }finally{image.close();previewBusy.set(false);}
                    });
                }else{
                    int depth=backlog.incrementAndGet();
                    final boolean useCard=screen.balance.exposureLocked();
                    lastMatch=SystemClock.elapsedRealtime();
                    disk.execute(()->{
                        try{if(clip.problem.isEmpty())clip.push(image,r,total,depth,levels,useCard);}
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
    private ShiftTiming timing(int target,int stops){
        boolean manual=manualIso>0&&manualDen>0;
        if(!manual&&target!=ShiftBracket.HDR)return new ShiftTiming(target,0,0,0,0,0,0,0);
        Range<Integer> gains=info.get(SENSOR_INFO_SENSITIVITY_RANGE);
        Range<Long> times=info.get(SENSOR_INFO_EXPOSURE_TIME_RANGE);
        Long maxPeriod=info.get(SENSOR_INFO_MAX_FRAME_DURATION);
        if(times==null||gains==null||maxPeriod==null)
            throw new IllegalArgumentException("镜头缺少手动曝光参数");
        for(CameraCharacteristics c:new CameraCharacteristics[]{logical,selectedSensor}){
            if(c==null||c==info)continue;
            if(c.get(SENSOR_INFO_SENSITIVITY_RANGE)!=null)gains=gains.intersect(c.get(SENSOR_INFO_SENSITIVITY_RANGE));
            if(c.get(SENSOR_INFO_EXPOSURE_TIME_RANGE)!=null)times=times.intersect(c.get(SENSOR_INFO_EXPOSURE_TIME_RANGE));
            if(c.get(SENSOR_INFO_MAX_FRAME_DURATION)!=null)maxPeriod=Math.min(maxPeriod,c.get(SENSOR_INFO_MAX_FRAME_DURATION));
        }
        long base=manual?ShiftTiming.time(manualDen):exposure;
        int gain=manual?manualIso:iso;
        // This device advertises ISO 71 on the logical camera and 72 on its wide sensor.
        if(gain>0&&Math.abs(gains.clamp(gain)-gain)<=1)gain=gains.clamp(gain);
        return new ShiftTiming(target,base,gain,times.getLower(),times.getUpper(),maxPeriod,gains.getLower(),gains.getUpper(),stops);
    }
    // Keep the preview builder untouched, including its tag and optional settings.
    private void requestShift(ShiftShot b,boolean optional)throws CameraAccessException{
        CaptureRequest.Builder q=previewRequest();
        setExposure(q);
        q.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,new Range<>(fps,fps));
        q.set(CaptureRequest.CONTROL_AF_MODE,req.get(CaptureRequest.CONTROL_AF_MODE));
        if(req.get(CaptureRequest.CONTROL_AF_REGIONS)!=null)
            q.set(CaptureRequest.CONTROL_AF_REGIONS,req.get(CaptureRequest.CONTROL_AF_REGIONS));
        if(req.get(CaptureRequest.CONTROL_AE_REGIONS)!=null)
            q.set(CaptureRequest.CONTROL_AE_REGIONS,req.get(CaptureRequest.CONTROL_AE_REGIONS));
        if(optional){
            if(b.hdr==null&&manualIso==0&&Boolean.TRUE.equals(logical.get(CONTROL_AE_LOCK_AVAILABLE)))
                q.set(CaptureRequest.CONTROL_AE_LOCK,true);
            if(Boolean.TRUE.equals(logical.get(CONTROL_AWB_LOCK_AVAILABLE)))
                q.set(CaptureRequest.CONTROL_AWB_LOCK,true);
            b.motion.request(q,true);
        }
        ShiftTiming t=b.timing;
        if(t.iso>0){
            q.set(CaptureRequest.CONTROL_AE_MODE,CaptureRequest.CONTROL_AE_MODE_OFF);
            q.set(CaptureRequest.SENSOR_SENSITIVITY,t.iso);
        }
        if(t.maxNs>ShiftTiming.PREVIEW){
            Range<Integer>[] ranges=logical.get(CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            Range<Integer> flexible=new Range<>(5,30);
            q.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                optional&&ranges!=null&&Arrays.asList(ranges).contains(flexible)?flexible:null);
        }
        List<CaptureRequest> triplet=new ArrayList<>(3);
        for(int i=0;i<t.exposures.length;i++){
            if(t.iso>0){
                q.set(CaptureRequest.SENSOR_EXPOSURE_TIME,t.exposures[i]);
                q.set(CaptureRequest.SENSOR_FRAME_DURATION,t.periods[i]);
            }
            b.tokens[i]=new Object();q.setTag(b.tokens[i]);
            triplet.add(q.build());
        }
        if(b.hdr==null)session.setRepeatingRequest(triplet.get(0),callback,cam);
        else session.setRepeatingBurst(triplet,callback,cam);
    }
    private void retryShift(ShiftShot b){
        if(dead||stopping||shift!=b||!b.capturing||b.count!=0||b.retry)return;
        b.retry=true;b.motion.request(null,false);b.timing.consecutive=0;
        lastMatch=SystemClock.elapsedRealtime();
        if(b.hdr!=null)b.hdr.badRun=0;
        try{requestShift(b,false);}
        catch(Exception e){finishShift(b,"连拍请求失败 · "+why(e));}
    }
    void startShift(int rotation,int target,int stops){
        cam.post(()->{
            if(dead||stopping||!ready||busy()||!still||thermalStop())return;
            if(!ShiftShot.running.compareAndSet(false,true)){listener.notice("上一组仍在处理");return;}
            if(!RawHistory.beginWrite()){
                ShiftShot.running.set(false);listener.notice("请等待清理完成");return;
            }
            final ShiftShot b;
            try{
                b=new ShiftShot(context,root,logical,info,selectedSensor,lensId,cam,
                    CinemaDng.orientation(info.get(SENSOR_ORIENTATION)+rotation),timing(target,stops));
            }catch(Throwable e){RawHistory.endWrite();ShiftShot.running.set(false);listener.notice(why(e));return;}
            releasePictures();lost=0;lastMatch=started=SystemClock.elapsedRealtime();shift=b;
            b.motion.start();
            cam.postDelayed(()->retryShift(b),b,b.timing.retryMs);
            cam.postDelayed(()->finishShift(b,b.hdr==null?"连拍超时":"未收齐三档实测曝光，HDR 超时"),
                b,b.timing.timeoutMs);
            try{requestShift(b,true);}
            catch(Exception ex){retryShift(b);}
        });
    }
    private void finishShift(ShiftShot b,String reason){
        if(shift!=b||!b.capturing)return;
        cam.removeCallbacksAndMessages(b);
        saving=true;b.capturing=false;releasePictures();
        b.motion.request(null,false);
        if(!dead&&!stopping&&session!=null)try{session.stopRepeating();}catch(Exception ignored){}
        b.stopMotion();
        final int missed=lost;
        disk.execute(()->{
            String result;
            try{result=b.finish(reason,missed);}
            catch(Throwable ex){result="处理失败 · 已保留 "+b.saved+" 张 DNG · "+why(ex);}
            finally{RawHistory.endWrite();ShiftShot.running.set(false);}
            final String msg=result;
            cam.post(()->{
                if(dead||stopping||shift!=b)return;
                shift=null;lastRaw=lastTelePair=SystemClock.elapsedRealtime();
                repeat();free=root.getUsableSpace();saving=false;listener.notice(msg);
            });
        });
    }
    private void beginMovie(int rotation,boolean trial,boolean bench,LogBitrate bitrate){
        if(!RawHistory.beginWrite()){listener.notice("请等待清理完成");return;}
        lost=0;
        starting=true;
        releasePictures();
        final int angle=(info.get(SENSOR_ORIENTATION)+rotation)%360;
        disk.execute(()->{
            stopPreview();
            MovieTake result=null;
            boolean handedOff=false;
            try{
                result=new MovieTake(context,fps,angle,bench,screen,lensId,profile,bitrate);
                result.look=monitorLook;result.wave=monitorWave;result.zebra=monitorZebra;
                result.start(info);
                result.systemEvStep=evUnit;
                final MovieTake clip=result;
                if(!dead&&!stopping){
                    started=SystemClock.elapsedRealtime();lastMatch=started;
                    handedOff=true;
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
            }finally{if(!handedOff)RawHistory.endWrite();}
        });
    }
    void record(int rotation,boolean trial,int mode,boolean bench,LogBitrate bitrate){
        cam.post(()->{
            if(dead||stopping||!ready||busy()||thermalStop())return;
            if(cine){beginMovie(rotation,trial,bench,bitrate);return;}
            if(!RawHistory.beginWrite()){listener.notice("请等待清理完成");return;}
            try{
                lost=0;
                Take t=new Take(root,fps,CinemaDng.orientation(info.get(SENSOR_ORIENTATION)+rotation),
                    mode,bench,context.getSystemService(PowerManager.class),lensId);
                started=SystemClock.elapsedRealtime();lastMatch=started;take=t;
                if(trial||bench)cam.postDelayed(()->{if(take==t)end("");},bench?30000:2000);
            }catch(Throwable e){RawHistory.endWrite();listener.notice(why(e));}
        });
    }
    void stop(){cam.post(()->end(""));}
    private void end(String reason){
        if(shift!=null){finishShift(shift,reason.isEmpty()?"已取消连拍":reason);return;}
        MovieTake clip=movie;
        if(clip!=null){
            pair();
            saving=true;movie=null;
            int missed=lost+pictures.size();
            releasePictures();
            disk.execute(()->{
                String result;
                try{result=clip.finish(reason,missed);}
                finally{RawHistory.endWrite();saving=false;}
                listener.notice(result);
            });
            return;
        }
        Take t=take;if(t==null)return;
        pair();
        saving=true;take=null;
        final int missed=lost;
        releasePictures();
        disk.execute(()->writer.execute(()->{
            String msg;
            try{msg=t.finish(reason,missed);}
            finally{RawHistory.endWrite();saving=false;}
            listener.notice(msg);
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
            if(movie!=null){
                try{movie.finish("前台已关闭",lost);}
                finally{movie=null;RawHistory.endWrite();}
            }
            writer.execute(()->{if(raw!=null)raw.close();});writer.shutdown();
        });disk.shutdown();
        events.quitSafely();
    }
}
