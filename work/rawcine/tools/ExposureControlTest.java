package lab.x200s.raw;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Offline generated Bayer, exposure changes, sensor delay and recording EV. */
public final class ExposureControlTest {
    private static void check(boolean b){if(!b)throw new AssertionError();}
    private static void near(double a,double b,double delta){
        if(!Double.isFinite(a)||Math.abs(a-b)>delta)throw new AssertionError(a+" vs "+b);
    }
    private static void meter(){
        ExposureControl c=new ExposureControl();
        int stride=4096*2+64, pad=128;
        ByteBuffer v=ByteBuffer.allocateDirect(pad+stride*3072).order(ByteOrder.LITTLE_ENDIAN);
        v.position(pad);
        float[] black={64,70,50,61};
        for(int cfa=0;cfa<4;cfa++){
            for(int j=0;j<18;j++)for(int i=0;i<32;i++){
                int off=pad+stride*(456+60+120*j)+2*(128+60+120*i);
                for(int k=0;k<4;k++){
                    double x=(k==cfa||k==(cfa^3))?.9:(k<2?.18:.15);
                    if(i==0)x=0;
                    if(i==28)x=1;
                    v.putShort(off+(k/2)*stride+(k%2)*2,(short)Math.round(black[k]+(1023-black[k])*x));
                }
            }
            near(c.meter(v,stride,128,456,cfa,black,1023,1,1.2f),.18,.001);
            check(v.position()==pad);
        }
        check(Double.isNaN(c.meter(v,1,128,456,0,black,1023,1,1)));
        check(Double.isNaN(c.meter(v,stride,128,456,9,black,1023,1,1)));
    }
    private static double ev(double p){return Math.log(p)/Math.log(2);}
    private static void simulate(int rate,int fps,int change,int bias){
        ExposureControl c=new ExposureControl();
        long[] t=new long[4];int[] iso=new int[4];
        long start=12000000;int base=400;
        java.util.Arrays.fill(t,start);java.util.Arrays.fill(iso,base);
        double initial=start*(double)base,prior=0,elapsed=0;
        long last=0;int requests=0;
        double max=ExposureControl.SPEED[rate];
        for(int i=0;i<=fps*10;i++){
            long ts=1000000000L+Math.round(i*1e9/fps);
            int ix=i%4;
            double gray=.18*t[ix]*iso[ix]/initial*Math.pow(2,change);
            if(c.due(ts)){
                boolean newRequest=c.update(ts,gray,t[ix],iso[ix],bias,rate,50000,Math.round(1e9/fps),71,6400);
                if(newRequest)requests++;
                double current=ev(c.shutter*(double)c.iso/initial);
                check(c.shutter>0&&c.shutter<=Math.round(1e9/fps));
                check(c.iso>=71&&c.iso<=6400);
                if(last!=0)check(Math.abs(prior-current)<=max*(ts-last)*1e-9+.018);
                prior=current;
                if(i>0&&Math.abs(current-(bias*.1-change))>.12)elapsed=i/(double)fps;
                last=ts;
            }
            t[ix]=c.shutter;iso[ix]=c.iso;
        }
        near(prior,bias*.1-change,.065);
        check(requests<130);
        check(elapsed<Math.abs(bias*.1-change)/max+.45);
        c.reset();check(c.shutter==0&&c.iso==0);
    }
    public static void main(String[] args){
        meter();
        check(ExposureControl.matches(10001000,395,10000000,400));
        check(!ExposureControl.matches(20000000,400,10000000,400));
        check(!ExposureControl.matches(10000000,200,10000000,400));
        for(int i=-30;i<=30;i++)check(ExposureControl.steps(i,.1f,-40,40)==i);
        check(ExposureControl.steps(30,1./3,-6,6)==6);
        check(ExposureControl.steps(-12,1./3,-6,6)==-4);
        check(ExposureControl.steps(-17,0,0,0)==0);
        long sec=1000000000L;
        for(int rate=1;rate<=3;rate++){
            for(int fps:new int[]{18,24,30}){
                for(int shift:new int[]{-2,-1,0,1,2})
                    for(int bias:new int[]{-10,0,10})simulate(rate,fps,shift,bias);
                ExposureControl c=new ExposureControl();
                c.gain(sec,new ExposureControl.Settings(true,0,rate));
                for(int i=1;i<=fps;i++){
                    double v=c.gain(sec+Math.round(i*1e9/fps),new ExposureControl.Settings(true,30,rate)).logEv;
                    near(v,ExposureControl.SPEED[rate]*i/fps,1e-5);
                }
                near(c.gain(sec*2+1,new ExposureControl.Settings(false,20,rate)).logEv,0,0);
                near(c.gain(sec*2+2,new ExposureControl.Settings(true,-50,0)).logEv,-3,0);
            }
        }
        System.out.println("Meter passed for all CFA layouts, 135 delayed AE sequences, EV quantization, all speed presets, 18/24/30 fps");
    }
}
