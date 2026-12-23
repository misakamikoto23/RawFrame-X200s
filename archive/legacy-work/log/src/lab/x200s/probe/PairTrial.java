package lab.x200s.probe;

import android.hardware.camera2.*;
import android.hardware.camera2.params.*;
import android.os.*;
import android.util.Range;
import android.view.Surface;
import org.json.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Only used with logical ID 0 on V2458A. One repeating request targets both physical outputs. */
final class PairTrial {
    static final String MAIN="2",WIDE="4";
    static final Set<String> IDS=Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList(MAIN,WIDE)));
    static class Spec {
        int w,h,ww,wh,fps;
        String program,mime;
        int route=-1;
        int period=0;
        Spec route(int r){route=r;return this;}
        Spec length(int millis){period=millis;return this;}
        boolean yuv;
        Spec(int w,int h,int ww,int wh,int fps,String program,String mime) {
            this.w=w;this.h=h;this.ww=ww;this.wh=wh;this.fps=fps;
            this.program=program;this.mime=mime;this.yuv=mime.equals("YUV");
        }
        String name(){
            String size=w==ww&&h==wh?"双 "+w+"×"+h:w+"×"+h+" + "+ww+"×"+wh;
            String suffix=program.equals("auto")?"":program.equals("ab")?" · 16/4 ms":
                program.equals("ba")?" · 4/16 ms":program.equals("isoA")?" · ISO 100/400":
                program.equals("isoB")?" · ISO 400/100":program.equals("same")?" · 同曝光":" · 手动";
            if(program.equals("splitA")||program.equals("splitB"))suffix=program.equals("splitA")?" · 主 16 / 超广 4":" · 主 4 / 超广 16";
            return size+" "+fps+"p "+(yuv?"YUV":mime.equals("video/hevc")?"HEVC":"AVC")+suffix+
                    (route<0?"":" · "+routes[route])+(period>0?" · "+period/1000+"秒":"");
        }
    }
    static Spec v(int w,int h,int fps){return new Spec(w,h,w,h,fps,"auto","video/avc");}
    static Spec y(String program){return new Spec(1280,720,1280,720,30,program,"YUV");}
    static final String[] routes={"物理 2+4","逻辑 1× + 4","物理 4+2","4 + 逻辑 1×","2 + 逻辑 0.67×","物理 2+4 带逻辑流"};
    // Indices start at 22 in the application.
    static final Spec[] specs={
        y("auto"), y("same"), y("ab"), y("ba"), y("isoA"), y("isoB"),
        v(1280,720,30),v(1920,1080,30),v(2560,1440,30),v(3840,2160,30),
        v(3840,2160,24),v(1920,1080,24),v(1280,720,60),v(1920,1080,60),
        v(2560,1440,60),v(3840,2160,60),new Spec(3840,2160,1920,1080,30,"auto","video/avc"),
        new Spec(1920,1080,1920,1080,30,"ab","video/avc"),new Spec(1920,1080,1920,1080,30,"ba","video/avc"),
        new Spec(3840,2160,3840,2160,30,"auto","video/hevc"),
        new Spec(1920,1080,1920,1080,60,"manual","video/avc"),
        new Spec(3840,2160,3840,2160,60,"manual","video/avc"),
        new Spec(4096,3072,4080,3060,30,"auto","video/hevc"),
        new Spec(4032,3024,4032,3024,30,"auto","video/hevc"),
        new Spec(1920,1080,1920,1080,30,"auto","YUV"),
        new Spec(3840,2160,3840,2160,30,"auto","YUV"),
        new Spec(640,480,640,480,30,"auto","YUV"),v(640,480,30),
        new Spec(3840,2160,3840,2160,30,"ab","video/avc"),
        new Spec(1280,720,1280,720,60,"auto","YUV"),
        new Spec(3840,2160,3840,2160,24,"auto","video/hevc"),
        new Spec(4096,2304,4080,2296,30,"auto","video/hevc"),
        new Spec(1920,1080,1920,1080,30,"auto","video/hevc"),
        v(640,480,60),
        y("auto").route(0),v(1920,1080,30).route(0),
        y("auto").route(1),v(1920,1080,30).route(1),
        y("auto").route(2),v(1920,1080,30).route(2),
        y("auto").route(3),v(1920,1080,30).route(3),
        y("auto").route(4),v(1920,1080,30).route(4),
        y("auto").route(5),v(1920,1080,30).route(5),
        y("splitA"),y("splitB"),
        new Spec(3840,2160,3840,2160,30,"auto","video/hevc").length(12_000),
        new Spec(4096,3072,4080,3060,30,"auto","video/hevc").length(10_000),
        new Spec(4032,3024,4032,3024,30,"auto","video/hevc").length(10_000)
    };
    static final int[] matrix={56,57,58,59,60,61,62,63,64,65,66,67,
        23,24,25,26,27,68,69,39,40,31,70,72,71,53,32,38,34,35,36,37,42,43,50,46,47,51,55,28,30,33};
    static int videoRoute=-1,yuvRoute=-1;
    static void resetRoutes(){videoRoute=yuvRoute=-1;}
    static JSONObject capabilities(CameraCharacteristics c)throws JSONException{
        JSONObject j=new JSONObject();
        if(Build.VERSION.SDK_INT<28)return j;
        Integer sync=c.get(CameraCharacteristics.LOGICAL_MULTI_CAMERA_SENSOR_SYNC_TYPE);
        j.put("physicalIds",new JSONArray(c.getPhysicalCameraIds()))
            .put("syncType",sync==null?"UNKNOWN":sync==1?"CALIBRATED":"APPROXIMATE")
            .put("syncValue",sync).put("timestampSource",c.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE));
        List<CaptureRequest.Key<?>> keys=c.getAvailablePhysicalCameraRequestKeys();
        JSONArray a=new JSONArray();
        if(keys!=null)for(CaptureRequest.Key<?> key:keys)a.put(key.getName());
        return j.put("physicalRequestKeys",a).put("keysReported",keys!=null)
            .put("exposureOverride",keys!=null&&keys.contains(CaptureRequest.SENSOR_EXPOSURE_TIME))
            .put("isoOverride",keys!=null&&keys.contains(CaptureRequest.SENSOR_SENSITIVITY));
    }
    private static final class Open extends CameraCaptureSession.StateCallback{
        final CompletableFuture<CameraCaptureSession> ready=new CompletableFuture<>();
        final CountDownLatch closed=new CountDownLatch(1);
        @Override public void onConfigured(CameraCaptureSession s){if(!ready.complete(s))s.close();}
        @Override public void onConfigureFailed(CameraCaptureSession s){
            ready.completeExceptionally(new UnsupportedOperationException("相机拒绝双路配置"));
            try{s.close();}catch(Exception ignored){}
        }
        @Override public void onClosed(CameraCaptureSession s){closed.countDown();}
        CameraCaptureSession await(AtomicBoolean cancel)throws Exception{
            long end=SystemClock.elapsedRealtime()+4200;
            while(SystemClock.elapsedRealtime()<end){
                check(cancel);
                try{return ready.get(60,TimeUnit.MILLISECONDS);}catch(TimeoutException ignored){}
                catch(ExecutionException ex){throw (Exception)ex.getCause();}
            }
            throw new TimeoutException("双摄会话配置超时");
        }
        void finish(){
            if(!ready.isDone())ready.cancel(false);
            if(ready.isCompletedExceptionally())return;
            CameraCaptureSession s=ready.getNow(null);
            if(s!=null){
                try{s.stopRepeating();}catch(Exception ignored){}
                try{s.close();closed.await(450,TimeUnit.MILLISECONDS);}catch(Exception ignored){}
            }
        }
    }
    static void check(AtomicBoolean cancel){
        if(cancel.get()||Thread.currentThread().isInterrupted())throw new CancellationException("已停止");
    }
    private static CaptureRequest request(CameraDevice d,CameraCharacteristics c,Spec spec,Surface a,Surface b,Surface extra,int route,JSONObject out)throws Exception{
        String p=spec.program;
        boolean split=p.startsWith("split");
        boolean diff=p.equals("ab")||p.equals("ba")||p.startsWith("iso")||split;
        int template=spec.yuv?CameraDevice.TEMPLATE_PREVIEW:CameraDevice.TEMPLATE_RECORD;
        boolean logicalMain=route==1||route==3,logicalWide=route==4;
        Set<String> active=logicalMain?Collections.singleton(WIDE):logicalWide?Collections.singleton(MAIN):IDS;
        CaptureRequest.Builder builder=diff?d.createCaptureRequest(template,active):d.createCaptureRequest(template);
        if(route==2||route==3){builder.addTarget(b);builder.addTarget(a);}
        else{builder.addTarget(a);builder.addTarget(b);}
        if(extra!=null)builder.addTarget(extra);
        if(Build.VERSION.SDK_INT>=30&&(logicalMain||logicalWide))
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO,logicalWide?.67f:1f);
        Range<Integer>[] ranges=c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        Range<Integer> target=new Range<>(spec.fps,spec.fps);
        if(ranges==null||!Arrays.asList(ranges).contains(target))
            throw new UnsupportedOperationException("未声明固定 "+spec.fps+" fps 档位");
        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,target);
        if(!p.equals("auto")){
            int isoA=p.equals("isoA")?100:p.equals("isoB")?400:200;
            int isoB=p.equals("isoA")?400:p.equals("isoB")?100:200;
            long timeA=p.equals("ab")||p.equals("splitA")?16000000L:p.equals("ba")||p.equals("splitB")?4000000L:8000000L;
            long timeB=p.equals("ab")||p.equals("splitA")?4000000L:p.equals("ba")||p.equals("splitB")?16000000L:8000000L;
            long frame=Math.round(1e9/spec.fps);
            out.put("targetMainNs",timeA).put("targetWideNs",timeB).put("targetMainIso",isoA).put("targetWideIso",isoB);
            builder.set(CaptureRequest.CONTROL_AE_MODE,0);
            long base=logicalWide?timeB:logicalMain||split?timeA:8000000L;
            int baseIso=logicalWide?isoB:logicalMain?isoA:200;
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME,base);
            builder.set(CaptureRequest.SENSOR_SENSITIVITY,baseIso);
            out.put("baseNs",base).put("baseIso",baseIso);
            builder.set(CaptureRequest.SENSOR_FRAME_DURATION,frame);
            if(diff){
                // Alternate the global control as well in the split and logical tests.
                List<CaptureRequest.Key<?>> keys=c.getAvailablePhysicalCameraRequestKeys();
                for(String id:active){
                    if(split||keys!=null&&keys.contains(CaptureRequest.CONTROL_AE_MODE))
                        builder.setPhysicalCameraKey(CaptureRequest.CONTROL_AE_MODE,0,id);
                    if(!p.startsWith("iso")||keys!=null&&keys.contains(CaptureRequest.SENSOR_EXPOSURE_TIME))
                        builder.setPhysicalCameraKey(CaptureRequest.SENSOR_EXPOSURE_TIME,id.equals(MAIN)?timeA:timeB,id);
                    if(split||p.startsWith("iso")||keys!=null&&keys.contains(CaptureRequest.SENSOR_SENSITIVITY))
                        builder.setPhysicalCameraKey(CaptureRequest.SENSOR_SENSITIVITY,id.equals(MAIN)?isoA:isoB,id);
                    if(split||keys!=null&&keys.contains(CaptureRequest.SENSOR_FRAME_DURATION))
                        builder.setPhysicalCameraKey(CaptureRequest.SENSOR_FRAME_DURATION,frame,id);
                }
            }
        }
        return builder.build();
    }
    static JSONObject run(CameraDevice d,CameraCharacteristics c,Spec spec,Handler handler,AtomicBoolean cancel)throws Exception{
        JSONObject out=new JSONObject().put("dual",true).put("kind",spec.yuv?"yuv":"video")
            .put("w",spec.w).put("h",spec.h).put("ww",spec.ww).put("wh",spec.wh)
            .put("fps",spec.fps).put("program",spec.program).put("mime",spec.mime);
        if(Build.VERSION.SDK_INT<29||!c.getPhysicalCameraIds().containsAll(IDS))
            return out.put("status","unsupported").put("summary","请切换到 X200s 后置逻辑 ID 0");
        int route=spec.route>=0?spec.route:Math.max(0,spec.yuv?yuvRoute:videoRoute);
        boolean logicalMain=route==1||route==3,logicalWide=route==4;
        out.put("route",route).put("routing",routes[route]);
        PairStats stats=new PairStats(MAIN,WIDE,logicalMain?MAIN:logicalWide?WIDE:null);
        PairYuv ya=null,yb=null,extra=null;
        PairEncoder ea=null,eb=null;
        Open gate=new Open();
        String stage="创建双路输出";
        long tick=SystemClock.elapsedRealtime();
        try{
            check(cancel);
            Surface a,b;
            if(spec.yuv){
                ya=new PairYuv(spec.w,spec.h,handler);yb=new PairYuv(spec.ww,spec.wh,handler);
                a=ya.surface();b=yb.surface();
            }else{
                ea=new PairEncoder(spec.w,spec.h,spec.fps,spec.mime);
                eb=new PairEncoder(spec.ww,spec.wh,spec.fps,spec.mime);
                a=ea.surface();b=eb.surface();
            }
            check(cancel);
            stage="设置请求";
            OutputConfiguration ca=new OutputConfiguration(a),cb=new OutputConfiguration(b);
            if(!logicalMain)ca.setPhysicalCameraId(MAIN);
            if(!logicalWide)cb.setPhysicalCameraId(WIDE);
            List<OutputConfiguration> cfg=new ArrayList<>();
            if(route==2||route==3){cfg.add(cb);cfg.add(ca);}else{cfg.add(ca);cfg.add(cb);}
            if(route==5){extra=new PairYuv(640,480,handler);cfg.add(new OutputConfiguration(extra.surface()));}
            CaptureRequest req=request(d,c,spec,a,b,extra==null?null:extra.surface(),route,out);
            SessionConfiguration conf=new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                cfg,handler::post,gate);
            conf.setSessionParameters(req);
            stage="配置会话";
            try{out.put("preflight",d.isSessionConfigurationSupported(conf));}
            catch(Exception e){out.put("preflightError",e.toString());}
            // Preflight is advisory. Record actual session and output results.
            d.createCaptureSession(conf);
            CameraCaptureSession session=gate.await(cancel);
            check(cancel);
            stage="双路采集";
            session.setRepeatingRequest(req,stats,handler);
            long start=SystemClock.elapsedRealtime(),first=0;
            long period=spec.period>0?spec.period:spec.yuv?1650:2400;
            while(true){
                check(cancel);
                if(!spec.yuv){ea.drain();eb.drain();}
                long now=SystemClock.elapsedRealtime();
                if(first==0&&(spec.yuv?(ya.count()>0&&yb.count()>0):(ea.count()>0&&eb.count()>0)))first=now;
                if(first!=0&&now-first>=period)break;
                if(first==0&&now-start>3500)throw new TimeoutException("未同时收到两路输出");
                Thread.sleep(spec.yuv?10:3);
            }
            out.put("activeWallMs",SystemClock.elapsedRealtime()-first).put("startupMs",first-start);
            stage="核对输出";
            JSONObject j1=spec.yuv?ya.report():ea.report(),j2=spec.yuv?yb.report():eb.report();
            out.put("main",j1).put("wide",j2);
            JSONObject meta=stats.report();
            out.put("stats",meta);
            if(extra!=null)out.put("logicalControl",extra.report());
            if(!spec.yuv){
                gate.finish();
                ea.close();eb.close();
                stage="检查双路关键帧";
                check(cancel);
                j1.put("decoded",ea.inspect());
                check(cancel);
                j2.put("decoded",eb.inspect());
            }
            JSONObject dc1=spec.yuv?j1:j1.getJSONObject("decoded"),dc2=spec.yuv?j2:j2.getJSONObject("decoded");
            boolean aOk=dc1.optBoolean("usable"),bOk=dc2.optBoolean("usable");
            boolean hasPicture=aOk&&bOk;
            boolean decoderError=dc1.has("error")||dc2.has("error");
            int verified=0;
            JSONArray reads=meta.getJSONArray("frames");
            for(int i=0;i<reads.length();i++){
                JSONObject f=reads.getJSONObject(i);
                if(f.optBoolean("paired")&&Math.abs(f.optDouble("mainFocalLengthMm")-5.6)<.1&&
                   Math.abs(f.optDouble("wideFocalLengthMm")-2.32)<.1&&
                   (!logicalMain||MAIN.equals(f.optString("activeId")))&&
                   (!logicalWide||WIDE.equals(f.optString("activeId"))))verified++;
            }
            boolean idsOk=verified>=5&&verified>=reads.length()*.9;
            out.put("imageVerified",hasPicture).put("idVerified",idsOk).put("identifiedPairs",verified);
            double f1=j1.optDouble("measuredFps",0),f2=j2.optDouble("measuredFps",0);
            boolean valid=spec.yuv?ya.count()>8&&yb.count()>8:
                j1.optBoolean("confirmedSize")&&j2.optBoolean("confirmedSize")&&
                j1.optLong("spanUs")>=1000000&&j2.optLong("spanUs")>=1000000&&
                j1.optInt("keyframes")>0&&j2.optInt("keyframes")>0;
            boolean rate=valid&&Math.abs(f1-spec.fps)<=spec.fps*.04&&Math.abs(f2-spec.fps)<=spec.fps*.04;
            int n=meta.optInt("pairs");
            out.put("bothStreams",valid).put("rateMet",rate).put("status",!valid?"error":decoderError?"decodeError":!hasPicture?"blank":!idsOk?"unverified":!rate?"slow":"ok");
            if(valid&&hasPicture&&idsOk&&spec.route>=0){
                if(spec.yuv&&yuvRoute<0)yuvRoute=route;
                if(!spec.yuv&&videoRoute<0)videoRoute=route;
            }
            String summary=String.format(Locale.ROOT,"主摄 %.2f · 超广 %.2f fps",f1,f2);
            summary+="\n"+routes[route]+"　"+(decoderError?"解码未确认":hasPicture?"两路有画面":(!aOk?"主摄 ":"")+(!bOk?"超广 ":"")+"疑似空帧");
            if(n>0)summary+=String.format(Locale.ROOT,"\n%d 对回读　时间戳差 P95 %.3f ms",n,meta.optDouble("startAbsP95Us")/1000.);
            else summary+="，缺少成对物理回读";
            if(!spec.program.equals("auto")&&n>0){
                JSONArray rows=meta.optJSONArray("frames"); int matched=0,total=0;
                for(int i=5;i<rows.length();i++){
                    JSONObject row=rows.getJSONObject(i);
                    if(!row.optBoolean("paired"))continue;
                    total++;
                    if(Math.abs(row.optLong("mainExposureNs")-out.optLong("targetMainNs"))<150000&&
                       Math.abs(row.optLong("wideExposureNs")-out.optLong("targetWideNs"))<150000&&
                       Math.abs(row.optInt("mainIso")-out.optInt("targetMainIso"))<=5&&
                       Math.abs(row.optInt("wideIso")-out.optInt("targetWideIso"))<=5)matched++;
                }
                out.put("matchedAfterWarmup",matched).put("checkedAfterWarmup",total);
                summary+="\n快门和 ISO 符合请求　"+matched+"/"+total+" 对";
                if(total==0||matched<.95*total)out.put("exposureWarning",true);
            }
            out.put("summary",summary);
        }catch(Exception e){
            out.put("failedAt",stage).put("error",e.toString()).put("status",cancel.get()?"cancelled":e instanceof UnsupportedOperationException?"unsupported":"error");
            out.put("summary",stage+" · "+e.getClass().getSimpleName()+" "+e.getMessage());
            try{
                if(ea!=null)out.put("main",ea.report());
                if(eb!=null)out.put("wide",eb.report());
                if(ya!=null)out.put("main",ya.report());
                if(yb!=null)out.put("wide",yb.report());
                out.put("stats",stats.report());
            }catch(Exception ignored){}
        }finally{
            gate.finish();
            if(ya!=null)ya.close();if(yb!=null)yb.close();if(extra!=null)extra.close();
            if(ea!=null)ea.close();if(eb!=null)eb.close();
        }
        return out.put("elapsedMs",SystemClock.elapsedRealtime()-tick);
    }
}
