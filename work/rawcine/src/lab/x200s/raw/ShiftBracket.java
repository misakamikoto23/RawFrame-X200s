package lab.x200s.raw;

/** A fixed-ISO, interleaved 0 / -N / +N EV sequence. All times in sensor nanoseconds. */
final class ShiftBracket {
    static final int HDR=48;
    static final int[] MODES={16,32,HDR,64};
    static final int[] EV={0,-1,1};
    static boolean valid(int n){for(int v:MODES)if(n==v)return true;return false;}
    final long[] shutter;
    final long duration;
    final int iso,stops;
    final int[] ev;
    static int[] order(int stops){
        if(stops<1||stops>3)throw new IllegalArgumentException("包围范围仅支持 ±1、±2、±3 EV");
        return new int[]{0,-stops,stops};
    }
    String label(){return "−"+stops+" / 0 / +"+stops+" EV";}

    int rejected,skipped,badRun;

    ShiftBracket(long base,int gain,long minNs,long maxNs,long maxPeriod,int minIso,int maxIso){
        this(base,gain,minNs,maxNs,maxPeriod,minIso,maxIso,1);
    }
    ShiftBracket(long base,int gain,long minNs,long maxNs,long maxPeriod,int minIso,int maxIso,int stops){
        ev=order(stops);this.stops=stops;
        int factor=1<<stops;
        if(base<=0||gain<=0)throw new IllegalArgumentException("请等待测光稳定后重试");
        if(minNs<=0||maxNs<minNs||maxPeriod<33333333L||minIso<1||maxIso<minIso)
            throw new IllegalArgumentException("镜头未提供有效的手动曝光范围");
        if(base/factor<minNs)throw new IllegalArgumentException("−"+stops+" EV 已超出快门范围，请降低 ISO 或减弱光照");
        if(base>Math.min(maxNs,maxPeriod)/factor)throw new IllegalArgumentException("+"+stops+" EV 已超出快门范围，请缩短基准快门");
        if(gain<minIso||gain>maxIso)throw new IllegalArgumentException("基准 ISO 超出手动范围");
        shutter=new long[]{base,base/factor,factor*base};
        iso=gain;
        // Never truncate the long exposure to the 30 fps preview period.
        duration=Math.min(maxPeriod,Math.max(33333333L,shutter[2]+Math.min(maxPeriod-shutter[2],1000000L)));
    }
    static double stops(double ratio){return Math.log(ratio)/Math.log(2);}
    double measured(long time,int gain){return stops((time*(double)gain)/(shutter[0]*(double)iso));}

    // Recover a missing lane on the next cycle. A repeating burst may run longer than 48 frames.
    boolean accept(int index,int lane,long time,int gain){
        if(lane<0||lane>=3)return false;
        if(lane!=index%3){skipped++;return false;}
        if(time<=0||gain<=0||Math.abs(stops((double)time/shutter[lane]))>.16||
           Math.abs(stops((double)gain/iso))>.08||Math.abs(measured(time,gain)-ev[lane])>.16){
            rejected++;badRun++;return false;
        }
        badRun=0;
        return true;
    }
    static boolean matchesReference(double ratio,int index){return matchesReference(ratio,index,1);}
    static boolean matchesReference(double ratio,int index,int stops){
        // Each measurement may be +/- 0.16 stops off its target.
        return stops>=1&&stops<=3&&index>=0&&ratio>0&&Math.abs(stops(ratio)+EV[index%3]*stops)<=.321;
    }
    static int reference(double[] exposure,float[] score){
        if(exposure.length!=HDR||score.length!=HDR)throw new IllegalArgumentException();
        double[] base=new double[HDR/3];
        float[] detail=new float[HDR/3];
        for(int i=0;i<base.length;i++){base[i]=exposure[3*i];detail[i]=score[3*i];}
        return ShiftPlan.reference(base,detail)*3;
    }
}
