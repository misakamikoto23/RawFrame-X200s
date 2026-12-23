package lab.x200s.duet;

import android.content.Context;
import android.media.MediaScannerConnection;
import android.os.*;
import android.util.AtomicFile;
import android.view.Surface;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;
import org.json.*;

/** Runs on a single worker. Only an explicit tap may supply a non-null destination. */
final class Recorder {
    interface Monitor {
        boolean active();
        void show(String state,String detail,String numbers,long elapsed);
    }
    private final Context context;
    private final Handler events;
    private final Monitor monitor;
    boolean withView=true, sensorTime=true;
    private static final long RESERVE=320L*1024*1024;
    static final int SHORT_ISO=72;
    static final int ONE_MS=-5,QUARTER_MS=-6; // UI indices only. Never sent as EV.
    final int steps,rate;
    final long manualNs;
    Recorder(Context c,Handler h,Monitor m,int mode){
        context=c;events=h;monitor=m;
        manualNs=mode==ONE_MS?1000000L:mode==QUARTER_MS?250000L:0L;
        steps=manualNs==0?mode*10:0;
        rate=mode==0?30:15;
    }
    static String error(Throwable t){
        if(t.getCause()!=null)t=t.getCause();
        String s=t.getMessage();
        return s==null?t.getClass().getSimpleName():s;
    }
    static void write(File path, JSONObject value)throws Exception{
        AtomicFile file=new AtomicFile(path);
        FileOutputStream out=file.startWrite();
        try{out.write(value.toString(2).getBytes(StandardCharsets.UTF_8));file.finishWrite(out);}
        catch(Exception e){file.failWrite(out);throw e;}
    }
    static File root(Context c)throws IOException{
        File[] dirs=c.getExternalMediaDirs();
        if(dirs.length<1||dirs[0]==null)throw new IOException("无法访问内部存储");
        File root=dirs[0];
        if(!root.isDirectory()&&!root.mkdirs())throw new IOException("无法创建媒体目录");
        return root;
    }
    static File newTake(Context c)throws IOException{
        File base=root(c);
        if(base.getUsableSpace()<RESERVE+100000000L)throw new IOException("存储空间不足，请至少留出 450 MB");
        String id=new SimpleDateFormat("'Take_'yyyyMMdd_HHmmss_SSS",Locale.US).format(new Date());
        File dest=new File(base,id);
        if(!dest.mkdir())throw new IOException("无法新建本条素材目录");
        return dest;
    }
    void test(Surface surface)throws Exception{
        String reason="双摄不可用";
        for(int attempt=0;attempt<(rate==30?4:2)&&monitor.active();attempt++){
            sensorTime=attempt<2;
            withView=attempt%2==0;
            monitor.show("自检中","检查双路取景与曝光回读","不保存画面",0);
            JSONObject report=run(surface,null,0);
            if(!monitor.active())return;
            write(new File(context.getFilesDir(),"ready.json"),report);
            if(report.optBoolean("usable"))return;
            reason=report.optString("problem",reason);
        }
        if(monitor.active())throw new IOException(reason);
    }
    JSONObject run(Surface surface,File dest,int rotation)throws Exception{
        final boolean check=dest==null;
        final long epoch=System.currentTimeMillis();
        JSONObject result=new JSONObject().put("schema",2).put("version","1.1.2")
            .put("model",Build.MODEL).put("firmware",Build.DISPLAY).put("createdMs",epoch)
            .put("selfCheck",check).put("preview",withView).put("sensorTimestampRequested",sensorTime)
            .put("rotation",rotation).put("mainId","2").put("ultraId","4")
            .put("fpsTarget",rate).put("audio",false).put("ae",manualNs>0?"mainAutoUltraManual":"auto").put("bitratePerTrack",32000000)
            .put("ultraEv",manualNs>0?JSONObject.NULL:steps/10).put("mainEv",0).put("schedule",rate==30?"simultaneous":"alternating");
        if(manualNs>0)result.put("ultraManualNs",manualNs).put("ultraManualIso",SHORT_ISO);
        if(!check){
            result.put("take",dest.getName()).put("state","recording");
            write(new File(dest,"take.json"),result);
        }
        FrameLog log=new FrameLog(steps,manualNs,SHORT_ISO);
        if(check)log.oem=new Oem();
        Track a=null,b=null;
        JSONArray issues=new JSONArray();
        long first=-1,lastUpdate=0;
        try(CameraPipe pipe=new CameraPipe(context,events)){
            a=new Track(check?null:new File(dest,"main.mp4"),rotation,rate,false);
            b=new Track(check?null:new File(dest,"ultra.mp4"),rotation,rate,false);
            if(!monitor.active())throw new IOException("录制已取消");
            pipe.start(withView?surface:null,a,b,log,sensorTime,steps,manualNs);
            long started=SystemClock.elapsedRealtime(),lastA=started,lastB=started;
            while(monitor.active()){
                pipe.health();
                long now=SystemClock.elapsedRealtime();
                int da=a.drain(),db=b.drain();
                if(da>0)lastA=now;
                if(db>0)lastB=now;
                if(a.eos()||b.eos())throw new IOException("编码器提前结束");
                if(now-Math.min(lastA,lastB)>3500)throw new IOException("至少一路超过 3.5 秒没有输出");
                if(first<0&&a.count()>0&&b.count()>0)first=now;
                if(first>=0){
                    long elapsed=now-first;
                    if(check&&elapsed>=(rate==30?1450:1850))break;
                    if(!check&&now-lastUpdate>=235){
                        monitor.show(withView?"录制中":"双录中",log.live(),String.format(Locale.US,
                          "%.1f / %.1f fps   ·   %.1f MB",a.fps(),b.fps(),(a.bytes()+b.bytes())/1e6),elapsed);
                        lastUpdate=now;
                        if(dest.getUsableSpace()<RESERVE){issues.put("剩余空间不足，已自动停止");break;}
                    }
                }
                if(da+db==0)Thread.sleep(3);
            }
            pipe.finishSequence(log,a,b);
            result.put("sequenceComplete",log.sequenceComplete);
        }catch(Exception e){issues.put(error(e));}
        finally{
            if(!check)monitor.show("保存中","正在写入视频与逐帧数据","请勿退出应用",Math.max(0,first<0?0:SystemClock.elapsedRealtime()-first));
            Track[] tracks={a,b};
            for(Track t:tracks)if(t!=null)try{t.signalEnd();}catch(Exception e){issues.put(error(e));}
            long end=SystemClock.elapsedRealtime()+3200;
            boolean[] bad=new boolean[2];
            while(SystemClock.elapsedRealtime()<end){
                boolean pending=false;
                for(int i=0;i<2;i++){
                    Track t=tracks[i];
                    if(t!=null&&!bad[i]&&!t.eos()){
                        try{t.drain();pending=true;}catch(Exception e){bad[i]=true;issues.put(error(e));}
                    }
                }
                if(!pending)break;
                SystemClock.sleep(3);
            }
            for(Track t:tracks)if(t!=null)try{t.finish();}catch(Exception e){issues.put(error(e));}
        }
        List<Long> empty=Collections.emptyList();
        JSONObject meta=new JSONObject();
        try{
            meta=log.save(dest,a==null?empty:a.pts,b==null?empty:b.pts);
            result.put("metadata",meta);
        }catch(Exception e){issues.put("逐帧数据写入失败 "+error(e));}
        boolean good=a!=null&&b!=null;
        for(int i=0;i<2;i++){
            Track t=i==0?a:b;
            if(t==null)continue;
            String label=i==0?"main":"ultra";
            File file=check?null:new File(dest,label+".mp4");
            JSONObject video=check?new JSONObject():TakeCheck.inspect(file);
            if(!check){
                boolean valid=video.optBoolean("valid")&&video.optInt("frames")==t.count();
                if(!valid)issues.put((i==0?"主摄":"超广角")+"视频校验未通过");
                if(valid)try{MediaScannerConnection.scanFile(context,new String[]{file.getAbsolutePath()},new String[]{"video/mp4"},null);}catch(Exception ignored){}
            }
            video.put("encoder",t.encoder()).put("written",t.count()).put("fps",t.fps()).put("encodedBytes",t.bytes());
            result.put(label,video);
            if(t.count()<(check?rate-3:1)||meta.optInt(label+"Exposures")<t.count()*.95)good=false;
            if(check&&t.fps()<rate*.86)good=false;
            if(manualNs>0&&t.count()>0&&meta.optInt(i==0?"mainAeAuto":"ultraManualMatches")<t.count()*.93){
                issues.put(i==0?"主摄自动曝光回读异常":"超广角短曝光未生效，请切换曝光模式");good=false;
            }else if(steps!=0&&t.count()>0&&meta.optInt(label+"EvMatches")<t.count()*.93){
                issues.put((i==0?"主摄":"超广角")+"曝光补偿回读未达预期");good=false;
            }
        }
        if(!good&&issues.length()==0)issues.put(check?"双摄帧率偏低或曝光回读不完整":"本条部分帧缺少曝光数据");
        boolean ok=good&&issues.length()==0;
        result.put("elapsedMs",System.currentTimeMillis()-epoch).put("issues",issues).put("usable",ok)
            .put("state",ok?"complete":"check");
        if(issues.length()>0)result.put("problem",issues.optString(0));
        if(check)try{log.oem.save(context);}catch(Exception e){result.put("oemError",e.toString());}
        if(!check)write(new File(dest,"take.json"),result);
        return result;
    }
}
