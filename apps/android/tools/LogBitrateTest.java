package lab.x200s.raw;

/** Desktop-only test. No Android classes, storage benchmarks or camera access. */
final class LogBitrateTest {
    private static void check(boolean ok){if(!ok)throw new AssertionError();}
    public static void main(String[] args) {
        check(LogBitrate.stored(-1)==LogBitrate.AUTO);
        check(LogBitrate.stored(0)==LogBitrate.AUTO);
        check(LogBitrate.stored(125)==LogBitrate.AUTO);
        check(LogBitrate.AUTO.uhdTarget(30)==59_719_680);
        check(LogBitrate.AUTO.uhdTarget(24)==47_775_744);
        check(LogBitrate.AUTO.uhdTarget(18)==35_831_808);
        check(LogBitrate.AUTO.resolve(3840,2160,30,1_000,50_000_000)==50_000_000);
        check(LogBitrate.AUTO.resolve(3840,2160,30,65_000_000,70_000_000)==65_000_000);
        check(LogBitrate.AUTO.target(7680,4320,60)==120_000_000);
        check(LogBitrate.AUTO.testBytes(30)==6_200_000_000L);
        check(LogBitrate.M200.testBytes(30)==16_500_000_000L);
        for(int fps:new int[]{18,24,30})for(int mbps:new int[]{100,150,200}){
            LogBitrate choice=LogBitrate.stored(mbps);
            int bps=mbps*1_000_000;
            check(choice.uhdTarget(fps)==bps);
            check(choice.resolve(3840,2160,fps,1_000,bps)==bps);
            check(choice.resolve(3840,2160,fps,1_000,bps-1)==0);
            check(choice.resolve(3840,2160,fps,bps+1,bps+2)==0);
            long budget=choice.bytesPerFrame(fps)*fps;
            check(budget>=bps/8&&budget<bps/8+fps);
            check(choice.testBytes(fps)>=budget*600);
        }
        System.out.println("Log bitrate targets, codec limits, preference fallback and space estimates passed.");
    }
}
