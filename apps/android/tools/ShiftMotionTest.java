package lab.x200s.raw;

/** JVM-only timing checks. Compile alongside ShiftMotionTime.java. */
final class ShiftMotionTest {
    private static void check(boolean ok,String label){
        if(!ok)throw new AssertionError(label);
    }
    public static void main(String[] args){
        long t=9_007_199_254_740_999L; // ensure ns precision beyond 2^53
        ShiftMotionTime w=new ShiftMotionTime(t,5_000_001,10_000_001);
        check(w.available()&&w.firstMid==t+2_500_000&&w.centerMid==t+7_500_001,"odd durations");
        check(w.reference().equals("center_estimate"),"reference");
        ShiftMotionTime.Match m=new ShiftMotionTime.Match(w,true);
        check(m.delta()==null&&!m.bracketed(),"empty sample set");
        m.add(w.end);m.add(w.end+1);
        check(m.inside==0&&!m.bracketed()&&m.delta()==2_500_000,"end-exclusive");
        m.add(w.begin);
        check(m.inside==1&&m.bracketed(),"begin-inclusive");
        m.add(w.mid+50);m.add(w.mid-50);m.add(w.mid-70);
        check(m.before==w.mid-50&&m.after==w.mid+50&&m.delta()==-50,"tie and reverse order");
        m.add(w.mid);
        check(m.bracketed()&&m.delta()==0&&m.inside==5,"exact");
        m=new ShiftMotionTime.Match(w,false);
        m.add(w.mid);
        check(!m.comparable&&m.delta()==null&&m.inside==0&&!m.bracketed(),"different clocks");
        w=new ShiftMotionTime(t,8_000_000,-1);
        check(w.mid==t+4_000_000&&w.centerMid<0&&w.reference().equals("first_row"),"missing skew");
        w=new ShiftMotionTime(t,8_000_000,0);
        check(w.mid==w.firstMid&&w.centerMid==w.mid,"zero skew");
        for(ShiftMotionTime invalid:new ShiftMotionTime[]{
                new ShiftMotionTime(-1,200,0),new ShiftMotionTime(t,0,1),
                new ShiftMotionTime(t,-1,-1),new ShiftMotionTime(Long.MAX_VALUE-2,10,4)}){
            m=new ShiftMotionTime.Match(invalid,true);
            m.add(t);check(!m.comparable&&m.delta()==null,"unavailable time");
        }
        // At 200 Hz a short exposure may contain no samples even with a valid bracket.
        for(int i=0;i<16;i++){
            long start=t+35_000_000L*i;
            w=new ShiftMotionTime(start,1_000_000,4_000_000);
            m=new ShiftMotionTime.Match(w,true);
            for(int j=0;j<120;j++)m.add(t+j*5_000_000L);
            check(m.inside==0&&m.bracketed()&&m.delta()==-2_500_000,"burst timing "+i);
        }
        // Simulate a long delay before the final 1 s / +1 EV shots, well past
        // the previous 8192-sample limit. Verify the last two integrations are
        // covered and the end-exclusive rule still works at 200 Hz.
        for(long duration:new long[]{1_000_000_000L,2_000_000_000L}){
            long centerStart=t+160_000_000_000L-duration;
            w=new ShiftMotionTime(centerStart-5_000_000L,duration,10_000_000L);
            m=new ShiftMotionTime.Match(w,true);
            for(int j=0;j<40960;j++)m.add(t+j*5_000_000L);
            check(m.bracketed()&&m.delta()==0&&m.inside==duration/5_000_000L,
                    "late long exposure "+duration);
        }
        System.out.println("Shift motion timing passed: 16-frame burst, 160 s long capture, bounds and clock isolation.");
    }
}
