package lab.x200s.raw;

/** One slot per 1/18 s, using the monotonic sensor clock as the time base.
 * Each slot accepts its first source frame. Missing slots remain gaps, so late
 * frames do not shorten the clip. No interpolated or duplicate pictures. */
final class RetroClock {
    private long start,previous,slot=-1;
    int pending,planned,sourceCount,lastSkips;
    long presentationUs;
    boolean gap;
    boolean accept(long stamp){
        if(sourceCount>0&&stamp<=previous)throw new IllegalArgumentException("传感器时间戳未递增");
        if(sourceCount==0)start=stamp;
        sourceCount++;previous=stamp;
        long current=((stamp-start)*18L+500_000_000L)/1_000_000_000L;
        if(current==slot){pending++;planned++;return false;}
        gap=current>slot+1;slot=current;
        lastSkips=pending;pending=0;
        presentationUs=(current*1_000_000L+9)/18;
        return true;
    }
    double sourceFps(){return sourceCount<2?0:(sourceCount-1)*1e9/(previous-start);}
}
