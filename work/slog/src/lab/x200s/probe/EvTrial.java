package lab.x200s.probe;

import android.hardware.camera2.*;
import android.hardware.camera2.params.*;
import android.os.*;
import android.util.Range;
import android.util.Rational;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.*;

/** EV experiments for the 0 -> 2 + 4 configuration on V2458A only. No media file output. */
final class EvTrial {
    interface Progress {void update(int step,int total,String name);}
    private final String[] stages,titles;
    private static final String[] first={"meter","evWide","evMain","evOnlyWide","evBoth","reset",
        "mixed","manualSplit","sharedMain","sharedQuarter","reset2","fixed","fixedWide","fixedMain",
        "isoWide","bothDark","autoEnd","dualBurst","targetBurst","target60"};
    private static final String[] firstTitles={"基准 · 两路自动","超广角 −2 EV","反向 · 主摄 −2 EV","只覆盖超广角","全局 −2 EV 对照","自动测光复位",
        "主摄自动 + 超广手动","分别指定两路曝光","共用主摄测光值","共用超广减两档值","复测基准","共用 8 ms",
        "只改超广快门","只改主摄快门","只改超广 ISO","共用 2 ms 对照","自动曝光复核","双路长短交替","分时分镜头","分时请求 60 fps"};
    private CameraDevice device;
    private PairEncoder a,b;
    private int ev;
    private long mainNs=10000000L,wideNs=30000000L;
    private int mainIso=200,wideIso=200;
    private final AtomicBoolean cancel;
    private EvTrial(CameraDevice d,AtomicBoolean flag,boolean alternate){
        device=d;cancel=flag;
        stages=alternate?new String[]{"meter","targetSame","targetEv","targetReverse","reset","targetMix","targetLock","reset2","targetPlus","targetBurst","dualMix","autoEnd"}:first;
        titles=alternate?new String[]{"两路测光基准","分时自动 0 / 0","分时自动 0 / −2 EV","分时自动 −2 / 0 EV","恢复同时测光","分时自动 + 定量短曝","分时锁定自动 + 短曝","双路测光复位","分时自动 + 超广 −3 EV 快门","分时手动对照","两路同时 · 交替自动与短曝","复测双路自动"}:firstTitles;
    }

    static JSONObject test(CameraManager manager,CameraDevice d,CameraCharacteristics c,Handler h,
                           AtomicBoolean cancel,boolean alternate,Progress progress)throws Exception{
        return new EvTrial(d,cancel,alternate).execute(manager,c,h,progress);
    }
    private static JSONObject specs(CameraCharacteristics c)throws Exception{
        Rational s=c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
        Range<Integer> r=c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
        JSONObject j=new JSONObject().put("evStep",s==null?0:s.doubleValue())
            .put("evMin",r==null?0:r.getLower()).put("evMax",r==null?0:r.getUpper())
            .put("latency",c.get(CameraCharacteristics.SYNC_MAX_LATENCY))
            .put("isoRange",String.valueOf(c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)))
            .put("aeLockAvailable",c.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE));
        JSONArray keys=new JSONArray();
        for(CaptureRequest.Key<?> k:c.getAvailableCaptureRequestKeys()){
            String name=k.getName();
            if(!name.startsWith("android.")||name.startsWith("android.control.ae")||name.startsWith("android.sensor."))keys.put(name);
        }
        return j.put("publicRequestKeyNames",keys);
    }
    private static long med(JSONObject report,String key){
        ArrayList<Long> v=new ArrayList<>();JSONArray frames=report.optJSONArray("frames");
        if(frames==null)return 0;
        for(int i=Math.max(frames.length()/2,frames.length()-24);i<frames.length();i++){
            long n=frames.optJSONObject(i).optLong(key,0);if(n>0)v.add(n);
        }
        if(v.isEmpty())return 0;Collections.sort(v);return v.get(v.size()/2);
    }
    private void meter(JSONObject r){
        long t=med(r,"mainExposureNs"),u=med(r,"wideExposureNs");
        int x=(int)med(r,"mainIso"),y=(int)med(r,"wideIso");
        if(t>0&&u>0&&x>0&&y>0){
            mainNs=t;wideNs=u;mainIso=x;wideIso=y;
        }
    }
    private static void override(CaptureRequest.Builder q,String id,long ns,int iso){
        q.setPhysicalCameraKey(CaptureRequest.CONTROL_AE_MODE,0,id);
        q.setPhysicalCameraKey(CaptureRequest.SENSOR_EXPOSURE_TIME,ns,id);
        q.setPhysicalCameraKey(CaptureRequest.SENSOR_SENSITIVITY,iso,id);
        q.setPhysicalCameraKey(CaptureRequest.SENSOR_FRAME_DURATION,33333333L,id);
    }
    private CaptureRequest request(String mode,int lane,JSONObject desc)throws Exception{
        boolean singles=mode.startsWith("target");
        boolean burst=singles||mode.startsWith("dual");
        int rate=mode.equals("target60")?60:30;
        boolean wideAlone=mode.equals("evOnlyWide")||mode.equals("mixed");
        boolean physical=wideAlone||mode.equals("evWide")||mode.equals("evMain")||mode.equals("manualSplit")
             ||mode.equals("fixedWide")||mode.equals("fixedMain")||mode.equals("isoWide");
        Set<String> ids=wideAlone?Collections.singleton("4"):PairTrial.IDS;
        CaptureRequest.Builder q=physical?device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD,ids):
            device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
        if(!singles||lane==0)q.addTarget(a.surface());
        if(!singles||lane==1)q.addTarget(b.surface());
        q.setTag(burst?(lane==0?"A":"B"):mode);
        q.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,new Range<>(rate,rate));
        q.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,0);
        q.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,0);
        q.set(CaptureRequest.CONTROL_AF_MODE,CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
        long quarter=Math.max(100000L,wideNs/4);
        long ns=0;
        int iso=200;
        if(mode.equals("manualSplit")||mode.equals("sharedMain")){ns=mainNs;iso=mainIso;}
        if(mode.equals("sharedQuarter")){ns=quarter;iso=wideIso;}
        if(mode.startsWith("fixed"))ns=8000000L;
        if(mode.equals("isoWide")){ns=8000000L;iso=400;}
        if(mode.equals("bothDark"))ns=2000000L;
        if(burst){
            boolean bothManual=mode.equals("targetBurst")||mode.equals("target60")||mode.equals("dualBurst");
            boolean hybrid=mode.equals("targetMix")||mode.equals("targetLock")||mode.equals("targetPlus")||mode.equals("dualMix");
            if(bothManual||(hybrid&&lane==1)){ns=lane==0?mainNs:quarter;iso=lane==0?mainIso:wideIso;}
            if(mode.equals("targetPlus")&&lane==1)ns=Math.max(100000L,quarter/2);
            if(mode.equals("targetLock")&&lane==0)q.set(CaptureRequest.CONTROL_AE_LOCK,true);
        }
        int comp=(mode.equals("evBoth")||(mode.equals("targetEv")&&lane==1)||(mode.equals("targetReverse")&&lane==0))?ev:0;
        if(ns>0){
            if(ns>1000000000L/rate-100000L){
                long old=ns;ns=1000000000L/rate-100000L;
                iso=(int)Math.round(iso*(double)old/ns);
            }
            iso=Math.max(72,Math.min(iso,6400));
            q.set(CaptureRequest.CONTROL_AE_MODE,0);
            q.set(CaptureRequest.SENSOR_EXPOSURE_TIME,ns);
            q.set(CaptureRequest.SENSOR_SENSITIVITY,iso);
            q.set(CaptureRequest.SENSOR_FRAME_DURATION,Math.round(1e9/rate));
        }else{
            q.set(CaptureRequest.CONTROL_AE_MODE,1);
            q.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,comp);
        }
        if(mode.equals("evMain")||mode.equals("evWide")||mode.equals("evOnlyWide")){
            for(String id:ids){
                q.setPhysicalCameraKey(CaptureRequest.CONTROL_AE_MODE,1,id);
                q.setPhysicalCameraKey(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                    id.equals(mode.equals("evMain")?"2":"4")?ev:0,id);
            }
        }
        if(mode.equals("mixed")||mode.equals("manualSplit"))override(q,"4",quarter,wideIso);
        if(mode.equals("manualSplit"))override(q,"2",mainNs,mainIso);
        if(mode.equals("fixedWide")||mode.equals("fixedMain")||mode.equals("isoWide")){
            override(q,"2",mode.equals("fixedMain")?2000000L:8000000L,iso);
            override(q,"4",mode.equals("fixedWide")?2000000L:8000000L,mode.equals("isoWide")?100:iso);
        }
        desc.put("fps",rate).put("targets",singles?(lane==0?"2":"4"):"2+4").put("ae",ns==0)
            .put("globalNs",ns).put("globalIso",ns==0?0:iso).put("globalComp",comp);
        if(physical)for(String id:ids){
            JSONObject p=new JSONObject().put("aeMode",q.getPhysicalCameraKey(CaptureRequest.CONTROL_AE_MODE,id));
            if(p.optInt("aeMode",1)==0)p.put("ns",q.getPhysicalCameraKey(CaptureRequest.SENSOR_EXPOSURE_TIME,id))
                .put("iso",q.getPhysicalCameraKey(CaptureRequest.SENSOR_SENSITIVITY,id));
            else p.put("comp",q.getPhysicalCameraKey(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,id));
            desc.put(id,p);
        }
        return q.build();
    }
    void tick()throws Exception{
        PairTrial.check(cancel);int n=a.drain()+b.drain();if(n==0)Thread.sleep(3);
    }
    static JSONArray since(PairEncoder e,int prev)throws Exception{
        long[] stamps=e.timestamps();JSONArray out=new JSONArray();
        for(int i=prev;i<stamps.length;i++)out.put(stamps[i]);
        return out;
    }
    private JSONObject execute(CameraManager manager,CameraCharacteristics c,Handler h,Progress progress)throws Exception{
        JSONObject report=new JSONObject().put("model",Build.MODEL).put("firmware",Build.DISPLAY)
            .put("capabilities",PairTrial.capabilities(c)).put("test","exposure")
            .put("cameraIds",new JSONArray(Arrays.asList(manager.getCameraIdList()))).put("width",3840).put("height",2160);
        JSONArray combos=new JSONArray();
        for(Set<String> group:manager.getConcurrentCameraIds())combos.put(new JSONArray(group));
        report.put("concurrent",combos);
        for(String id:new String[]{"0","2","4"})report.put("id"+id,specs(manager.getCameraCharacteristics(id)));
        JSONObject spec=report.getJSONObject("id0");
        double step=spec.optDouble("evStep",0);
        ev=step>0?Math.max(spec.getInt("evMin"),(int)Math.round(-2/step)):0;
        report.put("compSteps",ev).put("compEv",ev*step);
        JSONArray phases=new JSONArray();report.put("phases",phases);
        ArrayList<PairEncoder.Shot[]> shots=new ArrayList<>();
        CameraCaptureSession s=null;
        CompletableFuture<CameraCaptureSession> configured=new CompletableFuture<>();
        final CountDownLatch closed=new CountDownLatch(1);
        try{
            a=new PairEncoder(3840,2160,30,"video/hevc");
            b=new PairEncoder(3840,2160,30,"video/hevc");
            OutputConfiguration oa=new OutputConfiguration(a.surface()),ob=new OutputConfiguration(b.surface());
            oa.setPhysicalCameraId("2");ob.setPhysicalCameraId("4");
            oa.setTimestampBase(OutputConfiguration.TIMESTAMP_BASE_SENSOR);ob.setTimestampBase(OutputConfiguration.TIMESTAMP_BASE_SENSOR);
            SessionConfiguration sc=new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,Arrays.asList(oa,ob),h::post,
                new CameraCaptureSession.StateCallback(){
                    public void onConfigured(CameraCaptureSession z){if(!configured.complete(z))z.close();}
                    public void onConfigureFailed(CameraCaptureSession z){configured.completeExceptionally(new IllegalStateException("配置失败"));z.close();}
                    public void onClosed(CameraCaptureSession z){closed.countDown();}
                });
            sc.setSessionParameters(request("meter",0,new JSONObject()));
            device.createCaptureSession(sc);s=configured.get(5,TimeUnit.SECONDS);
            for(int i=0;i<stages.length;i++){
                PairTrial.check(cancel);
                String mode=stages[i];
                progress.update(i+1,stages.length,titles[i]);
                JSONObject r=new JSONObject().put("stage",mode).put("title",titles[i])
                    .put("autoMainNs",mainNs).put("autoMainIso",mainIso).put("autoWideNs",wideNs).put("autoWideIso",wideIso);
                phases.put(r);
                int ca=a.count(),cb=b.count();
                EvLog log=new EvLog();
                boolean sent=false;
                try{
                    boolean burst=mode.startsWith("dual")||mode.startsWith("target");
                    JSONObject ra=new JSONObject(),rb=new JSONObject();r.put("requestA",ra);
                    CaptureRequest qa=request(mode,0,ra);
                    if(burst){
                        r.put("requestB",rb);CaptureRequest qb=request(mode,1,rb);
                        s.setRepeatingBurst(Arrays.asList(qa,qb),log,h);
                    }else s.setRepeatingRequest(qa,log,h);
                    sent=true;
                    long now=SystemClock.elapsedRealtime(),until=now+(burst?2400:mode.equals("meter")?2850:1820);
                    boolean asked=false;
                    while(SystemClock.elapsedRealtime()<until){
                        tick();
                        if(!asked&&SystemClock.elapsedRealtime()>until-410){asked=true;a.requestKey();b.requestKey();}
                    }
                }catch(CancellationException e){throw e;}
                catch(Exception e){r.put("error",e.toString());}
                finally{
                    if(sent)try{s.stopRepeating();}catch(Exception ignored){}
                }
                long end=SystemClock.elapsedRealtime()+900;
                while(sent&&!log.done&&SystemClock.elapsedRealtime()<end)tick();
                long settle=SystemClock.elapsedRealtime()+95;
                while(SystemClock.elapsedRealtime()<settle)tick();
                JSONObject reads=log.report();
                r.put("read",reads).put("mainPtsUs",since(a,ca)).put("widePtsUs",since(b,cb));
                shots.add(new PairEncoder.Shot[]{a.takeShot(),b.takeShot()});
                if(mode.equals("meter")||mode.startsWith("reset")||mode.equals("autoEnd"))meter(reads);
                r.put("medianMainNs",med(reads,"mainExposureNs")).put("medianWideNs",med(reads,"wideExposureNs"))
                    .put("medianMainIso",med(reads,"mainIso")).put("medianWideIso",med(reads,"wideIso"));
            }
            report.put("mainEncoder",a.report().optString("encoder")).put("wideEncoder",b.report().optString("encoder"));
        }catch(CancellationException e){return report.put("status","cancelled").put("summary","已停止");}
        catch(Exception e){report.put("problem",e.toString());}
        finally{
            configured.cancel(false);
            if(s!=null)try{s.close();closed.await(700,TimeUnit.MILLISECONDS);}catch(Exception ignored){}
            if(a!=null)a.close();if(b!=null)b.close();
        }
        for(int i=0;i<shots.size()&&!cancel.get();i++){
            progress.update(i+1,shots.size(),"核对亮度 · "+titles[i]);
            JSONObject r=phases.getJSONObject(i);
            r.put("mainKey",shots.get(i)[0].inspect()).put("wideKey",shots.get(i)[1].inspect());
        }
        if(report.has("problem"))return report.put("status","error").put("summary",report.getString("problem"));
        if(stages!=first){
            return report.put("status",cancel.get()?"cancelled":"ok").put("summary","分时与自动曝光共 "+shots.size()+" 组。请核对每条请求回读、时间差及画面亮度。");
        }
        JSONObject z=phases.getJSONObject(1);
        String msg=String.format(Locale.ROOT,"已测 %d 组，超广角请求 %.2f EV\n主摄 %.2f ms · ISO %d\n超广 %.2f ms · ISO %d\n请对照基准与各阶段回读，详见 JSON",
            shots.size(),ev*step,z.optLong("medianMainNs")/1e6,z.optInt("medianMainIso"),z.optLong("medianWideNs")/1e6,z.optInt("medianWideIso"));
        return report.put("status",cancel.get()?"cancelled":"ok").put("summary",msg);
    }
}
