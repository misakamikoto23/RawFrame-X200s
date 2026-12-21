package lab.x200s.raw;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import static lab.x200s.raw.VideoChoice.*;

/** Pure-JVM capability fixtures. They do not claim hardware support on any particular model. */
public final class VideoChoiceTest {
    private static final Probe ALL=(hevc,w,h,fps,bps)->bps;
    private static final Probe AVC_ONLY=(hevc,w,h,fps,bps)->hevc?0:bps;
    private static final List<Rate> RATES=Arrays.asList(new Rate(15,30),new Rate(30,30),
                                                        new Rate(24,24),new Rate(15,15));
    private static final Mode UHD=new Mode(3840,2160,33_366_667L),
            HD=new Mode(1920,1080,33_333_334L),SMALL=new Mode(1280,720,16_666_666L),
            VGA=new Mode(640,480,0L);
    private static void check(boolean ok,String msg){
        if(!ok)throw new AssertionError(msg);
    }
    private static List<VideoChoice> choices(Probe p,Mode... cameras){
        return VideoChoice.options(Arrays.asList(cameras),RATES,p);
    }
    public static void main(String[] args){
        List<VideoChoice> avc=choices(AVC_ONLY,VGA,HD,UHD,SMALL,UHD);
        check(avc.size()==4,"AVC-only, duplicate sizes");
        int[] widths={3840,1920,1280,640};
        for(int i=0;i<widths.length;i++){
            VideoChoice v=avc.get(i);
            check(v.width==widths[i]&&!v.hevc&&v.fps==30&&v.ae.low==30&&v.ae.high==30,
                  "resolution priority, exact AE range and rounded sensor interval");
        }
        List<VideoChoice> both=choices(ALL,HD,UHD);
        check(both.size()==4&&!both.get(1).hevc&&both.get(2).hevc&&both.get(2).width==3840,
              "all AVC modes before HEVC");
        check(both.get(0).bitrate>both.get(2).bitrate&&both.get(1).bitrate>both.get(3).bitrate,"bit budgets");
        List<VideoChoice> capped=choices((hevc,w,h,fps,bps)->w>1920&&!hevc?0:Math.min(bps,9_000_000),UHD,HD);
        check(capped.size()==3&&capped.get(0).width==1920&&capped.get(0).bitrate==9_000_000,
              "H.264 at 1080p preferred when only HEVC can do 4K");
        List<VideoChoice> slow=choices(AVC_ONLY,new Mode(3840,2160,41_666_667L),VGA,HD);
        check(slow.get(0).width==1920&&slow.get(1).fps==24&&slow.get(1).ae.low==24,
              "4K slow stream cannot promise 30; select 1080p30 first");
        check(choices(AVC_ONLY,new Mode(3840,2160,70_000_000L)).isEmpty(),"outside AE floor");
        List<VideoChoice> limited=choices((hevc,w,h,fps,bps)->fps>24?0:bps,HD);
        check(limited.size()==2&&limited.get(0).fps==24,"codec rate limit");
        check(choices((hevc,w,h,fps,bps)->0,HD).isEmpty(),"no video encoder");
        check(choices(AVC_ONLY,new Mode(0,0,0),new Mode(1281,720,0)).isEmpty(),"invalid sizes");
        check(choices(AVC_ONLY).isEmpty(),"no camera sizes");
        check(VideoChoice.options(Arrays.asList(HD),Collections.emptyList(),ALL).isEmpty(),"no AE ranges");
        check(VideoChoice.options(Arrays.asList(SMALL),Arrays.asList(new Rate(60,60)),ALL).isEmpty(),"high-speed only");
        List<VideoChoice> odd=VideoChoice.options(Arrays.asList(new Mode(960,540,40_000_000L)),
                Arrays.asList(new Rate(10,30)),AVC_ONLY);
        check(odd.size()==1&&odd.get(0).fps==25&&odd.get(0).ae.high==30,"variable AE, duration-limited fallback");
        check(choices((hevc,w,h,fps,bps)->hevc?bps:0,SMALL).get(0).hevc,"HEVC-only");
        System.out.println("VideoChoice passed: AVC-only, HEVC-only, mixed, size/rate/bitrate limits and missing capabilities");
    }
}
