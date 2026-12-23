package lab.x200s.raw;

/** Offline tests. No camera or video files are accessed. */
final class RetroClockTest {
    private static void check(boolean condition){if(!condition)throw new AssertionError();}
    public static void main(String[] args){
        for(int hz:new int[]{18,20,24,30}){
            RetroClock c=new RetroClock();
            int kept=0,skipped=0;long prev=-1;
            for(int i=0;i<600*hz;i++){
                long ns=600000000000L+Math.round(i*1e9/hz);
                if(!c.accept(ns))continue;
                check(!c.gap&&c.presentationUs>prev);
                check(Math.abs(c.presentationUs-kept*1e6/18)<=.501);
                check(Math.abs(c.presentationUs*1000-(ns-600000000000L))<27779000L);
                prev=c.presentationUs;
                skipped+=c.lastSkips;kept++;
            }
            check(kept==10800&&skipped+c.pending==600*hz-kept&&c.planned==600*hz-kept);
            check(Math.abs(c.sourceFps()-hz)<.00001);
            System.out.println(hz+" Hz -> "+kept+" frames, "+c.planned+" planned skips");
        }
        RetroClock c=new RetroClock();
        check(c.accept(0)&&c.accept(55555556L)&&c.accept(166666667L)&&c.gap);
        check(c.presentationUs==166667L);
        boolean detected=false;
        try{c.accept(100);}catch(IllegalArgumentException ok){detected=true;}
        check(detected);
        System.out.println("Gap and non-monotonic clock checks passed.");
    }
}
