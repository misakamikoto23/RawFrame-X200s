package lab.x200s.raw;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** Log capture only. All controller state belongs to the camera looper. */
final class ExposureControl {
    static final int LIMIT=30,METER_MAX=23;
    static final double[] SPEED={0,.5,1,2};
    static final String[] LABEL={"系统","慢","中","快"};
    static boolean matches(long ns,int iso,long askedNs,int askedIso){
        if(ns<=0||iso<=0||askedNs<=0||askedIso<=0)return false;
        double ratio=(ns*(double)iso)/(askedNs*(double)askedIso);
        return ratio>.75&&ratio<4./3;
    }
    static int speed(int n){return n>=0&&n<SPEED.length?n:0;}
    static int limit(int n){return Math.min(LIMIT,Math.max(-LIMIT,n));}
    static int steps(int tenth,double unit,int low,int high){
        if(!(unit>0)||!Double.isFinite(unit)||low>high)return 0;
        int n=(int)Math.round(Math.abs(limit(tenth))/(10*unit));
        return Math.max(low,Math.min(high,tenth<0?-n:n));
    }
    static final class Settings {
        final int tenths,rate;
        final boolean manual;
        Settings(boolean manual,int tenths,int rate){
            this.manual=manual;this.tenths=limit(tenths);this.rate=speed(rate);
        }
        int mode(){return manual?2:rate==0?0:1;}
    }
    static final class Frame {
        final Settings settings;
        final float logEv;
        Frame(Settings settings,float ev){this.settings=settings;logEv=ev;}
    }
    private static double move(double old,double goal,double bound){
        return old+Math.max(-bound,Math.min(bound,goal-old));
    }
    private long gainTime;
    private double applied;
    private boolean wasManual;
    Frame gain(long timestamp,Settings s){
        double target=s.manual?s.tenths*.1:0;
        if(!s.manual||!wasManual||s.rate==0||gainTime==0)applied=target;
        else if(timestamp>gainTime)
            applied=move(applied,target,SPEED[s.rate]*Math.min(.25,(timestamp-gainTime)*1.e-9));
        wasManual=s.manual;
        if(timestamp>gainTime)gainTime=timestamp;
        return new Frame(s,(float)applied);
    }

    // Two green sites at each position, evenly spaced on a centered 16:9 crop.
    // The trimmed log average limits influence from windows and near-black pixels.
    private final double[] samples=new double[32*18];
    double meter(ByteBuffer src,int stride,int cropX,int cropY,int cfa,
                 float[] black,int white,float greenEven,float greenOdd){
        if(src==null||cfa<0||cfa>3||cropX<0||cropY<0||((cropX|cropY|stride)&1)!=0||
           stride<2L*(cropX+3840L)||((long)cropY+2159)*stride+2L*(cropX+3840)>src.remaining()||
           black==null||black.length<4||!(white>0&&greenEven>0&&greenOdd>0))return Double.NaN;
        int g0=Math.min(cfa^1,cfa^2),g1=3-g0;
        if(!(black[g0]>=0&&black[g1]>=0&&white>black[g0]&&white>black[g1]))return Double.NaN;
        double s0=greenEven/(white-black[g0]),s1=greenOdd/(white-black[g1]);
        ByteBuffer in=src.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        int start=in.position()+cropY*stride+cropX*2;
        int n=0;
        for(int j=0;j<18;j++){
            int base=start+(60+120*j)*stride+120;
            for(int i=0;i<32;i++){
                int p=base+240*i;
                double a=((in.getShort(p+2*g0)&65535)-black[g0])*s0;
                double b=((in.getShort(p+stride+2*(g1&1))&65535)-black[g1])*s1;
                samples[n++]=Math.log(Math.max(.002,Math.min(1.,(a+b)*.5)));
            }
        }
        Arrays.sort(samples);
        double total=0;
        int trim=n/10;
        for(int i=trim;i<n-trim;i++)total+=samples[i];
        return Math.exp(total/(n-2*trim));
    }
    private static final double LN2=Math.log(2.);
    private double requested;
    private long anchor,previous;
    long shutter;
    int iso;
    void reset(){previous=anchor=shutter=0;iso=0;requested=0;}
    boolean due(long ts){return previous==0||ts-previous>=66000000L;}
    // Compute the absolute target using the *measured* sensitivity and exposure of
    // this RAW frame, not the last request (which can be several frames ahead).
    boolean update(long ts,double gray,long measuredNs,int measuredIso,int tenths,int rate,
                   long minNs,long maxNs,int minIso,int maxIso){
        if(ts<=0||!due(ts)||speed(rate)==0||measuredNs<=0||measuredIso<=0||
           !Double.isFinite(gray)||gray<=0||minNs<=0||minNs>maxNs||minIso<=0||minIso>maxIso)return false;
        double actual=Math.log(measuredNs*(double)measuredIso)/LN2;
        if(previous==0){
            requested=actual;
            anchor=Math.max(minNs,Math.min(maxNs,measuredNs));
        }
        double duration=previous==0?0:Math.min(.20,(ts-previous)*1.e-9);
        previous=ts;
        // At high positive EV keep the meter target below sensor saturation.
        double target=.18*Math.pow(2.,Math.min(METER_MAX,limit(tenths))*.1);
        double goal=actual+Math.log(target/gray)/LN2;
        double low=Math.log(minNs*(double)minIso)/LN2,high=Math.log(maxNs*(double)maxIso)/LN2;
        goal=Math.max(low,Math.min(high,goal));
        double distance=Math.abs(goal-requested);
        if(distance>.045)
            requested=move(requested,goal,Math.min(SPEED[rate]*duration,distance*.55));
        requested=Math.max(low,Math.min(high,requested));
        double product=Math.pow(2.,requested);
        // Keep the metering entry shutter while the requested ISO is achievable.
        // Adjust time only after reaching an ISO boundary.
        int nextIso=(int)Math.max(minIso,Math.min(maxIso,Math.round(product/anchor)));
        long nextTime=nextIso==minIso||nextIso==maxIso?
            Math.max(minNs,Math.min(maxNs,Math.round(product/nextIso))):anchor;
        if(nextTime==shutter&&nextIso==iso)return false;
        iso=nextIso;shutter=nextTime;return true;
    }
}
