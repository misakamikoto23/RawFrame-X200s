package lab.x200s.raw;

import android.content.*;
import android.hardware.camera2.*;
import android.media.Image;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.util.AtomicFile;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;
import org.json.*;

/** File ownership and ordered encoding on the same worker that owns the EGL context. */
final class MovieTake {
    static final int WIDTH=3840,HEIGHT=2160;
    static final String MOVIES="Movies/RawFrame/";
    static final String BENCH_KEY="temporaryMovieUri";
    final Context app;
    final int fps,angle;
    final RetroClock retro;
    final boolean test;
    final String id;
    final File report;
    final PowerManager power;
    final LogMonitor monitor;
    private ParcelFileDescriptor fd;
    private Uri path;
    private LogEncoder enc;
    private LogGpu gpu;
    private BufferedWriter timeline;
    private final JSONObject diag=new JSONObject();
    private final JSONArray history=new JSONArray();
    private int monitorBase;
    volatile int count,gaps,frameJumps,overBudget;
    volatile long bytes;
    volatile double rate;
    volatile String problem="";
    long first,last,lastFrame,beginMs,peakNs,processNs,lastPulse;
    int peakBacklog,thermalMax;
    private boolean submitted,closed;

    static File reports(Context context)throws IOException{
        File dir=new File(Take.root(context).getParentFile(),"MovieReports");
        if(!dir.isDirectory()&&!dir.mkdirs())throw new IOException("无法创建录像记录目录");
        return dir;
    }
    static void json(File dir,String name,JSONObject o)throws Exception{
        AtomicFile f=new AtomicFile(new File(dir,name));
        FileOutputStream out=f.startWrite();
        try{out.write(o.toString().getBytes(StandardCharsets.UTF_8));f.finishWrite(out);}
        catch(Exception e){f.failWrite(out);throw e;}
    }
    static SharedPreferences prefs(Context c){return c.getSharedPreferences("pendingMovie",Context.MODE_PRIVATE);}
    static void recoverTest(Context ctx){
        String tmp=prefs(ctx).getString(BENCH_KEY,null);
        if(tmp==null)return;
        Uri target=Uri.parse(tmp);
        String prefix=MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY).toString()+"/";
        if(!tmp.startsWith(prefix))return;
        try{
            // Confirm ownership, expected test prefix and non-publication even after a crash.
            try(android.database.Cursor c=ctx.getContentResolver().query(target,
                new String[]{"_display_name","is_pending","owner_package_name"},null,null,null)){
                if(c!=null&&c.moveToFirst()&&c.getInt(1)==1&&ctx.getPackageName().equals(c.getString(2))
                    &&c.getString(0).contains("RFTEST_")){
                    ctx.getContentResolver().delete(target,null,null);
                }
            }
            prefs(ctx).edit().remove(BENCH_KEY).commit();
        }catch(Exception ignored){}
    }
    final String lensId;
    final LogProfile profile;
    MovieTake(Context ctx,int fps,int angle,boolean test,LogMonitor monitor,String lensId,LogProfile profile)throws IOException{
        this.lensId=lensId;this.profile=profile;
        app=ctx.getApplicationContext();this.fps=fps;this.retro=fps==18?new RetroClock():null;this.angle=angle;this.test=test;this.monitor=monitor;
        power=app.getSystemService(PowerManager.class);
        id=(test?"RFTEST_":"RFLOG_")+new SimpleDateFormat("yyyyMMdd_HHmmss_SSS",Locale.US).format(new Date())+"_"+profile.name()+("3".equals(lensId)?"_3x":"_1x")+(fps==18?"_18p":"");
        report=new File(reports(ctx),id);
        if(!report.mkdir())throw new IOException("无法创建录像日志");
    }
    void start(CameraCharacteristics info)throws Exception{
        if(report.getUsableSpace()<Take.RESERVE+(test?6200000000L:256000000L))throw new IOException("预留存储空间不足");
        ContentValues v=new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME,id+".mp4");
        v.put(MediaStore.MediaColumns.RELATIVE_PATH,MOVIES);
        v.put(MediaStore.MediaColumns.MIME_TYPE,"video/mp4");
        v.put(MediaStore.MediaColumns.IS_PENDING,1);
        path=app.getContentResolver().insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),v);
        if(path==null)throw new IOException("媒体库未创建 MP4");
        if(test&&!prefs(app).edit().putString(BENCH_KEY,path.toString()).commit())throw new IOException("无法登记临时文件");
        fd=app.getContentResolver().openFileDescriptor(path,"rw");
        if(fd==null)throw new IOException("无法打开录像文件");
        timeline=new BufferedWriter(new OutputStreamWriter(new FileOutputStream(new File(report,"frames.csv")),StandardCharsets.UTF_8),65536);
        timeline.write("index,timestamp_ns,delta_ns,frame_number,exposure_ns,iso,focus_diopters,physical_id,process_ns,depth,wall_ms,thermal,monitor_frames,view_mode,wave,zebra,playback_us,planned_skips\n");
        enc=new LogEncoder(WIDTH,HEIGHT,fps,false,true,true);
        enc.startFile(fd.getFileDescriptor(),angle);
        gpu=new LogGpu(info,true,profile);gpu.setMonitor(monitor);gpu.openP010(enc,true);
        monitorBase=monitor.renderedFrames();
        beginMs=SystemClock.elapsedRealtime();lastPulse=-2000;
        thermalMax=thermal=power.getCurrentThermalStatus();
        diag.put("version","1.5.1").put("physicalId",lensId).put("profile",profile.name()).put("id",id).put("benchmark",test).put("model",Build.MODEL).put("initialLook",look).put("timing",retro!=null?"18p-sensor-slots":"native")
            .put("build",Build.DISPLAY).put("targetFps",fps).put("angle",angle).put("audio",false)
            .put("input","Camera2 RAW_SENSOR 4096x3072").put("curve",profile.label).put("gamut",profile.gamut).put("lookNames",LookCatalog.legend())
            .put("fullRange",true).put("monitorOnlyLUT",true).put("thermalStart",thermal).put("targetMs",test?600000:0);
        pulse();
    }
    volatile boolean wave;volatile int look;
    volatile int zebra;
    int thermal;
    int monitorFrames(){return Math.max(0,monitor.renderedFrames()-monitorBase);}
    int battery(){
        Intent i=app.registerReceiver(null,new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        return i==null?-1:i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE,-1);
    }
    private void pulse()throws Exception{
        thermal=power.getCurrentThermalStatus();thermalMax=Math.max(thermalMax,thermal);
        long ms=SystemClock.elapsedRealtime()-beginMs;
        JSONObject p=new JSONObject().put("id",id).put("wallMs",ms).put("encodedInput",count)
            .put("encodedBytes",bytes).put("thermal",thermal).put("tempTenths",battery()).put("maxDepth",peakBacklog)
            .put("gaps",gaps).put("frameJumps",frameJumps).put("fps",rate).put("preview",monitorFrames())
            .put("lut",look!=0).put("look",look).put("wave",wave).put("zebra",zebra);
        history.put(p);lastPulse=ms;
        if(test){json(report,"progress.json",p);timeline.flush();}
    }
    void push(Image image,TotalCaptureResult meta,TotalCaptureResult total,int depth)throws Exception{
        long stamp=image.getTimestamp(),delta=count==0?0:stamp-last;
        if(count>0&&delta<=0)throw new IOException("传感器时间戳未递增");
        if(retro!=null&&!retro.accept(stamp))return;
        int skips=retro!=null?retro.lastSkips:0;
        long playbackUs=retro!=null?retro.presentationUs:count==0?0:(stamp-first)/1000L;
        long t=SystemClock.elapsedRealtimeNanos();
        enc.drain();gpu.sensor(image,meta,total,retro==null?-1:playbackUs);enc.drain();
        submitted=true;
        long elapsed=SystemClock.elapsedRealtimeNanos()-t;
        processNs+=elapsed;
        if(elapsed>1000000000L/fps)overBudget++;
        peakNs=Math.max(peakNs,elapsed);peakBacklog=Math.max(peakBacklog,depth);
        bytes=enc.bytesWritten();
        if(count==0){first=stamp;diag.put("focalLengthMm",meta.get(CaptureResult.LENS_FOCAL_LENGTH));}
        else if(meta.getFrameNumber()!=lastFrame+1+skips)frameJumps++;
        if(retro!=null?retro.gap:delta>1500000000L/fps)gaps++;
        last=stamp;lastFrame=meta.getFrameNumber();
        long ms=SystemClock.elapsedRealtime()-beginMs;
        timeline.write(count+","+stamp+","+delta+","+lastFrame+","+meta.get(CaptureResult.SENSOR_EXPOSURE_TIME)+","+
            meta.get(CaptureResult.SENSOR_SENSITIVITY)+","+meta.get(CaptureResult.LENS_FOCUS_DISTANCE)+","+
            ("3".equals(lensId)?lensId:meta.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID))+","+elapsed+","+depth+","+ms+","+thermal+","+
            monitorFrames()+","+look+","+(wave?1:0)+","+zebra+","+playbackUs+","+skips+"\n");
        count++;
        if(count>=2)rate=retro==null?(count-1)*1e9/(last-first):(count-1)*1e6/playbackUs;
        if(ms-lastPulse>=5000)pulse();
    }
    void markError(Throwable ex){
        if(problem.isEmpty())problem=ex.getClass().getSimpleName()+" · "+String.valueOf(ex.getMessage());
    }
    void mark(String why){if(problem.isEmpty()&&!why.isEmpty())problem=why;}
    private void releasePipeline(){
        if(gpu!=null){try{gpu.close();}catch(Throwable ex){markError(ex);}gpu=null;}
        if(enc!=null){try{enc.close();}catch(Throwable ex){markError(ex);}enc=null;}
        if(fd!=null){try{fd.close();}catch(Throwable ex){markError(ex);}fd=null;}
        if(timeline!=null){try{timeline.close();}catch(Throwable ex){markError(ex);}timeline=null;}
    }
    String finish(String reason,int skips){
        if(closed)return problem;
        closed=true;mark(reason);
        thermalMax=Math.max(thermalMax,power.getCurrentThermalStatus());
        long stopMs=SystemClock.elapsedRealtime();
        boolean finalized=false,published=false,removed=false;
        try{
            if(enc!=null&&submitted){
                JSONObject coded=enc.finish();
                finalized=true;
                gpu.report();
                diag.put("encoder",coded).put("gpu",gpu.stats);
                if(!coded.optBoolean("valid")||coded.optBoolean("hdrTagged"))mark("编码校验异常");
            }else mark("未收到完整视频帧");
        }catch(Throwable e){markError(e);}
        finally{releasePipeline();}
        if(path!=null){
            try{
                if(finalized){
                    try(ParcelFileDescriptor read=app.getContentResolver().openFileDescriptor(path,"r")){
                        if(read==null)throw new IOException("媒体库未返回文件");
                        bytes=read.getStatSize();
                        if(test){
                            JSONObject check=MovieCheck.verify(read.getFileDescriptor(),WIDTH,HEIGHT);
                            diag.put("file",check);
                            if(!check.optBoolean("valid")||check.optInt("frames")!=count)mark("MP4 回读校验异常");
                        }
                    }
                }
            }catch(Throwable e){markError(e);}
            try{
                if(!test&&finalized&&count>0){
                    ContentValues v=new ContentValues();v.put(MediaStore.MediaColumns.IS_PENDING,0);
                    published=app.getContentResolver().update(path,v,null,null)>0;
                    if(published)diag.put("uri",path.toString()).put("relativePath",MOVIES);
                    else mark("相册发布失败");
                }else{
                    removed=app.getContentResolver().delete(path,null,null)>0;
                    if(test&&removed)prefs(app).edit().remove(BENCH_KEY).commit();
                    if(!removed)mark("临时 MP4 清理失败");
                }
            }catch(Throwable e){markError(e);}
        }
        try{
            int endThermal=power.getCurrentThermalStatus();
            if(retro!=null)diag.put("sourceFps",retro.sourceFps()).put("sourceFrames",retro.sourceCount)
                    .put("plannedSkips",retro.planned).put("trailingSkips",retro.pending);
            if(!test&&published)app.getSharedPreferences("movieLooks",Context.MODE_PRIVATE)
                    .edit().putInt(id+".mp4",look).apply();
            diag.put("count",count).put("fps",rate).put("missed",skips).put("frameJumps",frameJumps)
                .put("gaps",gaps).put("firstNs",first).put("lastNs",last).put("bytes",bytes)
                .put("overBudget",overBudget).put("peakProcessNs",peakNs).put("peakDepth",peakBacklog)
                .put("elapsedMs",beginMs>0?stopMs-beginMs:0).put("previewFrames",monitorFrames())
                .put("meanProcessMs",count==0?0:processNs*1e-6/count)
                .put("thermalPeak",Math.max(thermalMax,endThermal)).put("thermalEnd",endThermal)
                .put("endTempTenths",battery()).put("pulses",history)
                .put("finalized",finalized).put("published",published).put("removed",removed).put("note",problem);
            json(report,"movie.json",diag);
        }catch(Exception e){markError(e);}
        if(!problem.isEmpty())return (published?"已保存 · ":"")+problem;
        return String.format(Locale.CHINA,(test?"测试完成，已清理 · ":"已存相册 · ")+"%.2f fps",rate)+
            ((gaps+frameJumps+skips)>0?" · 有间断":"");
    }
}
