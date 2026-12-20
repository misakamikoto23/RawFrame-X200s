package lab.x200s.raw;

import android.content.Context;
import android.hardware.camera2.*;
import android.media.Image;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.*;
import android.os.PowerManager;
import android.os.SystemClock;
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
    final PixelCodec codec;
    final boolean bench;
    final File report;
    final PowerManager power;
    final int thermalStart;
    final long startTime=SystemClock.elapsedRealtime();
    final ExecutorService drain=Executors.newSingleThreadExecutor();
    final Semaphore limit=new Semaphore(12);
    volatile long bytesTotal;
    long sumEncodeNs,sumWriteNs,maxWriteNs,queuedAt;
    int fallbacks,compared,peak;
    volatile int synced;
    int pending;
    private void forceAndRemove(File f,long expected){
        try{
            try(RandomAccessFile raf=new RandomAccessFile(f,"rw")){
                if(raf.length()!=expected)throw new IOException("临时帧长度错误");
                raf.getChannel().force(false);
                synced++;
            }
        }catch(Exception e){problem="测试写盘未完成 · "+e.getMessage();}
        finally{
            // Only files allocated by this benchmark, never camera roll or user takes.
            if(!f.delete())problem="本次临时帧清理失败";
            limit.release();
        }
    }
    static File root(Context ctx)throws IOException{
        File[] dirs=ctx.getExternalMediaDirs();
        if(dirs.length==0||dirs[0]==null)throw new IOException("存储空间不可用");
        File base=new File(dirs[0],"RawFrame");
        if(!base.isDirectory()&&!base.mkdirs())throw new IOException("无法新建 RawFrame 目录");
        File hide=new File(base,".nomedia");
        if(!hide.exists())hide.createNewFile();
        return base;
    }
    final String lensId;
    Take(File base,int fps,int orientation,int mode,boolean bench,PowerManager power,String lensId)throws IOException{
        this.lensId=lensId;
        this.bench=bench;this.power=power;this.thermalStart=power.getCurrentThermalStatus();
        codec=new PixelCodec(mode);
        if(base.getUsableSpace()<RESERVE+8*CinemaDng.BYTES)throw new IOException("空间不足，请至少留出 2.2 GiB");
        this.fps=fps;this.orientation=orientation;
        id=new SimpleDateFormat("'RF_'yyyyMMdd_HHmmss_SSS",Locale.US).format(new Date(wall));
        dir=new File(base,bench?".bench_"+id:id);
        report=bench?new File(base.getParentFile(),"BenchReports/"+id):dir;
        if(bench&&!report.mkdirs())throw new IOException("无法创建测试报告目录");
        if(!dir.mkdir())throw new IOException("无法新建素材文件夹");
        csv=new FileOutputStream(new File(report,"frames.csv"));
        try{csv.write("index,file,sensor_ns,relative_ns,interval_ns,exposure_ns,iso,focal_mm,focus_diopters,physical_id,camera_frame,nominal_fps,bytes,mode,encode_ns,write_ns,checked,backlog,wall_ms\n".getBytes(StandardCharsets.UTF_8));}
        catch(IOException ex){csv.close();throw ex;}
    }
    void save(Image raw,TotalCaptureResult r,TotalCaptureResult total,CameraCharacteristics info,PixelCodec.Bank bank,int depth)throws Exception{
        long ts=raw.getTimestamp();
        if(last!=0&&ts<=last)throw new IOException("帧时间戳异常");
        if(saved%6==0&&dir.getUsableSpace()<RESERVE+6*CinemaDng.BYTES)
            throw new IOException("已接近 2 GiB 预留空间");
        if(saved==0)first=ts;
        String name=String.format(Locale.US,"%s_%06d.dng",id,saved);
        File target=new File(dir,name), part=new File(dir,".frame.part");
        if(bench)limit.acquire();
        long start=System.nanoTime();
        CinemaDng.write(part,raw,info,r,total,lensId,id,saved,fps,orientation,wall+(ts-first)/1000000,bank);
        if(target.exists()||!part.renameTo(target))throw new IOException("无法完成帧文件");
        long bytes=CinemaDng.HEADER+bank.payload;
        long elapsed=System.nanoTime()-start;
        if(bench)drain.execute(()->forceAndRemove(target,bytes));
        if(bank.actual!=codec.requested)fallbacks++;
        if(bank.checked)compared++;
        bytesTotal+=bytes;
        sumEncodeNs+=bank.encodeNs;sumWriteNs+=elapsed;maxWriteNs=Math.max(maxWriteNs,elapsed);
        peak=Math.max(peak,depth);
        long dt=last==0?0:ts-last;
        String data=saved+","+name+","+ts+","+(ts-first)+","+dt+","+
            r.get(CaptureResult.SENSOR_EXPOSURE_TIME)+","+r.get(CaptureResult.SENSOR_SENSITIVITY)+","+
            r.get(CaptureResult.LENS_FOCAL_LENGTH)+","+r.get(CaptureResult.LENS_FOCUS_DISTANCE)+","+
            ("3".equals(lensId)?lensId:r.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID))+","+r.getFrameNumber()+","+fps+","+bytes+","+bank.actual+","+bank.encodeNs+","+elapsed+","+
            (bank.checked?1:0)+","+depth+","+(SystemClock.elapsedRealtime()-startTime)+"\n";
        if(dt>1500000000L/fps)gaps++;
        largest=Math.max(dt,largest);
        last=ts; saved++;
        if(saved>1)rate=(saved-1)*1e9/(last-first);
        csv.write(data.getBytes(StandardCharsets.UTF_8));
    }
    String finish(String cause,int skipped){
        drain.shutdown();
        try{if(!drain.awaitTermination(30,TimeUnit.SECONDS))problem="写盘超时";}
        catch(InterruptedException e){problem="中断等待";}
        if(bench){
            File part=new File(dir,".frame.part");
            if(part.exists()&&!part.delete())problem="临时帧清理失败";
            if(!dir.delete())problem="临时文件夹清理未完成";
        }
        final long elapsedMs=SystemClock.elapsedRealtime()-startTime;
        if(problem.isEmpty())problem=cause;
        try{try{csv.getFD().sync();}finally{csv.close();}}catch(Exception e){problem="时间戳表未正常关闭";}
        if(saved==0&&problem.isEmpty())problem="未收到完整 RAW 帧";
        try{
            JSONObject obj=new JSONObject().put("reel",id).put("physicalId",lensId).put("width",CinemaDng.W).put("height",CinemaDng.H)
                .put("frames",saved).put("nominalFps",fps).put("sensorFps",rate).put("firstNs",first).put("lastNs",last)
                .put("maxIntervalNs",largest).put("longIntervals",gaps).put("skipped",skipped)
                .put("orientation",orientation).put("bytesTotal",bytesTotal).put("codec",codec.requested)
                .put("bench",bench).put("comparedFrames",compared).put("fallbacks",fallbacks)
                .put("encodeNsTotal",sumEncodeNs).put("writeNsTotal",sumWriteNs).put("maxWriteNs",maxWriteNs)
                .put("peakBacklog",peak).put("synced",synced).put("elapsedMs",elapsedMs)
                .put("thermalStart",thermalStart).put("thermalEnd",power.getCurrentThermalStatus()).put("note",problem);
            try(FileOutputStream file=new FileOutputStream(new File(report,"take.json"))){
                file.write(obj.toString(2).getBytes(StandardCharsets.UTF_8));
            }
        }catch(Exception e){if(problem.isEmpty())problem="素材摘要写入失败";}
        if(!problem.isEmpty())return problem+(bench?" · 测试 ":" · 已保存 ")+saved+" 帧";
        return String.format(Locale.CHINA,bench?"测速完成 %d 帧 · %.1f fps":"已保存 %d 帧 · %.1f fps",saved,rate)+
            ((gaps+skipped)>0?" · 有间断":fallbacks>0?" · 部分原始位深":"");
    }
}
