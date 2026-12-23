package lab.x200s.raw;

import java.util.Arrays;

final class ShiftTimingTest {
    static void check(boolean v,String why){if(!v)throw new AssertionError(why);}
    static ShiftTiming shot(int n,int den,long max){
        return new ShiftTiming(n,ShiftTiming.time(den),100,100000,16000000000L,max,72,6400);
    }
    static void reject(int n,int den,long max){
        try{shot(n,den,max);throw new AssertionError("insufficient exposure capacity");}
        catch(IllegalArgumentException expected){}
    }
    public static void main(String[] args){
        long s=ShiftTiming.SECOND;
        check(ShiftTiming.SHUTTERS[0]==1&&ShiftTiming.time(1)==s,"menu");
        check("1 s".equals(ShiftTiming.label(1))&&"2 s".equals(ShiftTiming.seconds(2*s)),"seconds");
        check(ShiftTiming.videoDen(1,30)==30&&ShiftTiming.videoDen(1,18)==18&&ShiftTiming.videoDen(0,24)==0,"movie");
        check(ShiftTiming.previewGain(100,1,6400)==3000&&ShiftTiming.previewGain(400,1,6400)==6400,"preview");
        reject(48,8000,16*s);
        check(ShiftTiming.choices(true)[ShiftTiming.choices(true).length-1]==5000,"shortest bracket");
        check("0.67 s".equals(ShiftTiming.seconds(2*ShiftTiming.time(3))),"fractional time");
        for(int n:ShiftBracket.MODES)for(int den:ShiftTiming.choices(n==48)){
            ShiftTiming p=shot(n,den,16*s);
            check(p.exposures[0]==ShiftTiming.time(den)&&p.iso==100,"shutter must not follow preview ISO");
            long elapsed=0;
            for(int i=0;i<n;i++){
                int lane=i%p.periods.length;
                long t=p.exposures[lane];
                check(p.periods[lane]>=t,"period covers shutter");
                check(!p.gap(i,p.periods[lane],0),"normal interval");
                check(p.gap(i,p.periods[lane]*2,0),"skipped interval");
                check(!p.gap(i,p.maxNs,p.maxNs),"uniform vendor timing");
                if(p.hdr!=null)check(p.hdr.accept(i,lane,t,100),"bracket");
                else check(p.verified(t,100),"single");
                elapsed+=p.periods[lane];
            }
            check(elapsed==p.expectedNs,"duration");
            check(p.timeoutMs*1000000>p.maxNs*n+p.retryMs*1000000,"no early timeout");
            check(p.retryMs*1000000>p.maxNs*2&&p.stallMs>p.retryMs,"retry and stall");
        }
        ShiftTiming hdr=shot(48,1,16*s),regular=shot(64,1,16*s);
        for(int stops=1;stops<=3;stops++){
            ShiftTiming plan=new ShiftTiming(48,s,200,100000,16000000000L,16000000000L,50,6400,stops);
            check(Arrays.equals(plan.exposures,new long[]{s,s>>stops,s<<stops}),"full bracket");
            check(Math.round(plan.expectedNs/1e9)==ShiftTiming.estimateSec(48,s,stops),"duration estimate");
            check(plan.maxNs>=(s<<stops)&&plan.timeoutMs>plan.expectedNs/1000000,"time budget");
        }
        check(Arrays.equals(hdr.exposures,new long[]{s,s/2,2*s}),"HDR 1 s");
        check(hdr.expectedNs==56048000000L&&ShiftTiming.estimateSec(48,s)==56,"HDR estimate");
        check(regular.expectedNs==64064000000L&&ShiftTiming.estimateSec(64,s)==64,"normal estimate");
        check(!regular.verified(33333333L,100)&&!regular.verified(33333333L,3000)
            &&!regular.verified(s,3000)&&regular.consecutive==3,"ignore fallback");
        check(regular.verified(s-500000,100)&&regular.consecutive==0,"recover");
        reject(48,1,2*s-1);reject(64,1,s-1);
        check(shot(48,1,2*s).maxNs==2*s&&shot(64,1,s).maxNs==s,"boundary");
        ShiftTiming auto=new ShiftTiming(32,0,0,0,0,0,0,0);
        check(!auto.slow()&&auto.verified(1000,100)&&auto.retryMs==1500,"automatic");
        System.out.println("Still timing passed, 1 s x64 + HDR 0.5/1/2 s, actual exposure, preview and deadlines");
    }
}
