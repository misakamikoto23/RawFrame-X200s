package lab.x200s.raw;

import java.util.List;
import java.util.Locale;

/** Camera2 timing for one RAW stream. Neither these estimates nor the
 * sensor's minimum period include DNG conversion, storage or preview. */
final class PortableRate implements Comparable<PortableRate> {
    final long pixels,minNs,stallNs;
    final int storageBits;
    final boolean highOnly,levelConflict;

    PortableRate(long pixels,int storageBits,boolean highOnly,long minNs,long stallNs,
                 int staticWhite,boolean dynamicWhite){
        this.pixels=pixels;this.storageBits=storageBits;this.highOnly=highOnly;
        this.minNs=Math.max(0,minNs);
        this.stallNs=stallNs<0?-1:stallNs;
        // DngCreator needs white and black levels in the same units as
        // the samples. Packed streams can report frame-specific levels.
        levelConflict=staticWhite>(1<<storageBits)-1&&!dynamicWhite;
    }
    long interval(){
        if(minNs==0)return 0;
        long stall=Math.max(0,stallNs);
        return minNs>Long.MAX_VALUE-stall?Long.MAX_VALUE:minNs+stall;
    }
    private long bucket(){
        // Treat 29.97 and 30 as a tie. Missing timing never means infinite FPS.
        return minNs==0?Long.MAX_VALUE:Math.round(interval()/1e6);
    }
    @Override public int compareTo(PortableRate b){
        int cmp=Boolean.compare(levelConflict,b.levelConflict);
        if(cmp==0)cmp=Long.compare(bucket(),b.bucket());
        if(cmp==0)cmp=Boolean.compare(highOnly,b.highOnly);
        if(cmp==0)cmp=Boolean.compare(stallNs<0,b.stallNs<0);
        if(cmp==0&&minNs==0)cmp=Long.compare(stallNs,b.stallNs);
        // Prefer native RAW_SENSOR (direct DNG path) then RAW12 over RAW10
        // at the same size and speed. Container width isn't sensor precision.
        if(cmp==0)cmp=Long.compare(b.pixels,pixels);
        return cmp==0?Integer.compare(b.storageBits,storageBits):cmp;
    }
    private int tier(){
        // Keep the default in the app's on-device processing range where
        // possible. Huge and high-resolution-only modes stay selectable.
        return (levelConflict?4:0)+(pixels>26_000_000L?2:0)+(highOnly?1:0);
    }
    static int balanced(List<PortableRate> rates){
        if(rates.isEmpty())return -1;
        int tier=Integer.MAX_VALUE;
        long largest=0;
        for(PortableRate r:rates){
            if(r.tier()<tier){tier=r.tier();largest=0;}
            if(r.tier()==tier)largest=Math.max(largest,r.pixels);
        }
        // A very small crop can win the explicit speed choice. For initial
        // selection retain at least half of the best tier's pixel count.
        int best=-1;
        for(int i=0;i<rates.size();i++){
            PortableRate r=rates.get(i);
            if(r.tier()!=tier||r.pixels<(largest+1)/2)continue;
            if(best<0||r.compareTo(rates.get(best))<0)best=i;
        }
        return best;
    }
    String label(){
        String timing=minNs==0?"帧时未知":String.format(Locale.US,"%s%.1f fps",
                stallNs<0?"传感器约 ":"声明约 ",1e9/interval());
        return (highOnly?"高分辨率 · ":"")+timing+(levelConflict?" · 电平待验":"");
    }
    String detail(){
        return label()+" · 最短帧时 "+ms(minNs==0?-1:minNs)+" · 停顿 "+ms(stallNs);
    }
    private static String ms(long ns){
        return ns<0?"未知":String.format(Locale.US,"%.2f ms",ns/1e6);
    }
}
