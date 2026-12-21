package lab.x200s.raw;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.Locale;
import java.util.Random;
import lab.x200s.raw.PortableHdrMerge.Frame;

/** Host-only synthetic Bayer registration, no Android APIs or captured data. */
public final class PortableShiftAlignTest {
    private static final float[] BLACK={67,64,71,76};
    private static final int WHITE=4095;
    private static final int NORMAL=0,STATIC=1,INTEGER=2,X_ONLY=3,FLAT=4,MISSING=5,OUTLIER=6,
            WRONG_RANGE=7,ALL_CLIPPED=8;
    private static void check(boolean ok,String why){
        if(!ok)throw new AssertionError(why);
    }
    private static Frame frame(int w,int h,int cfa,int i,double dx,double dy,int lane,int kind,int stops)throws IOException{
        ByteBuffer bytes=ByteBuffer.allocate(2*w*h).order(ByteOrder.LITTLE_ENDIAN);
        ShortBuffer p=bytes.asShortBuffer();
        double exposure=lane==0?1:Math.scalb(1.,lane==1?-stops:stops);
        Random random=new Random(3024+i);
        double[] ax=new double[w],bx=new double[w],cx=new double[w],ex=new double[w];
        for(int j=0;j<w;j++){
            double x=j-dx;
            ax[j]=.058*Math.sin(x*.172)+.035*Math.cos(x*.297);
            bx[j]=.051*Math.cos(x*.091);
            cx[j]=.050*Math.sin(x*.715);
            ex[j]=.023*Math.cos(x*.031);
        }
        for(int j=0;j<h;j++){
            double y=j-dy;
            double a=.265+.052*Math.sin(y*.24)+.04*Math.cos(y*.091);
            double b=Math.cos(y*.469),c=Math.sin(y*.367),e=Math.cos(y*.032);
            for(int k=0;k<w;k++){
                int site=2*(j&1)+(k&1);
                double v=a+ax[k]+bx[k]*b+cx[k]*c+ex[k]*e;
                if(stops>1&&y>h*.48)v*=.26; // Texture in deep shade remains readable at +3 EV.
                if(k-dx<w*.18)v*=2.6; // Partly clipped on the long exposure.
                if(k>w*.68&&j<h*.39)v=.25+.15*Math.sin(i+k*.2+j*.14); // Moving subject.
                if(kind==FLAT)v=.2;
                if(kind==ALL_CLIPPED)v+=.28;
                if(site==cfa)v*=.61;
                else if(site==(cfa^3))v*=.78;
                v=v*exposure+.01*(random.nextFloat()-.5);
                p.put((short)Math.min(WHITE,Math.round(BLACK[site]+v*(WHITE-BLACK[site]))));
            }
        }
        return new Frame(bytes,BLACK,WHITE,i+1,Math.round(10_000_000*exposure),200);
    }

    private static void test(int w,int h,int n,int cfa,int kind)throws IOException{
        test(w,h,n,cfa,kind,1);
    }
    private static void test(int w,int h,int n,int cfa,int kind,int stops)throws IOException{
        Frame[] frames=new Frame[n];
        double[] x=new double[n],y=new double[n];
        Random random=new Random(413);
        int radius=Math.min(44,Math.min(w,h)/19);
        for(int i=0;i<n;i++){
            if(i!=0&&kind!=STATIC){
                x[i]=radius*(2*random.nextDouble()-1);
                y[i]=kind==X_ONLY?0:radius*(2*random.nextDouble()-1);
                if(kind==INTEGER){x[i]=Math.round(x[i]);y[i]=Math.round(y[i]);}
                if(kind==OUTLIER)x[i]=y[i]=i==1?.5:0;
            }
            int lane=n==48?i%3:0;
            if(kind==MISSING&&lane==2)lane=0;
            frames[i]=frame(w,h,cfa,i,x[i],y[i],lane,kind,kind==WRONG_RANGE?1:stops);
        }
        PortableShiftAlign m=stops==1?new PortableShiftAlign(w,h,cfa,frames):
                new PortableShiftAlign(w,h,cfa,frames,stops);
        int[] progress={0};
        long start=System.nanoTime();
        try{
            m.run(()->{progress[0]++;check(m.status.contains(progress[0]+" / "+n),"progress");});
            check(kind==NORMAL,"expected rejection, kind "+kind+", coverage="+m.coverage);
        }catch(IOException e){
            if(kind==NORMAL)throw e;
            check(e.getMessage().contains(kind==MISSING||kind==WRONG_RANGE||kind==ALL_CLIPPED?
                "曝光":kind==FLAT?"配准":"位移"),e.getMessage());
            return;
        }
        check(progress[0]==n,"callbacks");
        double avg=0,max=0;
        int[] lanes=new int[3];
        for(int i=0;i<n;i++)if(m.valid[i]){
            if(n==48){
                int lane=i%3;
                lanes[lane]++;
                double ratio=lane==0?1:Math.scalb(1.,lane==1?stops:-stops);
                check(Math.abs(frames[i].relative-ratio)<1e-6,"exposure normalization");
            }
            double d=Math.hypot(x[i]-m.dx[i],y[i]-m.dy[i]);
            avg+=d;max=Math.max(d,max);
            check(m.error[i]>=0&&m.error[i]<=1,"bounded error");
        }
        avg/=m.used;
        System.out.printf(Locale.US,"%dx%d CFA %d EV +/- %d, %d/%d matched, mean %.4f, max %.4f px, coverage %.3f in %.0f ms%n",
                w,h,cfa,n==48?stops:0,m.used,n,avg,max,m.coverage,(System.nanoTime()-start)/1e6);
        if(n==48)for(int lane:lanes)check(lane>=12,"insufficient registration in exposure lane");
        check(m.used>=n*.80&&avg<.08&&max<.25,"registration quality");
    }
    public static void main(String[] args)throws Exception{
        for(int cfa=0;cfa<4;cfa++)test(328,242,16,cfa,NORMAL);
        test(128,128,32,1,NORMAL);
        test(324,244,64,2,NORMAL);
        test(328,242,48,3,NORMAL);
        for(int kind=STATIC;kind<=OUTLIER;kind++)test(328,242,kind==MISSING?48:16,0,kind);
        test(328,242,48,1,STATIC);
        for(int stops=2;stops<=3;stops++){
            test(328,242,48,0,NORMAL,stops);
            test(328,242,48,1,STATIC,stops);
            test(328,242,48,3,WRONG_RANGE,stops);
        }
        test(328,242,48,1,ALL_CLIPPED,3);
        if(args.length>0&&"full".equals(args[0]))test(4032,3024,16,1,NORMAL);
        System.out.println("Portable Shift registration passed");
    }
}
