package lab.x200s.raw;

import java.util.Arrays;

final class ShiftBracketTest {
    private static void check(boolean v,String label){if(!v)throw new AssertionError(label);}
    private static ShiftBracket plan(long base,int iso){
        return new ShiftBracket(base,iso,100000,16000000000L,16000000000L,71,6400);
    }
    private static void reject(long time,int iso){
        try{plan(time,iso);throw new AssertionError("range");}catch(IllegalArgumentException expected){}
    }
    public static void main(String[] args){
        for(int span=1;span<=3;span++){
            long base=8_000_000L;
            ShiftBracket h=new ShiftBracket(base,200,100000,2000000000L,2000000000L,50,800,span);
            check(Arrays.equals(h.ev,new int[]{0,-span,span}),"exposure order");
            check(Arrays.equals(h.shutter,new long[]{base,base>>span,base<<span}),"exposure times");
            for(int i=0;i<48;i++){
                int lane=i%3;
                check(h.accept(i,lane,h.shutter[lane],200),"48 accepted");
                check(ShiftBracket.matchesReference((double)base/h.shutter[lane],i,span),"match actual");
            }
            check(!h.accept(1,1,base,200)&&!ShiftBracket.matchesReference(1,1,span),"refuse wrong bracket");
            try{new ShiftBracket(100000,200,100000,2000000000L,2000000000L,50,800,span);
                throw new AssertionError("minimum time");}catch(IllegalArgumentException expected){}
            try{new ShiftBracket(1000000000L,200,100000,8000000000L,1500000000L,50,800,span);
                throw new AssertionError("maximum frame time");}catch(IllegalArgumentException expected){}
        }
        for(int bad:new int[]{0,4,-1,32})try{ShiftBracket.order(bad);throw new AssertionError("range");}
        catch(IllegalArgumentException expected){}
        reject(0,200);reject(199999,200);reject(1000000,70);reject(1000000,6500);reject(8100000000L,80);
        for(int i=0;i<=100;i++)check(ShiftBracket.valid(i)==(i==16||i==32||i==48||i==64),"mode");
        for(int count:ShiftBracket.MODES){
            boolean[] seen=new boolean[count];
            for(int ref=0;ref<count;ref++){
                Arrays.fill(seen,false);
                for(int s=0;s<count;s++){
                    int j=ShiftPlan.source(s,ref);
                    check(!seen[j]&&(s!=0||j==ref),"mapping");
                    seen[j]=true;
                }
            }
        }
        for(long base:new long[]{200000,1000001,4000000,16666667,33333333}){
            ShiftBracket h=plan(base,400);
            check(h.duration>=2*base&&h.duration>=33333333,"long exposure truncated");
            int n=0;
            double[] exposures=new double[48];float[] scores=new float[48];
            for(int step=0;n<48&&step<200;step++){
                int lane=step%3;
                if(step%11==6)continue;
                long t=h.shutter[lane];
                if(!h.accept(n,lane,t,400))continue;
                check(n%3==lane,"sequence");
                check(Math.abs(h.measured(t,400)-ShiftBracket.EV[lane])<.0001,"actual EV");
                exposures[n]=t*400.;
                scores[n]=lane==0?n:999999;
                n++;
            }
            check(n==48&&h.skipped>0,"dropped frames");
            int ref=ShiftBracket.reference(exposures,scores);
            check(ref==45,"anchor must be base exposure");
            for(int i=0;i<48;i++)check(ShiftBracket.matchesReference(exposures[ref]/exposures[i],i),"compatible");
            check(!ShiftBracket.matchesReference(1,2),"false HDR");
            check(!h.accept(1,1,base,400)&&!h.accept(2,2,base,800),"unchanged shutter");
            check(!h.accept(2,2,base,400)&&!h.accept(0,0,0,0),"unreported or mismatched");
            check(h.rejected==4&&h.badRun==4,"count invalid");
            check(h.accept(0,0,base,400)&&h.badRun==0,"recovery");
            check(h.accept(1,1,h.shutter[1]*97/100,401),"hardware rounding");
        }
        System.out.println("Shift modes, reference mapping, +/-1 EV timing, dropped frame recovery and false HDR detection passed");
    }
}
