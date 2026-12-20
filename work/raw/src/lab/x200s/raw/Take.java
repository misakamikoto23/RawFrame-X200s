package lab.x200s.raw;

import android.content.Context;
import android.hardware.camera2.*;
import android.media.Image;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;
import org.json.JSONObject;

/** Consecutive writes on one worker. An interrupted frame never has a .dng extension. */
final class Take {
    static final long RESERVE=2L*1024*1024*1024;
    final File dir;
    final String id;
    final int fps,orientation;
    final long wall=System.currentTimeMillis();
    private final FileOutputStream csv;
    volatile int saved,gaps;
    volatile double rate;
    volatile String problem="";
    long first,last,largest;
    static File root(Context ctx)throws IOException{
        File[] dirs=ctx.getExternalMediaDirs();
        if(dirs.length==0||dirs[0]==null)throw new IOException("存储空间不可用");
        File base=new File(dirs[0],"RawFrame");
        if(!base.isDirectory()&&!base.mkdirs())throw new IOException("无法新建 RawFrame 目录");
        File hide=new File(base,".nomedia");
        if(!hide.exists())hide.createNewFile();
        return base;
    }
    Take(File base,int fps,int orientation)throws IOException{
        if(base.getUsableSpace()<RESERVE+8*CinemaDng.BYTES)throw new IOException("空间不足，请至少留出 2.2 GiB");
        this.fps=fps;this.orientation=orientation;
        id=new SimpleDateFormat("'RF_'yyyyMMdd_HHmmss_SSS",Locale.US).format(new Date(wall));
        dir=new File(base,id);
        if(!dir.mkdir())throw new IOException("无法新建素材文件夹");
        csv=new FileOutputStream(new File(dir,"frames.csv"));
        try{csv.write("index,file,sensor_ns,relative_ns,interval_ns,exposure_ns,iso,focal_mm,focus_diopters,physical_id,camera_frame,nominal_fps,bytes\n".getBytes(StandardCharsets.UTF_8));}
        catch(IOException ex){csv.close();throw ex;}
    }
    void save(Image raw,TotalCaptureResult r,CameraCharacteristics info)throws Exception{
        long ts=raw.getTimestamp();
        if(last!=0&&ts<=last)throw new IOException("帧时间戳异常");
        if(saved%6==0&&dir.getUsableSpace()<RESERVE+6*CinemaDng.BYTES)
            throw new IOException("已接近 2 GiB 预留空间");
        if(saved==0)first=ts;
        String name=String.format(Locale.US,"%s_%06d.dng",id,saved);
        File target=new File(dir,name), part=new File(dir,".frame.part");
        CinemaDng.write(part,raw,info,r,id,saved,fps,orientation,wall+(ts-first)/1000000);
        if(target.exists()||!part.renameTo(target))throw new IOException("无法完成帧文件");
        long dt=last==0?0:ts-last;
        String data=saved+","+name+","+ts+","+(ts-first)+","+dt+","+
            r.get(CaptureResult.SENSOR_EXPOSURE_TIME)+","+r.get(CaptureResult.SENSOR_SENSITIVITY)+","+
            r.get(CaptureResult.LENS_FOCAL_LENGTH)+","+r.get(CaptureResult.LENS_FOCUS_DISTANCE)+","+
            r.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)+","+r.getFrameNumber()+","+fps+","+CinemaDng.BYTES+"\n";
        if(dt>1500000000L/fps)gaps++;
        largest=Math.max(dt,largest);
        last=ts; saved++;
        if(saved>1)rate=(saved-1)*1e9/(last-first);
        csv.write(data.getBytes(StandardCharsets.UTF_8));
    }
    String finish(String cause,int skipped){
        if(problem.isEmpty())problem=cause;
        try{try{csv.getFD().sync();}finally{csv.close();}}catch(Exception e){problem="时间戳表未正常关闭";}
        if(saved==0&&problem.isEmpty())problem="未收到完整 RAW 帧";
        try{
            JSONObject obj=new JSONObject().put("reel",id).put("width",CinemaDng.W).put("height",CinemaDng.H)
                .put("frames",saved).put("nominalFps",fps).put("sensorFps",rate).put("firstNs",first).put("lastNs",last)
                .put("maxIntervalNs",largest).put("longIntervals",gaps).put("skipped",skipped)
                .put("orientation",orientation).put("bytesPerFrame",CinemaDng.BYTES).put("note",problem);
            try(FileOutputStream file=new FileOutputStream(new File(dir,"take.json"))){
                file.write(obj.toString(2).getBytes(StandardCharsets.UTF_8));
            }
        }catch(Exception e){if(problem.isEmpty())problem="素材摘要写入失败";}
        if(!problem.isEmpty())return problem+" · 已保存 "+saved+" 帧";
        return String.format(Locale.CHINA,"已保存 %d 帧 · %.1f fps",saved,rate)+
            ((gaps+skipped)>0?" · 有间断":"");
    }
}
