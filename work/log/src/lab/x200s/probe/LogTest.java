package lab.x200s.probe;
import android.content.Context;
import android.hardware.camera2.*;
import android.os.*;
import org.json.*;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.io.*;

final class LogTest {
    static JSONObject run(Context context,CameraDevice camera,CameraCharacteristics info,Handler h,AtomicBoolean cancel,int mode)throws Exception{
        int rate=mode==2||mode==5||mode==18||mode==19?24:(mode==6||mode==13)?15:30;
        boolean raw=(mode>=4&&mode<=6)||(mode>=8&&mode<=14)||mode==17||mode==19,synthetic=mode==0;
        long clock=SystemClock.elapsedRealtime();
        JSONObject t=new JSONObject().put("method",new String[]{"ramp","HLG30","HLG24","RAW-only","RAW-log","RAW-log24","RAW-log15","HLG-encoded","RAW-Record","RAW-Burst","RAW-PreviewYUV","RAW-RecordYUVBurst","RAW-DeepQueueBurst","RAW-Alternate15","RAW-Physical2","reserved","HLG30-15s","RAW30-15s","HLG24-15s","RAW24-15s"}[mode])
            .put("firmware",Build.DISPLAY).put("device",Build.MODEL).put("fpsTarget",rate);
        if(mode==3){
            JSONObject baseline=RawStream.run(camera,info,h,cancel,null);
            t.put("input",baseline).put("status",baseline.optString("status")).put("summary",baseline.optString("summary"));
            t.put("elapsedMs",SystemClock.elapsedRealtime()-clock);return t;
        }
        try(LogEncoder enc=new LogEncoder(3840,2160,rate,false,true);LogGpu gpu=new LogGpu(info)){
            gpu.openP010(enc,raw);
            t.put("gpu",gpu.stats);
            JSONObject src;
            if(synthetic){
                enc.collectTest=true;
                gpu.testCurves();
                for(int i=0;i<12&&!cancel.get();i++){enc.drain();gpu.synthetic(i);enc.drain();}
                src=new JSONObject().put("frames",12).put("synthetic",true);
            }else if(raw){
                src=RawStream.run(camera,info,h,cancel,(img,res)->{enc.drain();gpu.sensor(img,res);enc.drain();},rate,mode>=16?3:mode>=8?mode-7:0,mode>=16?15000000000L:2800000000L);
            }else{
                src=HlgStream.run(camera,info,h,cancel,img->{enc.drain();gpu.hlg(img);enc.drain();},rate,mode==7,mode>=16?15000:2700);
            }
            t.put("input",src);gpu.report();
            if(gpu.stats.optInt("frames")==0)throw new IOException("未收到有效图像 "+src.optString("summary"));
            JSONObject media=enc.finish();t.put("output",media);
            if(synthetic&&enc.config!=null&&enc.firstKeyframe!=null){
                // This encoder instance has only ever seen a generated gray ramp.
                try(FileOutputStream stream=context.openFileOutput("log-ramp.hevc",Context.MODE_PRIVATE)){
                    stream.write(enc.config);stream.write(enc.firstKeyframe);
                }
            }
            int n=media.optInt("frames");double fps=media.optDouble("fps",0);
            boolean count=n>0&&n==gpu.stats.optInt("frames")&&n==src.optInt("frames");
            boolean valid=count&&media.optBoolean("valid")&&gpu.stats.optInt("sampleBits")>=10
                &&(synthetic||"ok".equals(src.optString("status")))&&!cancel.get();
            if(synthetic)valid&=gpu.stats.getJSONObject("rawRamp").getDouble("maxErrorIn10BitCodes")<1.
                &&gpu.stats.getJSONObject("hlgRamp").getDouble("maxErrorIn10BitCodes")<1.;
            if(!raw&&!synthetic&&src.optInt("dataSpace")==0)t.put("notice","直出 Image 未带色彩标记，按请求的 HLG、BT.2020 有限范围处理。");
            t.put("frameCountsAgree",count).put("status",cancel.get()?"cancelled":valid?(fps>=rate*.95?"ok":"slow"):"unverified")
                .put("summary",String.format(Locale.ROOT,"%d 帧 · %.2f fps · P010 %d 位 · HEVC %d 位%s",n,fps,gpu.stats.optInt("sampleBits"),media.optInt("spsLumaBits"),media.optBoolean("hdrTagged")?" · HDR 标签待校正":""));
        }catch(Exception|LinkageError e){
            t.put("status",cancel.get()?"cancelled":"error").put("error",e.toString()).put("summary",String.valueOf(e.getMessage()));
        }
        t.put("elapsedMs",SystemClock.elapsedRealtime()-clock);return t;
    }
}
