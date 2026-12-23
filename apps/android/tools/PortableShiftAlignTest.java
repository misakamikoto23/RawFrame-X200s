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
            WRONG_RANGE=7,ALL_CLIPPED=8,FAR=9,LOW=10,DRIFT=11,HDR_MIXED=12;
    private static void check(boolean ok,String why){
        if(!ok)throw new AssertionError(why);
    }
    private static Frame frame(int w,int h,int cfa,int i,double dx,double dy,int lane,int kind,int stops)throws IOException{
        ByteBuffer bytes=ByteBuffer.allocate(2*w*h).order(ByteOrder.LITTLE_ENDIAN);
        ShortBuffer p=bytes.asShortBuffer();
        double exposure=lane==0?1:Math.scalb(1.,lane==1?-stops:stops);
        if(kind==DRIFT&&i>0)exposure=i==6?1.7:i%2==0?1.30:.76;
        if(kind==HDR_MIXED&&i==8)exposure=1; // Dropped long exposure.
        int iso=kind==HDR_MIXED&&i==13?200*2:200;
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
                if(kind!=LOW&&k-dx<w*.18)v*=2.6; // Partly clipped on the long exposure.
                if(k>w*.68&&j<h*.39)v=.25+.15*Math.sin(i+k*.2+j*.14); // Moving subject.
                if(kind==LOW)v=.11+.018*(v-.26);
                if(kind==DRIFT&&i==10)v=.2; // Unrelated, textureless frame.
                if(kind==FLAT)v=.2;
                if(kind==ALL_CLIPPED)v+=.28;
                if(site==cfa)v*=.61;
                else if(site==(cfa^3))v*=.78;
                v=v*exposure+(kind==LOW?.00055:.01)*(random.nextFloat()-.5);
                p.put((short)Math.min(WHITE,Math.round(BLACK[site]+v*(WHITE-BLACK[site]))));
            }
        }
        return new Frame(bytes,BLACK,WHITE,i+1,Math.round(10_000_000*exposure*200/iso),iso);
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
                if(kind==FAR){
                    x[i]=Math.copySign(75+80*random.nextDouble(),x[i]);
                    y[i]=Math.copySign(75+80*random.nextDouble(),y[i]);
                }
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
            check(kind==NORMAL||kind>=FAR,"expected rejection, kind "+kind+", coverage="+m.coverage);
        }catch(IOException e){
            if(kind==NORMAL||kind>=FAR)throw e;
            check(e.getMessage().contains(kind==MISSING||kind==WRONG_RANGE||kind==ALL_CLIPPED?
                "曝光":kind==FLAT?"配准":"位移"),e.getMessage());
            return;
        }
        check(progress[0]==n,"callbacks");
        double avg=0,max=0;
        if(kind==DRIFT)check(!m.valid[6]&&!m.valid[10]&&m.used>=13&&"exposure".equals(m.reason[6]),
                "drift and textureless outliers");
        if(kind==HDR_MIXED)check(!m.valid[8]&&!m.valid[13]&&m.used>=43,"wrong HDR lane or ISO");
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
    // Rotation + focus breathing at roughly the same edge displacement as a
    // 4096x3072 burst at 0.03 degrees and 0.05% scale variation. The model
    // must agree at the corners too, not just admit more frames.
    private static void handheld(int w,int h)throws Exception{
        Frame[] frames=new Frame[16];
        double[] x=new double[16],y=new double[16],c=new double[16],s=new double[16];
        double cx=(w-1)*.5,cy=(h-1)*.5;
        for(int i=0;i<frames.length;i++){
            int phase=i*7%16;
            x[i]=12*(i%5)+.5*(phase%4);y[i]=6*(i%7)+.5*(phase/4);
            double angle=i==0?0:Math.toRadians(.03*4096/w)*(i%2==0?-1:1);
            double zoom=i==0?1:1+.0005*4096/w*(i%3==1?-1:1);
            c[i]=Math.cos(angle)*zoom;s[i]=Math.sin(angle)*zoom;
            ByteBuffer bytes=ByteBuffer.allocate(2*w*h).order(ByteOrder.LITTLE_ENDIAN);
            Random noise=new Random(3917+i);
            for(int j=0;j<h;j++)for(int k=0;k<w;k++){
                double u=k-cx-x[i],v=j-cy-y[i];
                double a=cx+(u*c[i]+v*s[i])/(zoom*zoom),b=cy+(v*c[i]-u*s[i])/(zoom*zoom);
                double value=.20+.065*Math.sin(.17*a+.16*b)+.04*Math.sin(.27*a-.25*b)
                        +.023*Math.sin(.08*a-.18*b)+.04*Math.sin(.33*b+.09*a)
                        +.013*Math.sin(.29*a+.53*b)+.008*Math.sin(.00073*a*b);
                int site=2*(j&1)+(k&1);
                if(site==0||site==3)value*=.65;
                value+=.008*(noise.nextFloat()-.5);
                bytes.putShort((short)Math.round(BLACK[site]+value*(WHITE-BLACK[site])));
            }
            bytes.flip();frames[i]=new Frame(bytes,BLACK,WHITE,i+1,10_000_000,200);
        }
        PortableShiftAlign a=new PortableShiftAlign(w,h,0,frames);
        a.run(()->{});
        check(a.reference==0&&a.used>=14,"handheld support");
        double max=0;
        for(int i=0;i<frames.length;i++)if(a.valid[i]){
            for(double u:new double[]{-cx,cx})for(double v:new double[]{-cy,cy}){
                double ex=a.dx[i]-x[i]+(a.xx[i]+1-c[i])*u+(a.xy[i]+s[i])*v;
                double ey=a.dy[i]-y[i]+(a.yx[i]-s[i])*u+(a.yy[i]+1-c[i])*v;
                max=Math.max(max,Math.hypot(ex,ey));
            }
        }
        System.out.printf(Locale.US,"Roll + breathing, %d/%d matched, maximum corner error %.4f px%n",
            a.used,frames.length,max);
        check(max<.25,"bad affine motion");
    }
    private static void firstOutlier(int n,boolean exposure)throws Exception{
        int w=328,h=242;
        Frame[] frames=new Frame[n];
        for(int i=0;i<n;i++)frames[i]=frame(w,h,0,i,.5*(i%4),.5*((i/4)%4),
                i==0&&exposure?1:n==48?i%3:0,i==0&&!exposure?FLAT:NORMAL,1);
        PortableShiftAlign a=new PortableShiftAlign(w,h,0,frames);
        a.run(()->{});
        check(a.reference!=0&&a.valid[a.reference]&&"reference".equals(a.reason[a.reference]),
            "unusable first frame chosen as anchor");
        check(n!=48||a.reference%3==0,"wrong HDR reference lane");
        check(!a.valid[0]&&a.used>=n-3,"should retain the rest of the burst");
        check(!exposure||"exposure".equals(a.reason[0]),"wrong cause of rejection");
        check(a.dx[a.reference]==0&&a.dy[a.reference]==0&&frames[a.reference].relative==1,
            "wrong reference normalization");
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
        test(960,760,16,0,FAR);
        test(328,242,16,2,LOW);
        test(328,242,16,3,DRIFT);
        test(328,242,48,1,HDR_MIXED,2);
        handheld(768,576);
        firstOutlier(16,false);
        firstOutlier(48,true);
        if(args.length>0&&"full".equals(args[0])){
            test(960,760,48,0,FAR,3);
            test(4032,3024,16,1,NORMAL);
        }
        System.out.println("Portable Shift registration passed");
    }
}
