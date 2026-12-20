package lab.x200s.duet;

import android.os.SystemClock;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.CancellationException;
import org.json.*;

/** Foreground, file-to-file render. CSV raw timestamps restore the inter-camera offset lost in MP4. */
final class Fusion {
    interface Progress {
        boolean active();
        void update(int done,int total);
    }
    static final class Times {
        final long[] source;
        final long[] relative;
        final long[] center;
        long maxMuxDiff;
        Times(File src,String name,JSONObject root)throws Exception{
            int n=root.getJSONObject(name).getInt("frames");
            if(n<1||n>2000000)throw new IOException("帧数异常");
            source=new long[n];relative=new long[n];center=new long[n];
            JSONObject meta=root.getJSONObject("metadata");
            long shift=Math.round(meta.optLong(name+"OffsetNs",0)/1000.);
            try(BufferedReader file=new BufferedReader(new InputStreamReader(
                    new FileInputStream(new File(src,name+".csv")),StandardCharsets.UTF_8))){
                String head=file.readLine();
                if(head==null||!head.startsWith("frame_index,mp4_pts_us,source_pts_us"))throw new IOException("时间表不兼容");
                for(int i=0;i<n;i++){
                    String line=file.readLine();
                    if(line==null)throw new IOException("逐帧时间表短于视频");
                    String[] r=line.split(",",11);
                    relative[i]=Long.parseLong(r[1]);
                    source[i]=Long.parseLong(r[2])+shift;
                    center[i]=source[i];
                    if(r.length>=10&&!r[6].isEmpty()){
                        long exposure=Long.parseLong(r[6]);
                        long skew=r[9].isEmpty()?0:Long.parseLong(r[9]);
                        center[i]+=(exposure+skew)/2000;
                    }
                    if(Integer.parseInt(r[0])!=i||relative[i]!=source[i]-source[0]||(i>0&&source[i]<=source[i-1]))
                        throw new IOException("时间表不连续");
                }
            }
        }
        void verify(int i,long pts)throws IOException{
            if(i>=source.length)throw new IOException("解码帧数超过 CSV");
            // Android MP4 writers can round to 90 kHz and coalesce almost-equal durations.
            // Always match by index, with a strict sub-frame guard, then use sensor time for pairing.
            long tolerance=2000;
            if(i>0)tolerance=Math.min(tolerance,(relative[i]-relative[i-1])/8);
            if(i+1<source.length)tolerance=Math.min(tolerance,(relative[i+1]-relative[i])/8);
            long diff=Math.abs(pts-relative[i]);
            if(diff>tolerance)throw new IOException("解码时间与 CSV 不符 "+i+" ("+diff+" µs)");
            maxMuxDiff=Math.max(maxMuxDiff,diff);
        }
    }
    static JSONObject render(File src,File folder,Progress p)throws Exception{
        long start=SystemClock.elapsedRealtime();
        JSONObject root=new JSONObject(new String(Files.readAllBytes(new File(src,"take.json").toPath()),StandardCharsets.UTF_8));
        boolean alt=root.optInt("fpsTarget")==15||root.optInt("ultraEv")<0;
        int fps=alt?15:30;
        Times main=new Times(src,"main",root),wide=new Times(src,"ultra",root);
        int n=main.source.length,k=wide.source.length;
        if(!folder.isDirectory()&&!folder.mkdirs())throw new IOException("无法创建输出目录");
        File tmp=new File(folder,".fusion.partial"),out=new File(folder,"fusion.mp4");
        if(out.exists())throw new IOException("已有融合文件，已保留");
        if(folder.getUsableSpace()<160000000L+new File(src,"main.mp4").length())throw new IOException("机内融合空间不足");
        JSONObject report=new JSONObject().put("algorithm","Duet 1.1.2").put("transfer","BT.709 SDR")
            .put("schedule",alt?"alternating":"simultaneous").put("ultraEv",root.optLong("ultraManualNs")>0?JSONObject.NULL:root.optInt("ultraEv"))
            .put("ultraManualNs",root.opt("ultraManualNs")).put("ultraManualIso",root.opt("ultraManualIso"))
            .put("synthetic",root.optBoolean("synthetic")).put("source",src.getName());
        int paired=0,prior=-1,repeat=0,idx=0,j=0;
        long maxDelta=0,sumDelta=0,lastTick=0;
        FusionGL gl=new FusionGL();
        try{
            int orientation=root.optInt("rotation",0);
            Track video=new Track(tmp,orientation,fps,true);
            try(FusionGL cleanup=gl){
                gl.open(video.surface());
                try(FusionReader a=new FusionReader(new File(src,"main.mp4"),gl.textures[0]);
                    FusionReader b=new FusionReader(new File(src,"ultra.mp4"),gl.textures[1])){
                    if(!b.next())throw new IOException("超广角视频无画面");
                    wide.verify(0,b.ptsUs);
                    while(a.next()){
                        if(!p.active())throw new CancellationException("已取消融合");
                        main.verify(idx,a.ptsUs);
                        long time=main.center[idx];
                        // Nearest available exposure midpoint on the center row, monotone in decoder order.
                        while(j+1<k&&Math.abs(wide.center[j+1]-time)<Math.abs(wide.center[j]-time)){
                            if(!b.next())throw new IOException("超广角视频过早结束");
                            wide.verify(++j,b.ptsUs);
                        }
                        long delta=Math.abs(wide.center[j]-time);
                        boolean pair=delta<=(alt?55000:24000)&&Math.abs(wide.source[j]-main.source[idx])<=(alt?55000:24000);
                        if(pair){
                            maxDelta=Math.max(delta,maxDelta);sumDelta+=delta;paired++;
                            if(j==prior)repeat++;prior=j;
                        }
                        video.drain();gl.draw(a,b,pair,main.relative[idx]+2000000);
                        video.drain();idx++;
                        long now=SystemClock.elapsedRealtime();
                        if(now-lastTick>240||idx==n){lastTick=now;p.update(idx,n);}
                        if(idx%50==0&&folder.getUsableSpace()<100000000L)throw new IOException("剩余空间不足");
                    }
                }
                video.signalEnd();long end=SystemClock.elapsedRealtime()+6000;
                while(!video.eos()){
                    if(SystemClock.elapsedRealtime()>=end)throw new IOException("融合编码超时");
                    if(video.drain()==0)Thread.sleep(2);
                }
            }catch(Exception|Error e){try{video.finish();}catch(Exception ignored){}throw e;}
            video.finish();
            if(!p.active())throw new CancellationException("已取消融合");
            if(video.count()!=n||idx!=n||paired==0)throw new IOException("合成帧或配对不完整");
            long worst=0;
            for(int i=0;i<n;i++)worst=Math.max(worst,Math.abs((video.pts.get(i)-video.pts.get(0))-main.relative[i]));
            JSONObject check=TakeCheck.inspect(tmp);
            if(worst>40||!check.optBoolean("valid")||check.optInt("frames")!=n||check.optInt("rotation")!=orientation)
                throw new IOException("融合文件校验失败 "+check.optJSONArray("errors"));
            report.put("frames",n).put("paired",paired).put("reusedWide",repeat).put("mainOnlyFrames",n-paired)
                .put("meanAbsCenterDiffUs",sumDelta/(double)paired).put("maxAbsCenterDiffUs",maxDelta)
                .put("maxEncodeErrorUs",worst).put("qualityMean",gl.confidenceSum/gl.aligned)
                .put("mainMuxDeltaUs",main.maxMuxDiff).put("ultraMuxDeltaUs",wide.maxMuxDiff)
                .put("midtoneGainMean",gl.gainSum/gl.aligned).put("sampledPixels",gl.samples)
                .put("sampledHighlightCandidates",gl.potential).put("video",check).put("bytes",tmp.length())
                .put("encoder",video.encoder()).put("elapsedMs",SystemClock.elapsedRealtime()-start);
            if(!p.active())throw new CancellationException("已取消融合");
            if(!tmp.renameTo(out))throw new IOException("无法保存成片");
            Recorder.write(new File(folder,"fusion.json"),report);
            return report;
        }finally{if(tmp.exists())tmp.delete();}
    }
}
