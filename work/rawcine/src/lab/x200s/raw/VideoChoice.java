package lab.x200s.raw;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;

/** Android-independent intersection of recorder sizes, AE ranges and surface encoders. */
final class VideoChoice {
    static final class Mode {
        final int width,height;
        final long minNs;
        Mode(int width,int height,long minNs){
            this.width=width;this.height=height;this.minNs=minNs;
        }
    }
    static final class Rate {
        final int low,high;
        Rate(int low,int high){this.low=low;this.high=high;}
    }
    interface Probe {
        // Zero means no suitable encoder. Otherwise return the supported target bitrate.
        int bitrate(boolean hevc,int width,int height,int fps,int requested);
    }
    final int width,height,fps,bitrate;
    final Rate ae;
    final boolean hevc;

    private VideoChoice(Mode mode,Rate ae,int fps,int bitrate,boolean hevc){
        width=mode.width;height=mode.height;this.ae=ae;
        this.fps=fps;this.bitrate=bitrate;this.hevc=hevc;
    }
    private static int target(int width,int height,int fps,boolean hevc){
        int pixels=width*height;
        int mbps=pixels>=3840*2160?48:pixels>=1920*1080?16:pixels>=1280*720?8:4;
        return Math.max(500_000,(int)(mbps*1000L*(hevc?700:1000)*fps/30));
    }
    private static VideoChoice choose(Mode mode,List<Rate> rates,Probe probe,boolean hevc){
        int w=mode.width,h=mode.height;
        if(w<=0||h<=0||Math.max(w,h)>3840||Math.min(w,h)>2160||((w|h)&1)!=0)return null;
        // Legacy cameras can return 0 for an unknown minimum duration. In that case
        // require an explicit AE ceiling. Allow rounding of nominal 29.97 to 30.
        int limit=mode.minNs>0?(int)Math.min(30L,1_001_000_030L/mode.minNs):30;
        VideoChoice best=null;
        for(Rate rate:rates){
            if(rate.low<1||rate.high<rate.low||rate.low>limit)continue;
            if(rate.high>30&&(mode.minNs<=0||mode.minNs<33_000_000L))continue;
            int fps=Math.min(rate.high,limit);
            if(best!=null){
                if(fps<best.fps)continue;
                if(fps==best.fps&&(rate.high>best.ae.high||
                        rate.high==best.ae.high&&rate.low<=best.ae.low))continue;
            }
            int bitrate=probe.bitrate(hevc,w,h,fps,target(w,h,fps,hevc));
            if(bitrate>0)best=new VideoChoice(mode,rate,fps,bitrate,hevc);
        }
        return best;
    }
    private int rank(){
        if(width==3840&&height==2160)return 0;
        if(width==1920&&height==1080)return 1;
        if(width==1280&&height==720)return 2;
        return 3;
    }
    private int priority(){
        // A slow SD preview size should not outrank a viable 24/25 fps HD stream.
        return (width*height>=1280*720?0:3)+(fps>=30?0:fps>=24?1:2);
    }
    static List<VideoChoice> options(List<Mode> modes,List<Rate> rates,Probe probe){
        List<VideoChoice> out=new ArrayList<>();
        Comparator<VideoChoice> order=Comparator.comparingInt(VideoChoice::priority)
            .thenComparingInt(VideoChoice::rank).thenComparingInt(c->-c.width*c.height)
            .thenComparingInt(c->-c.fps);
        for(boolean hevc:new boolean[]{false,true}){
            List<VideoChoice> candidates=new ArrayList<>();
            for(Mode mode:modes){
                VideoChoice c=choose(mode,rates,probe,hevc);
                if(c!=null)candidates.add(c);
            }
            candidates.sort(order);
            // Keep common formats, plus one vendor-specific alternative in each
            // resolution band. Do not flood the menu with dozens of preview sizes.
            boolean[] alternative=new boolean[4];
            HashSet<Integer> used=new HashSet<>();
            for(VideoChoice c:candidates){
                if(!used.add(c.width*4096+c.height))continue;
                int band=c.width*c.height>=1920*1080?0:c.width*c.height>=1280*720?1:
                        c.width*c.height>=640*480?2:3;
                if(c.rank()==3&&alternative[band])continue;
                alternative[band]=true;
                out.add(c);
            }
        }
        return out;
    }
}
