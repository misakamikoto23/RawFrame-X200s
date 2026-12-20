package lab.x200s.duet;

import android.annotation.SuppressLint;
import android.content.Context;
import android.hardware.camera2.*;
import android.hardware.camera2.params.*;
import android.os.Handler;
import android.util.Range;
import android.view.Surface;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;

/** One foreground session. Configuration and media I/O run off the camera callback thread. */
final class CameraPipe implements AutoCloseable {
    private final Handler events;
    private final CountDownLatch closed=new CountDownLatch(1);
    private final CompletableFuture<CameraDevice> opened=new CompletableFuture<>();
    private final CompletableFuture<CameraCaptureSession> ready=new CompletableFuture<>();
    private final CameraManager manager;
    private volatile boolean closing;
    private volatile String failure;
    private CameraDevice device;
    private CameraCaptureSession session;

    CameraPipe(Context context,Handler handler){
        manager=context.getSystemService(CameraManager.class);
        events=handler;
    }
    private void fail(String message){
        if(!closing)failure=message;
        opened.completeExceptionally(new IOException(message));
        ready.completeExceptionally(new IOException(message));
    }
    void health() throws IOException {
        if(failure!=null)throw new IOException(failure);
    }
    @SuppressLint("MissingPermission")
    void start(Surface screen,Track main,Track ultra,FrameLog metadata,boolean sensorTime,int wideSteps,long manualNs) throws Exception{
        CameraCharacteristics c=manager.getCameraCharacteristics("0");
        final boolean split=wideSteps!=0||manualNs>0;
        if(manualNs>0){
            Range<Long> times=c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
            Range<Integer> iso=c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
            if(times==null||!times.contains(manualNs)||iso==null||!iso.contains(Recorder.SHORT_ISO))
                throw new IOException("本机手动曝光范围不足");
        }
        if(wideSteps!=0){
            android.util.Rational step=c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
            Range<Integer> range=c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
            if(range==null||!range.contains(wideSteps)||step==null||Math.abs(step.doubleValue()-.1)>.00001)
                throw new IOException("此固件的曝光步进或范围与测试机不一致");
        }
        if(!c.getPhysicalCameraIds().containsAll(Arrays.asList("2","4")))
            throw new IOException("未找到 X200s 主摄及超广角");
        manager.openCamera("0",new CameraDevice.StateCallback(){
            public void onOpened(CameraDevice d){if(closing||!opened.complete(d))d.close();}
            public void onDisconnected(CameraDevice d){fail("相机连接中断");d.close();}
            public void onError(CameraDevice d,int reason){fail("相机错误 "+reason);d.close();}
            public void onClosed(CameraDevice d){closed.countDown();}
        },events);
        device=opened.get(4200,TimeUnit.MILLISECONDS);
        boolean dual=main!=null;
        CaptureRequest.Builder b=device.createCaptureRequest(dual?CameraDevice.TEMPLATE_RECORD:CameraDevice.TEMPLATE_PREVIEW);
        ArrayList<OutputConfiguration> config=new ArrayList<>();
        if(dual){
            for(Track t:new Track[]{main,ultra}){
                OutputConfiguration o=new OutputConfiguration(t.surface());
                o.setPhysicalCameraId(t==main?"2":"4");
                if(sensorTime)o.setTimestampBase(OutputConfiguration.TIMESTAMP_BASE_SENSOR);
                config.add(o);
                if(t==main||!split)b.addTarget(t.surface());
            }
        }
        if(screen!=null){
            if(!screen.isValid())throw new IOException("取景窗口已关闭");
            OutputConfiguration live=new OutputConfiguration(screen);
            if(split)live.setPhysicalCameraId("2");
            config.add(live);
            b.addTarget(screen);
        }
        b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,new Range<>(30,30));
        b.set(CaptureRequest.CONTROL_AE_MODE,CaptureRequest.CONTROL_AE_MODE_ON);
        b.set(CaptureRequest.CONTROL_AWB_MODE,CaptureRequest.CONTROL_AWB_MODE_AUTO);
        b.set(CaptureRequest.CONTROL_AF_MODE,CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
        b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF);
        b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,0);
        b.setTag(split?"A":"AB");
        CaptureRequest request=b.build(),second=null;
        if(split){
            if(screen!=null)b.removeTarget(screen);
            b.removeTarget(main.surface());
            b.addTarget(ultra.surface());
            if(manualNs>0){
                b.set(CaptureRequest.CONTROL_AE_MODE,CaptureRequest.CONTROL_AE_MODE_OFF);
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME,manualNs);
                b.set(CaptureRequest.SENSOR_SENSITIVITY,Recorder.SHORT_ISO);
                b.set(CaptureRequest.SENSOR_FRAME_DURATION,33333333L);
            }else b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,wideSteps);
            b.setTag("B");
            second=b.build();
        }
        SessionConfiguration sc=new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,config,events::post,
            new CameraCaptureSession.StateCallback(){
                public void onConfigured(CameraCaptureSession s){if(closing||!ready.complete(s))s.close();}
                public void onConfigureFailed(CameraCaptureSession s){fail("相机拒绝当前输出组合");s.close();}
            });
        sc.setSessionParameters(request);
        device.createCaptureSession(sc);
        session=ready.get(4500,TimeUnit.MILLISECONDS);
        health();
        if(second==null)session.setRepeatingRequest(request,metadata,events);
        else session.setRepeatingBurst(Arrays.asList(request,second),metadata,events);
    }
    void finishSequence(FrameLog log, Track main, Track ultra)throws Exception{
        // CameraDevice.close() can suppress pending results even after an image has reached
        // an encoder. Keep draining both while waiting for the last capture callback.
        session.stopRepeating();
        long until=android.os.SystemClock.elapsedRealtime()+1900;
        while(!log.sequenceComplete&&android.os.SystemClock.elapsedRealtime()<until){
            int n=main.drain()+ultra.drain();
            if(n==0)Thread.sleep(2);
        }
    }
    @Override public void close(){
        if(closing)return;
        closing=true;
        if(session!=null){
            try{session.stopRepeating();}catch(Exception ignored){}
            try{session.close();}catch(Exception ignored){}
        }
        if(device!=null){
            try{device.close();closed.await(1200,TimeUnit.MILLISECONDS);}catch(Exception ignored){}
        }else if(!opened.completeExceptionally(new IOException("相机打开超时"))&&!opened.isCompletedExceptionally()){
            CameraDevice d=opened.getNow(null);if(d!=null)d.close();
        }
        CountDownLatch barrier=new CountDownLatch(1);
        if(events.post(barrier::countDown))try{barrier.await(600,TimeUnit.MILLISECONDS);}catch(InterruptedException ignored){}
    }
}
