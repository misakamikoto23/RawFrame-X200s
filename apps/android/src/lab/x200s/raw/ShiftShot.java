package lab.x200s.raw;

import android.content.*;
import android.hardware.camera2.*;
import android.hardware.camera2.params.*;
import android.media.Image;
import android.os.*;
import android.util.Rational;
import java.io.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.*;
import static android.hardware.camera2.CaptureResult.*;

/** One shutter press. The camera looper owns capture, the disk executor commits source DNGs before queueing fusion. */
final class ShiftShot {
    static long space(int n){return n*CinemaDng.BYTES+4096+(288L+96)*1024*1024;}
    static String minimum(int n){
        return String.format(Locale.US,"%.1f GiB",Math.ceil((Take.RESERVE+space(n))*10./1073741824)/10.);
    }
    static final AtomicBoolean running=new AtomicBoolean();
    final Context ctx;
    final File dir;
    final String lens;
    final CameraCharacteristics info;
    final ShiftMotion motion;
    final int orientation,cfa,target;
    final ShiftTiming timing;
    final ShiftBracket hdr;
    final Object[] tokens;
    final int[] byExposure=new int[3];
    final long wall=System.currentTimeMillis();
    final File[] files;
    final JSONObject report=new JSONObject();
    final JSONArray frames=new JSONArray();
    final PixelCodec.Bank plain=new PixelCodec.Bank(0);
    long lastStamp,firstStamp,previous,previousDuration,baseTotal;
    boolean retry;
    volatile boolean capturing=true;
    volatile int count,saved;
    volatile long confirmedTime;
    volatile int confirmedIso;
    volatile String status="等待 RAW",problem="";
    private int gaps;
    private JSONObject sensors;
    final StringBuilder csv=new StringBuilder("index,file,frame_number,sensor_ns,delta_ns,iso,exposure_ns,focal_mm,ae_lock,awb_lock,focus_diopters,target_ev,actual_ev,requested_ns,requested_iso,requested_period_ns,actual_period_ns\n");

    ShiftShot(Context ctx,File root,CameraCharacteristics logical,CameraCharacteristics info,CameraCharacteristics physical,
              String lens,Handler cam,
              int orientation,ShiftTiming timing)throws Exception{
        this.ctx=ctx;this.info=info;this.lens=lens;this.orientation=orientation;
        this.timing=timing;hdr=timing.hdr;target=timing.target;
        files=new File[target];
        tokens=new Object[hdr==null?1:3];
        if(root.getUsableSpace()<Take.RESERVE+space(target))throw new IOException("至少留出 "+minimum(target)+" 可用空间");
        cfa=info.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT);
        if(cfa<0||cfa>3)throw new IOException("无法识别 Bayer 排列");
        String stamp=new SimpleDateFormat("yyyyMMdd_HHmmss_SSS",Locale.US).format(new Date(wall));
        dir=new File(root,"SHIFT_"+stamp+(lens.equals("3")?"_3x":"_1x")+(hdr==null?"_":"_HDR")+target);
        if(!dir.mkdir())throw new IOException("无法创建连拍目录");
        for(int i=0;i<target;i++)files[i]=new File(dir,String.format(Locale.US,"RAW_%02d.dng",i));
        plain.actual=0;plain.payload=CinemaDng.PIXELS;
        motion=new ShiftMotion(ctx,dir,logical,physical,lens,cam);
        report.put("version","1.18.0").put("createdAtMs",wall).put("id",dir.getName()).put("lensId",lens).put("camera",Build.MODEL)
            .put("target",target).put("targetFps",1e9*target/timing.expectedNs).put("orientationExif",orientation).put("cfa",cfa)
            .put("plannedNs",timing.expectedNs).put("timeoutMs",timing.timeoutMs)
            .put("hdrRequested",hdr!=null).put("bracketStops",hdr==null?0:hdr.stops)
            .put("exposureOrderEV",new JSONArray(hdr==null?new int[]{0}:hdr.ev))
            .put("highlightPolicy","sensor clipping, prefer shorter exposure before CCM, v1")
            .put("rawWidth",CinemaDng.W).put("rawHeight",CinemaDng.H).put("frames",frames)
            .put("levelOrder","black[4],white,gains[4],ccm[9] row-major,relative exposure")
            .put("alignment","RAW pixels, source(x+dx,y+dy) matches reference(x,y). Motion sensors logged separately.");
        if(timing.iso>0)report.put("requestedIso",timing.iso).put("requestedTimesNs",new JSONArray(timing.exposures))
            .put("requestedPeriodsNs",new JSONArray(timing.periods));
    }
    boolean accept(Object tag,TotalCaptureResult r){
        if(tag==null)return false;
        int lane=0;while(lane<tokens.length&&tokens[lane]!=tag)lane++;
        if(lane==tokens.length)return false;
        Long t=r.get(SENSOR_EXPOSURE_TIME);
        Integer gain=r.get(SENSOR_SENSITIVITY);
        boolean ok=hdr==null?timing.verified(t==null?0:t,gain==null?0:gain):
            hdr.accept(count,lane,t==null?0:t,gain==null?0:gain);
        if(ok&&t!=null&&gain!=null){confirmedIso=gain;confirmedTime=t;}
        return ok;
    }
    void stopMotion(){
        status="保存原片";
        motion.stop();
    }
    private boolean matrix(TotalCaptureResult r,float[] m){
        ColorSpaceTransform a=r.get(COLOR_CORRECTION_TRANSFORM);
        if(a==null)return false;
        for(int i=0;i<9;i++)m[i]=a.getElement(i/3,i%3).floatValue();
        return RawColor.normalize(m);
    }
    private boolean gains(TotalCaptureResult r,float[] d){
        RggbChannelVector g=r.get(COLOR_CORRECTION_GAINS);
        if(g==null)return false;
        for(int j=0;j<4;j++){
            float v=j==cfa?g.getRed():j==3-cfa?g.getBlue():j<2?g.getGreenEven():g.getGreenOdd();
            if(!(v>0&&v<=64))return false;
            d[5+j]=v;
        }
        return true;
    }
    private void color(float[] d,TotalCaptureResult r,TotalCaptureResult total,JSONObject row)throws Exception{
        int[] fixed=new int[4];
        info.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN).copyTo(fixed,0);
        float[] black=r.get(SENSOR_DYNAMIC_BLACK_LEVEL);
        Integer white=r.get(SENSOR_DYNAMIC_WHITE_LEVEL);
        d[4]=white!=null&&white>0?white:info.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL);
        for(int j=0;j<4;j++)d[j]=black!=null&&black.length==4&&black[j]>=0&&black[j]<d[4]?black[j]:fixed[j];
        String wb=gains(r,d)?"raw":r!=total&&gains(total,d)?"parent":"neutral";
        if(wb.equals("neutral")){
            Rational[] n=r.get(SENSOR_NEUTRAL_COLOR_POINT);
            if(n==null)n=total.get(SENSOR_NEUTRAL_COLOR_POINT);
            int[] sites=CinemaDng.BAYER[cfa];
            if(n!=null&&n.length==3&&n[0].floatValue()>0&&n[1].floatValue()>0&&n[2].floatValue()>0){
                for(int j=0;j<4;j++){
                    float v=n[1].floatValue()/n[sites[j]].floatValue();
                    if(!(v>0&&v<=64)){wb="identity";break;}
                    d[5+j]=v;
                }
            }else wb="identity";
            if(wb.equals("identity"))Arrays.fill(d,5,9,1f);
        }
        float[] m=new float[9];
        String source=matrix(r,m)?"raw":r!=total&&matrix(total,m)?"parent":"identity";
        if(source.equals("identity")){Arrays.fill(m,0);m[0]=m[4]=m[8]=1;}
        for(int j=0;j<9;j++)d[9+j]=m[(j%3)*3+j/3];
        d[18]=1;
        row.put("gainsSource",wb).put("matrixSource",source);
    }
    void save(int i,Image image,TotalCaptureResult r,TotalCaptureResult total)throws Exception{
        if(!problem.isEmpty())return;
        long ns=image.getTimestamp();
        if(i==0)firstStamp=ns;
        long delta=i==0?0:ns-previous;
        if(i>0&&timing.gap(i-1,delta,previousDuration))gaps++;
        Long actualDuration=r.get(SENSOR_FRAME_DURATION);
        previousDuration=actualDuration!=null?actualDuration:0L;
        previous=ns;
        File temp=new File(dir,files[i].getName()+".partial");
        CinemaDng.write(temp,image,info,r,total,lens,dir.getName(),i,0,orientation,
                wall+(ns-firstStamp)/1000000L,plain);
        if(!temp.renameTo(files[i]))throw new IOException("无法保存第 "+(i+1)+" 张 DNG");
        saved=i+1;
        long time=r.get(SENSOR_EXPOSURE_TIME);
        int iso=r.get(SENSOR_SENSITIVITY);
        csv.append(i).append(',').append(files[i].getName()).append(',').append(total.getFrameNumber())
           .append(',').append(ns).append(',').append(delta).append(',').append(iso).append(',').append(time)
           .append(',').append(r.get(LENS_FOCAL_LENGTH)).append(',').append(total.get(CONTROL_AE_LOCK))
           .append(',').append(total.get(CONTROL_AWB_LOCK)).append(',').append(r.get(LENS_FOCUS_DISTANCE));
        JSONObject row=new JSONObject().put("index",i).put("name",files[i].getName()).put("sensorNs",ns)
            .put("iso",iso).put("exposureNs",time).put("frameNumber",total.getFrameNumber());
        int lane=hdr!=null?i%3:0;
        byExposure[lane]++;
        if(lane==0)baseTotal+=time;
        row.put("frameDurationNs",actualDuration);
        if(timing.iso>0)row.put("requestedPeriodNs",timing.periods[lane]);
        if(hdr!=null){
            double measured=hdr.measured(time,iso);
            row.put("targetEv",hdr.ev[lane]).put("actualEv",measured)
               .put("requestedNs",hdr.shutter[lane]).put("requestedIso",hdr.iso);
            csv.append(',').append(hdr.ev[lane]).append(',').append(measured)
               .append(',').append(hdr.shutter[lane]).append(',').append(hdr.iso);
        }else if(timing.iso>0){
            row.put("requestedNs",timing.exposures[0]).put("requestedIso",timing.iso);
            csv.append(",,,").append(timing.exposures[0]).append(',').append(timing.iso);
        }else csv.append(",,,,");
        csv.append(',').append(timing.iso>0?String.valueOf(timing.periods[lane]):"")
           .append(',').append(actualDuration==null?"":actualDuration.toString());
        csv.append('\n');
        float[] levels=new float[19];
        color(levels,r,total,row);
        frames.put(row.put("levels",new JSONArray(levels)));
        if(saved==target){
            report.put("saved",saved).put("fusionState","queued");
            checkpoint("captured");
        }
    }
    void checkpoint(String stage)throws Exception{
        report.put("stage",stage);
        MovieTake.json(dir,"shift.json",report);
    }
    private String sensorSummary(){
        int n=motion.oisSamples();
        String clock=sensors.optInt("gyroComparableFrames")>0?
            "覆盖 "+sensors.optInt("gyroBracketedFrames")+" 张":"未确认同步";
        String ois=n>0?"OIS 位移 "+n+" 点，覆盖 "+motion.oisFrames()+" 张":
            sensors.optInt("oisRowsIncludingSecondary")>0?"OIS 样本无法归属所选镜头":
            !sensors.optBoolean("logicalOisDataSupported")||!sensors.optBoolean("logicalRequestKey")?
            "系统未开放逻辑相机 OIS 统计":"未收到 OIS 位移样本";
        return "陀螺仪 "+motion.gyroSamples()+" 点  ·  "+clock+"\n"+ois;
    }
    String finish(String reason,int dropped)throws Exception{
        long captureEnded=SystemClock.elapsedRealtime();
        sensors=motion.finish();
        if(problem.isEmpty())problem=reason;
        if(saved!=target&&problem.isEmpty())problem="连拍不完整";
        report.put("motion",sensors).put("baseRequestRetry",retry).put("captured",count).put("saved",saved)
            .put("dropped",dropped).put("longIntervals",gaps).put("captureSpanNs",previous-firstStamp);
        report.put("savedByExposure",new JSONArray(byExposure));
        if(hdr!=null)report.put("exposureMismatches",hdr.rejected).put("outOfSequence",hdr.skipped);
        else report.put("exposureMismatches",timing.invalid);
        if(byExposure[0]>0)report.put("measuredBaseMeanNs",baseTotal/byExposure[0]);
        try(Writer f=new OutputStreamWriter(new FileOutputStream(new File(dir,"frames.csv")),"UTF-8")){
            f.write(csv.toString());
        }
        String summary=(lens.equals("3")?"3× 长焦":"1× 主摄")+"  ·  "+saved+" / "+target+" 张原片\n"+sensorSummary()+"\n"+
            (byExposure[0]>0&&timing.slow()?String.format(Locale.CHINA,"实测基准曝光 %.3f 秒\n",baseTotal/1e9/byExposure[0]):"")+
            (hdr==null?"":"实拍 "+hdr.label()+"  ·  "+byExposure[1]+" / "+byExposure[0]+" / "+byExposure[2]+"\n")+
            (gaps>0?"有 "+gaps+" 个较长帧间隔\n":"")+(retry?"已精简可选请求后重试\n":"");
        report.put("captureSummary",summary).put("problem",problem);
        if(problem.isEmpty())report.put("fusionState","queued");
        else report.remove("fusionState");
        checkpoint(problem.isEmpty()?"captured":"incomplete");
        synchronized(ShiftShot.class){
            ctx.getSharedPreferences("raw",Context.MODE_PRIVATE).edit()
                .putString("shiftFolder",dir.getAbsolutePath())
                .putString("shiftSummary",summary+(problem.isEmpty()?"等待后台融合":problem)+"\n"+dir.getAbsolutePath())
                .remove("shiftDng").remove("shiftPhoto").apply();
        }
        if(!problem.isEmpty())return "已存 "+saved+" 张原片 · "+problem;
        return "已存 "+saved+" 张原片 · "+FusionService.submit(ctx,dir.getName(),captureEnded);
    }

    static synchronized void updateSummary(Context context,File dir,JSONObject report){
        SharedPreferences prefs=context.getSharedPreferences("raw",Context.MODE_PRIVATE);
        // Finishing an older job must not overwrite a newer shutter press.
        if(!dir.getAbsolutePath().equals(prefs.getString("shiftFolder","")))return;
        StringBuilder text=new StringBuilder(report.optString("captureSummary",""));
        int valid=report.optInt("registeredIncludingRef");
        if(valid>0)text.append(valid>1?"通过配准 "+valid+" / "+report.optInt("target"):"仅参考帧，未获得多帧细节").append('\n');
        JSONArray lanes=report.optJSONArray("registeredByExposure");
        if(lanes!=null&&report.optBoolean("hdrRequested")){
            text.append("三档配准 ").append(lanes.optInt(1)).append(" / ").append(lanes.optInt(0))
                .append(" / ").append(lanes.optInt(2)).append('\n');
            if(lanes.optInt(1)==0||lanes.optInt(2)==0)text.append("三档配准不全，HDR 效果受限\n");
        }
        if(report.has("supportPercent"))text.append(String.format(Locale.CHINA,"多帧覆盖约 %.1f%% 的画面\n",report.optDouble("supportPercent")));
        File dng=new File(dir,dir.getName()+"_Linear.dng");
        if(report.has("linearDng"))text.append("已保存合成 Linear DNG\n");
        text.append(report.has("galleryUri")?"8192 × 6144 JPEG · 相册 / RawFrame":
            "未生成相册 JPEG · "+report.optString("fusionIssue")).append("\n\n").append(dir.getAbsolutePath());
        prefs.edit().putString("shiftSummary",text.toString())
                .putString("shiftDng",report.has("linearDng")?dng.getAbsolutePath():"")
                .putString("shiftPhoto",report.optString("galleryUri")).apply();
    }
}
