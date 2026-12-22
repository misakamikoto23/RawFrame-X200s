package lab.x200s.raw;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import lab.x200s.raw.PortableHdrMerge.Frame;

/**
 * Standalone long test for the production Java + JNI registration path.
 * Build native/portable_shift.cpp as the host library rawshift using the JDK
 * JNI headers. Run with -Djava.library.path=<host library directory> and
 * -XX:MaxDirectMemorySize=1024m. Synthetic Bayer inputs only, no image I/O.
 * Errors refer to the displacement at the frame centre, in sensor pixels.
 */
public final class NativeShiftCompareTest {
    private static final int W=4096,H=3072,N=16;
    private static final float[] BLACK={64,64,64,64},WB={1,1,1,1},CCM={1,0,0,0,1,0,0,0,1};
    private static final double[] SINE=new double[65536];
    private static final float[] PATTERN=new float[1024*1024];
    static {
        for(int i=0;i<SINE.length;i++)SINE[i]=Math.sin(i*Math.PI*2/SINE.length);
        Random seed=new Random(124);
        for(int i=0;i<PATTERN.length;i++)PATTERN[i]=seed.nextFloat()-.5f;
    }
    private static void check(boolean ok,String detail){
        if(!ok)throw new AssertionError(detail);
    }
    private static double sin(double x){
        return SINE[(int)(x*(65536/(2*Math.PI)))&65535];
    }
    private static double field(double x,double y){
        x+=2048;y+=2048;
        int a=(int)x,b=(int)y;
        double rx=x-a,ry=y-b;
        rx=rx*rx*(3-2*rx);ry=ry*ry*(3-2*ry);
        int p=(a+1024*b)&1048575;
        return (PATTERN[p]*(1-rx)+PATTERN[(p+1)&1048575]*rx)*(1-ry)
            +(PATTERN[(p+1024)&1048575]*(1-rx)+PATTERN[(p+1025)&1048575]*rx)*ry;
    }
    private static double target(double x,double y,boolean periodic){
        if(periodic)return .22+.06*sin(.17*x+.16*y)+.035*sin(.27*x-.25*y)
            +.023*sin(.08*x-.18*y)+.04*sin(.33*y+.09*x)+.01*sin(.29*x+.53*y);
        return .22+.18*field(x/53,y/53)+.13*field(x/16,y/16)+.09*field(x/6,y/6)+.03*field(x/3,y/3);
    }

    private final ByteBuffer[] planes=new ByteBuffer[N];
    private final double[] tx=new double[N],ty=new double[N],rad=new double[N],light=new double[N];
    private NativeShiftCompareTest(){
        for(int i=0;i<N;i++)planes[i]=ByteBuffer.allocateDirect(2*W*H).order(ByteOrder.LITTLE_ENDIAN);
    }
    private double error(int i,int ref,float dx,float dy){
        // Express both camera poses relative to the actual selected reference.
        double r=rad[i]-rad[ref],c=Math.cos(r),s=Math.sin(r);
        return Math.hypot(dx-(tx[i]-c*tx[ref]+s*ty[ref]),dy-(ty[i]-s*tx[ref]-c*ty[ref]));
    }
    private void run(String label,boolean periodic,int halfWidth,int halfHeight,double contrast,
                     double noise,double gain,double drift,double degrees,int minimum)throws Exception{
        Frame[] frames=new Frame[N];
        float[][] levels=new float[N][];
        Random rng=new Random(12345);
        for(int i=0;i<N;i++){
            ShortBuffer pixels=planes[i].asShortBuffer();
            int phase=i*7%16,sign=i==0?0:i%2==0?-1:1;
            tx[i]=(phase%4)*.5+drift*i;ty[i]=(phase/4)*.5;
            rad[i]=Math.toRadians(degrees)*sign;
            light[i]=1+gain*sign;
            double c=Math.cos(rad[i]),s=Math.sin(rad[i]),cx=(W-1)/2.,cy=(H-1)/2.;
            for(int row=0;row<H;row++){
                double x=cx+(-cx-tx[i])*c+(row-ty[i]-cy)*s;
                double y=cy+(-cx-tx[i])*-s+(row-ty[i]-cy)*c;
                for(int col=0;col<W;col++,x+=c,y-=s){
                    double v=.22;
                    if(Math.abs(x-W*.5)<=halfWidth&&Math.abs(y-H*.5)<=halfHeight)
                        v=target(x,y,periodic);
                    v=.22+(v-.22)*contrast+(noise>0?(rng.nextDouble()-.5)*noise:0);
                    pixels.put((short)Math.round(64+(4095-64)*(v*light[i])));
                }
            }
            // Keep exposure metadata fixed to simulate unreported flicker.
            frames[i]=new Frame(planes[i],BLACK,4095,i+1,10_000_000L,200);
            levels[i]=PortableNativeShift.calibration(frames[i],WB,CCM);
        }
        PortableNativeShift engine=new PortableNativeShift(W,H,0,frames,levels,1);
        PortableShiftAlign a=engine.align;
        try{
            engine.register(()->{});
        }catch(PortableNativeShift.Unavailable ex){
            throw ex;
        }catch(IOException rejected){
            // At the noise floor, safe rejection is also a valid result.
            if(minimum!=0||a.used>=4)throw rejected;
            System.out.println(label+" safely rejected, "+a.used+"/"+N+" matched");
            return;
        }
        int ref=a.reference,count=0;
        check(a.valid[ref],label+" invalid reference");
        double sum=0,max=0,maxGain=0;
        Map<String,Integer> reasons=new TreeMap<>();
        for(int i=0;i<N;i++){
            reasons.merge(a.reason[i],1,Integer::sum);
            if(i==ref||!a.valid[i])continue;
            double e=error(i,ref,a.dx[i],a.dy[i]);
            check(e<.5,label+" wrong correspondence on frame "+i+" by "+e+" px");
            check(engine.confidence[i]>0&&engine.inliers[i]>0,label+" missing local support");
            sum+=e;max=Math.max(max,e);count++;
            maxGain=Math.max(maxGain,Math.abs(engine.gain[i]/(light[ref]/light[i])-1));
        }
        check(a.used==count+1&&a.used>=Math.max(4,minimum),label+" accepted "+a.used);
        check(sum/count<.12,label+" mean displacement error too large");
        check(maxGain<.01,label+" relative exposure error "+maxGain);
        System.out.printf(Locale.US,"%s ref=%d matched=%d/%d mean=%.5f max=%.5f px gainError=%.5f conflicts=%d %s%n",
            label,ref,a.used,N,sum/count,max,maxGain,engine.conflicts,reasons);
    }
    public static void main(String[] args)throws Exception{
        check(PortableNativeShift.available(),"Build rawshift for this host and check java.library.path");
        NativeShiftCompareTest t=new NativeShiftCompareTest();
        t.run("central 1800x920",false,900,460,1,.002,0,0,0,15);
        t.run("low contrast",false,W,H,.10,.02,0,0,0,15);
        t.run("flicker +/-15%",false,W,H,1,.002,.15,0,0,15);
        t.run("repeated pattern",true,W,H,1,0,0,0,0,15);
        t.run("13px per frame",false,W,H,1,.002,0,13,0,15);
        t.run("flicker +/-20%",false,W,H,1,.002,.20,0,0,15);
        t.run("weak repeated pattern",true,W,H,.05,.02,0,0,0,13);
        t.run("central 1480x800",false,740,400,1,0,0,0,0,14);
        t.run("noise floor",false,W,H,.05,.02,0,0,0,0);
        t.run("roll +/-0.35deg",false,W,H,1,.002,0,0,.35,15);
        System.out.println("Native hybrid registration passed");
    }
}
