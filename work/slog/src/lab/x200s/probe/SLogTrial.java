package lab.x200s.probe;

import android.content.Context;
import android.hardware.camera2.*;
import android.os.*;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.*;

/** Sole output is a JSON measurement. Neither sensor pixels nor HEVC are persisted. */
final class SLogTrial {
    private static final int FPS=30;
    private static final long NS=30_000_000_000L;
    static JSONObject run(Context ctx,CameraDevice camera,CameraCharacteristics info,
                          Handler h,AtomicBoolean cancel)throws Exception{
        long start=SystemClock.elapsedRealtime();
        PowerManager pm=ctx.getSystemService(PowerManager.class);
        JSONObject report=new JSONObject().put("method","RAW-SLog3-30p-30s")
            .put("firmware",Build.DISPLAY).put("device",Build.MODEL).put("fpsTarget",FPS)
            .put("targetDurationMs",NS/1000000).put("thermalStart",pm.getCurrentThermalStatus());
        try(LogEncoder enc=new LogEncoder(3840,2160,FPS,false,true,true);LogGpu gpu=new LogGpu(info,true)){
            report.put("gpu",gpu.stats);
            gpu.openP010(enc,true);
            SLog3.Samples work=new SLog3.Samples();
            long wall=SystemClock.elapsedRealtime(),thread=SystemClock.currentThreadTimeMillis(),cpu=android.os.Process.getElapsedCpuTime();
            JSONObject src=RawStream.run(camera,info,h,cancel,(img,r)->{
                long begin=SLog3.now();
                enc.drain();gpu.sensor(img,r);enc.drain();
                work.add(SLog3.now()-begin);
            },FPS,3,NS);
            report.put("input",src).put("processWall",work.report())
                .put("benchWallMs",SystemClock.elapsedRealtime()-wall)
                .put("threadCpuMs",SystemClock.currentThreadTimeMillis()-thread)
                .put("processCpuMs",android.os.Process.getElapsedCpuTime()-cpu);
            gpu.report();
            if(gpu.stats.optInt("frames")==0)throw new IllegalStateException("没有收到 RAW · "+src.optString("summary"));
            JSONObject media=enc.finish();report.put("output",media);
            JSONArray ts=src.getJSONArray("timestampsNs"),pts=media.getJSONArray("presentationTimeUs");
            int n=ts.length();boolean agree=n>1&&n==pts.length()&&n==gpu.stats.optInt("frames")
                &&n==media.optInt("submittedFrames")&&n==work.ns.size();
            long maxError=0;
            for(int i=0;i<Math.min(n,pts.length());i++){
                long diff=(ts.getLong(i)-ts.getLong(0))/1000L-(pts.getLong(i)-pts.getLong(0));
                maxError=Math.max(maxError,Math.abs(diff));
            }
            boolean curve=gpu.stats.getJSONObject("ramp").optBoolean("pass")
                &&gpu.stats.getJSONObject("anchors").optBoolean("pass");
            boolean transport=media.optInt("spsFullRange",-1)==1&&media.optInt("spsMatrix",-1)==1
                &&media.optBoolean("spsVuiParsed")&&!media.optBoolean("hdrTagged");
            boolean clean=src.optInt("captureFailures")==0&&src.optInt("buffersLost")==0
                &&src.optInt("estimatedDropped")==0&&src.optInt("skippedFrameNumbers")==0
                &&src.optInt("unmatched")==0&&src.optInt("nonIncreasing")==0
                &&src.getJSONArray("errors").length()==0&&media.optInt("gapCount")==0;
            boolean valid=agree&&curve&&maxError<=1&&media.optBoolean("valid")
                &&"ok".equals(src.optString("status"))&&gpu.stats.optInt("wbFrames")==n&&gpu.stats.optInt("matrixFrames")==n
                &&gpu.stats.getJSONObject("outputSample0").optInt("invalidPadding")==0;
            double fps=media.optDouble("fps",0);
            boolean realtime=valid&&clean&&Math.abs(fps-FPS)<FPS*.01
                &&src.optDouble("wallFps",0)>=FPS*.98&&n>=FPS*29&&media.optDouble("deliveryFps",0)>=FPS*.98;
            report.put("frameCountsAgree",agree).put("maxPtsErrorUs",maxError).put("syntheticPass",curve)
                .put("spsTransportConfirmed",transport).put("noGaps",clean).put("realtime",realtime)
                .put("status",cancel.get()?"cancelled":!valid?"unverified":!realtime?"slow":!transport?"unverified":"ok")
                .put("summary",String.format(Locale.ROOT,"%d 帧 · %.3f fps · 逐帧均值 %.2f ms · %s%s",
                    n,fps,src.optDouble("avgProcessMs"),curve?"曲线通过":"曲线待核对",transport?"":" · 全范围标签待核对"));
        }catch(Exception|LinkageError ex){
            report.put("status",cancel.get()?"cancelled":"error").put("error",ex.toString()).put("summary",String.valueOf(ex.getMessage()));
        }
        return report.put("elapsedMs",SystemClock.elapsedRealtime()-start).put("thermalEnd",pm.getCurrentThermalStatus());
    }
}
