package lab.x200s.raw;

/** Still timing is independent of the viewfinder and movie rate. */
final class ShiftTiming {
    static final long SECOND=1000000000L, PREVIEW=33333333L;
    static final int[] SHUTTERS={1,2,3,4,5,6,8,10,13,15,20,25,30,40,48,50,60,80,100,120,
            125,160,200,250,320,400,500,640,800,1000,2000,4000,5000,8000};
    static final int HDR_FASTEST=5000;
    static int[] choices(boolean hdr){
        return hdr?java.util.Arrays.copyOf(SHUTTERS,SHUTTERS.length-1):SHUTTERS;
    }
    static long time(int den){return den>0?Math.round(1e9/den):0;}
    static String label(int den){return den==1?"1 s":den>1?"1/"+den:"—";}
    static String seconds(long ns){
        if(ns<=0)return "—";
        if(ns>=950000000L)return Math.round(ns/1e9)+" s";
        int den=(int)Math.round(1e9/ns);
        if(Math.abs(den*(double)ns/1e9-1)>.025)
            return String.format(java.util.Locale.US,"%.2f s",ns/1e9);
        return label(den);
    }
    static long period(long ns,long max){
        return Math.min(max,Math.max(PREVIEW,ns+1000000L));
    }
    static int videoDen(int den,int rate){return den>0?Math.max(den,rate):0;}
    static int previewGain(int iso,int denominator,int limit){
        if(denominator<=0||denominator>=30)return iso;
        return Math.min(limit,(int)Math.round(iso*30./denominator));
    }
    static long estimateSec(int target,long base){return estimateSec(target,base,1);}
    static long estimateSec(int target,long base,int stops){
        int factor=1<<stops;
        long ns=target==ShiftBracket.HDR?
            (period(base,Long.MAX_VALUE)+period(base/factor,Long.MAX_VALUE)+period(factor*base,Long.MAX_VALUE))*(target/3):
            target*period(base,Long.MAX_VALUE);
        return Math.max(1,Math.round(ns/1e9));
    }
    final int target,iso;
    final long[] exposures,periods;
    final long maxNs,expectedNs,retryMs,stallMs,timeoutMs;
    final ShiftBracket hdr;
    int invalid,consecutive;
    ShiftTiming(int target,long base,int iso,long min,long max,long maxPeriod,int low,int high){
        this(target,base,iso,min,max,maxPeriod,low,high,1);
    }
    ShiftTiming(int target,long base,int iso,long min,long max,long maxPeriod,int low,int high,int stops){
        if(!ShiftBracket.valid(target))throw new IllegalArgumentException("无效连拍张数");
        this.target=target;this.iso=iso;
        if(target==ShiftBracket.HDR){
            hdr=new ShiftBracket(base,iso,min,max,maxPeriod,low,high,stops);
            exposures=hdr.shutter;
        }else{
            hdr=null;
            if(base>0&&(min<1||maxPeriod<PREVIEW||base<min||base>max||base>maxPeriod))
                throw new IllegalArgumentException("当前镜头不支持所选快门");
            if(base>0&&(iso<low||iso>high))throw new IllegalArgumentException("所选 ISO 超出镜头范围");
            exposures=new long[]{base};
        }
        long longest=0,cycle=0;
        periods=new long[exposures.length];
        for(int i=0;i<periods.length;i++){
            periods[i]=base==0?PREVIEW:period(exposures[i],maxPeriod);
            longest=Math.max(longest,periods[i]);cycle+=periods[i];
        }
        maxNs=longest;
        expectedNs=cycle*(target/periods.length);
        // Some HALs use the longest frame period for every exposure of a bracket.
        long ms=(longest+999999L)/1000000L;
        retryMs=Math.max(1500L,1000L+3*ms);
        stallMs=Math.max(7000L,2500L+ms*periods.length*3);
        timeoutMs=Math.max(hdr==null?Math.max(10000L,target*250L):24000L,2*retryMs+1500L+target*ms*3/2);
    }
    boolean slow(){return maxNs>PREVIEW+1000000L;}
    boolean verified(long ns,int actualIso){
        if(exposures[0]<=PREVIEW)return true;
        boolean ok=ns>0&&actualIso>0&&Math.abs(ShiftBracket.stops((double)ns/exposures[0]))<=.08
                &&Math.abs(ShiftBracket.stops((double)actualIso/iso))<=.08;
        if(ok)consecutive=0;else{invalid++;consecutive++;}
        return ok;
    }
    boolean gap(int previous,long delta,long actual){
        long expected=periods[previous%periods.length];
        if(actual>0)expected=Math.max(expected,actual);
        return delta>expected+expected/2;
    }
}
