package lab.x200s.raw;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Random;

/** Desktop checks against synthetic Bayer patches. No device or footage. */
final class RawColorTest {
    private static final int X=128,Y=456,PAD=38,STRIDE=4096*2+64;
    private static final int LEFT=X+1824,TOP=Y+1026;
    private static final float[] BLACK={62.5f,72f,51.5f,64f};
    private static final ByteBuffer RAW=ByteBuffer.allocateDirect(PAD+STRIDE*(TOP+108));
    private static float[] gains(int cfa){
        float[] wb={1.01f,1.01f,.99f,.99f}; wb[cfa]=1.94f;wb[cfa^3]=2.25f;
        return wb;
    }
    private static void require(boolean ok){if(!ok)throw new AssertionError();}
    private static void close(double x,double target,double delta){
        if(!(Math.abs(x-target)<=delta))throw new AssertionError(x+" vs "+target);
    }
    private static void reject(Runnable r,String reason){
        try{r.run();throw new AssertionError("Failed to reject "+reason);}
        catch(IllegalArgumentException e){
            if(!e.getMessage().contains(reason))throw new AssertionError(e.getMessage()+" vs "+reason);
        }
    }
    private static final int STANDARD=0,BRIGHT=1,DARK=2,MIXED=3,RED=4,
            DETAIL=5,DISAGREE=6,SHADOW=7,HOT=8,UNSIGNED=9;
    private static void fill(int cfa,int white,int mode){
        // Distinct green gains, padded rows, physical-site black offsets,
        // slight illumination gradient, quantization and read noise.
        ByteBuffer b=RAW.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        Random random=new Random(895+cfa);
        float[] wb=gains(cfa);
        for(int y=0;y<108;y++)for(int x=0;x<192;x++){
            int s=(y&1)*2+(x&1);
            double scene=mode==UNSIGNED?.66:.18;
            scene*=1+.06*(x-96)/96.;
            double value=scene/wb[s];
            if(s==cfa)value/=.84;
            if(s==(cfa^3))value/=1.16;
            if(mode==BRIGHT&&s==(cfa^3))value=.99;
            if(mode==DARK&&s==cfa)value=.015;
            if(mode==MIXED&&x<96&&s==cfa)value*=1.7;
            if(mode==RED&&s==cfa)value*=2;
            if(mode==DETAIL&&(x&2)==0)value*=.22;
            if(mode==DISAGREE&&s==(cfa^2))value*=.56;
            if(mode==SHADOW&&x<96)value*=.48;
            int code=(int)Math.round(BLACK[s]+value*(white-BLACK[s])+random.nextGaussian()*1.6);
            if(mode==HOT&&x==10&&y==36)code=white;
            b.putShort(PAD+(TOP+y)*STRIDE+2*(LEFT+x),(short)code);
        }
    }
    private static float[] sample(int cfa,int mode){
        int white=mode==UNSIGNED?65535:1023;
        fill(cfa,white,mode);
        return RawColor.sample(RAW.asReadOnlyBuffer(),STRIDE,X,Y,cfa,BLACK,white,gains(cfa)).trim;
    }
    private static void card(){
        RAW.position(PAD);
        int limit=RAW.limit();
        float worst=0;
        for(int cfa=0;cfa<=3;cfa++){
            for(int mode:new int[]{STANDARD,HOT,UNSIGNED}){
                float[] tint=sample(cfa,mode);
                close(tint[0],.84,.003);close(tint[1],1,0);close(tint[2],1.16,.003);
                require(RawColor.valid(tint));
                worst=Math.max(worst,Math.max(Math.abs(tint[0]-.84f),Math.abs(tint[2]-1.16f)));
                float[] wb=gains(cfa),base=wb.clone();
                RawColor.apply(wb,cfa,null);require(Arrays.equals(wb,base));
                RawColor.apply(wb,cfa,tint);
                close(wb[cfa]/base[cfa],.84,.003);close(wb[cfa^3]/base[cfa^3],1.16,.003);
                require(wb[cfa^1]==base[cfa^1]&&wb[cfa^2]==base[cfa^2]);
                require(RAW.position()==PAD&&RAW.limit()==limit&&RAW.order()==ByteOrder.BIG_ENDIAN);
            }
        }
        System.out.println("All 4 CFA orders, padded 10/16-bit RAW and hot pixel OK, max trim error "+worst);
        reject(()->sample(3,BRIGHT),"过亮");reject(()->sample(0,DARK),"过暗");
        reject(()->sample(1,MIXED),"不均");reject(()->sample(0,RED),"偏差");
        reject(()->sample(1,DETAIL),"均匀");reject(()->sample(2,DISAGREE),"均匀");
        reject(()->sample(2,SHADOW),"不均");
        reject(()->RawColor.sample(RAW,STRIDE,X,Y+2,1,BLACK,1023,gains(1)),"超出");
        reject(()->RawColor.sample(RAW,STRIDE,X,Integer.MAX_VALUE-1,1,BLACK,1023,gains(1)),"超出");
        reject(()->RawColor.sample(RAW,STRIDE,X,Y,1,BLACK,50,gains(1)),"黑白");
        require(!RawColor.valid(null)&&!RawColor.valid(new float[]{1,1,Float.NaN}));
        require(!RawColor.valid(new float[]{1,1,Float.POSITIVE_INFINITY}));
        float[] wb=gains(0);
        reject(()->RawColor.apply(wb,0,new float[]{1.2f,1f,.4f}),"灰卡");
        require(Arrays.equals(wb,gains(0)));
        System.out.println("Bright/dark, mixed light, non-uniform card, bad gains and truncated data rejected");
    }
    private static void matrix(){
        // Column-major form of the main-camera matrix logged in the 4K30 test.
        float[] original={1.578125f,-.095703125f,.046875f,-.4453125f,1.2890625f,
                -.5761719f,-.1328125f,-.19335938f,1.5292969f};
        float[] biased=original.clone();
        for(int i=0;i<9;i++)biased[i]*=i%3==0?1.09f:i%3==1?.93f:1.02f;
        require(RawColor.normalize(biased));
        for(int i=0;i<9;i++)close(biased[i],original[i],.000001);
        for(int i=0;i<3;i++)close(biased[i]+biased[i+3]+biased[i+6],1,.000001);
        for(float[] invalid:new float[][]{
                {1,1,0,0,0,0,0,0,1},{1,0,0,0,0,0,0,0,1},
                {1,0,0,0,1,0,0,0,Float.NaN},{10,0,0,-9,1,0,0,0,1},
                {1,0,0,0,1,0,0,0,Float.POSITIVE_INFINITY}}){
            float[] saved=invalid.clone();
            require(!RawColor.normalize(invalid)&&Arrays.equals(saved,invalid));
        }
        System.out.println("Neutral-axis CCM normalization and rejection without partial writes OK");
    }
    private static final float[] I={1,0,0,0,1,0,0,0,1};
    private static void lock(){
        RAW.position(PAD);
        int cfa=1;
        RawBalance bal=new RawBalance();
        float[] auto=gains(cfa),ccm=I.clone();
        require(!bal.locked()&&!bal.waiting()&&bal.result()==null);
        fill(cfa,1023,STANDARD);
        bal.request();require(bal.waiting());bal.cancel();
        bal.sample(RAW,STRIDE,X,Y,cfa,BLACK,1023,auto,ccm);
        require(!bal.locked()&&!bal.waiting()&&bal.result()==null);
        bal.request();
        bal.sample(RAW,STRIDE,X,Y,cfa,BLACK,1023,auto,ccm);
        require(bal.locked()&&!bal.waiting()&&bal.result().contains("锁定")&&bal.result()==null);
        require(Arrays.equals(auto,gains(cfa))&&Arrays.equals(ccm,I));
        RawBalance.Lock first=bal.get(cfa);
        require(first!=null&&bal.get(cfa^1)==null);
        float[] locked=new float[4],matrix=new float[9];
        first.copyTo(locked,matrix);
        close(locked[cfa]/auto[cfa],.84,.003);close(locked[cfa^3]/auto[cfa^3],1.16,.003);
        require(Arrays.equals(matrix,I));
        // Subsequent Camera2 results reuse these arrays and may change both
        // AWB and CCM. Mutating a destination must not mutate the lock.
        auto[cfa]*=1.12f;auto[cfa^3]*=.89f;ccm[0]=1.15f;ccm[3]=-.15f;
        bal.sample(RAW,STRIDE,X,Y,cfa,BLACK,1023,auto,ccm);
        float[] copied=new float[4];
        Arrays.fill(matrix,0);first.copyTo(copied,matrix);
        require(Arrays.equals(copied,locked)&&Arrays.equals(matrix,I)&&first==bal.get(cfa));
        // Retrying with a clipped card, or cancelling before the next frame,
        // must preserve the previous good lock and never leak a stale notice.
        bal.request();fill(cfa,1023,BRIGHT);
        bal.sample(RAW,STRIDE,X,Y,cfa,BLACK,1023,auto,ccm);
        require(!bal.waiting()&&first==bal.get(cfa)&&bal.result().contains("过亮")&&bal.result()==null);
        bal.request();bal.cancel();
        bal.sample(RAW,STRIDE,X,Y,cfa,BLACK,1023,auto,ccm);
        require(first==bal.get(cfa)&&!bal.waiting()&&bal.result()==null);
        // With a fixed card and unchanged green gains, different red/blue AWB
        // values must converge to the same physical gains without stacking.
        fill(cfa,1023,STANDARD);
        for(int j=0;j<3;j++){
            bal.request();require(bal.result()==null);
            bal.sample(RAW,STRIDE,X,Y,cfa,BLACK,1023,auto,ccm);
            require(bal.get(cfa)!=first&&bal.locked()&&!bal.waiting());
            bal.get(cfa).copyTo(copied,matrix);
            require(Arrays.equals(matrix,ccm));
            for(int k=0;k<4;k++)close(copied[k],locked[k],.000001);
        }
        bal.trim=I.clone();
        bal.request();bal.clear();
        bal.sample(RAW,STRIDE,X,Y,cfa,BLACK,1023,auto,ccm);
        require(!bal.locked()&&!bal.waiting()&&bal.get(cfa)==null&&bal.result()==null);
        require(Arrays.equals(bal.trim,I));
        System.out.println("WB/CCM freeze, lock isolation, retries, cancellation and reset OK");
    }
    private static void imported(){
        float[] t=RawBalance.parse("1.125 -0.125 0\n0.05 0.9 0.05\n-0.025 0 1.025\n");
        float[] other=RawBalance.parse("1.125,-0.125，0；0.05 0.9 0.05; -0.025 0 1.025");
        require(Arrays.equals(t,other));
        float[] adjusted=RawBalance.parse("1.002 0 0 0 0.999 0 0 0 1");
        require(Arrays.equals(adjusted,I));
        reject(()->RawBalance.parse("1 0 0 0 1 0 0 0"),"9");
        reject(()->RawBalance.parse("1 0 0 0 x 0 0 0 1"),"小数");
        reject(()->RawBalance.parse("1 0 0 0 NaN 0 0 0 1"),"幅度");
        reject(()->RawBalance.parse("1.51 -0.5 -0.01 0 1 0 0 0 1"),"幅度");
        reject(()->RawBalance.parse("1.01 0 0 0 1 0 0 0 1"),"每行");
        reject(()->RawBalance.parse(".5 .5 0 .5 .5 0 0 0 1"),"退化");
        reject(()->RawBalance.parse("1.5 -.25 -.25 -.25 1.5 -.25 -.25 -.25 1.5"),"退化");
        // A non-symmetric, non-commuting matrix catches both transposition
        // and composing in reverse order. Camera matrices are column-major.
        float[] camera={1.3f,-.1f,.05f, -.1f,1.25f,-.15f, -.2f,-.15f,1.1f};
        float[] sensor={.08f,.42f,.23f};
        float[] measured=new float[3];
        for(int r=0;r<3;r++)
            for(int c=0;c<3;c++)measured[r]+=camera[r+3*c]*sensor[c];
        RawBalance.combine(t,camera);require(Arrays.equals(t,other));
        for(int r=0;r<3;r++){
            float expected=0,actual=0;
            for(int c=0;c<3;c++){
                expected+=t[3*r+c]*measured[c];
                actual+=camera[r+c*3]*sensor[c];
            }
            close(actual,expected,.000001);
            close(camera[r]+camera[r+3]+camera[r+6],1,.000001);
        }
        System.out.println("Row-major CCM import, guardrails and composition order OK");
    }
    private static void exposure(){
        // Flat, quantized Bayer field. White minus black = 1000 DN per site.
        float[] black={23,23,23,23};
        float[] unity={1,1,1,1};
        double[] gamut={.63,.33,.04, .07,.92,.01, .016,.088,.896};
        float[] ccm={1.3f,-.1f,.05f, -.1f,1.25f,-.15f, -.2f,-.15f,1.1f};
        ByteBuffer pixels=RAW.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        RawBalance bal=new RawBalance();
        for(int code:new int[]{45,90,180,360,720}){
            for(int y=0;y<108;y++)for(int x=0;x<192;x++)
                pixels.putShort(PAD+(TOP+y)*STRIDE+2*(LEFT+x),(short)(23+code));
            for(int cfa=0;cfa<4;cfa++){
                bal.request(true);
                bal.sample(RAW,STRIDE,X,Y,cfa,black,1023,unity,ccm);
                require(bal.locked()&&bal.exposureLocked()&&bal.result().contains("EV"));
                RawBalance.Lock lock=bal.get(cfa);
                close(lock.green,code/1000.,1e-7);
                close(lock.inputScale,180./code,1e-7);
                close(bal.exposureEv(),Math.log(180./code)/Math.log(2),1e-6);
                float[] wb=new float[4],stored=new float[9],matrix=new float[9];
                lock.copyTo(wb,stored);
                require(Arrays.equals(wb,unity)&&Arrays.equals(stored,ccm));
                RawColor.linearTransform(gamut,stored,lock.inputScale,matrix);
                for(int r=0;r<3;r++){
                    double linear=lock.green*(matrix[r]+matrix[r+3]+matrix[r+6]);
                    close(linear,.18,1e-6);
                    close(64+120*Math.log1p(linear/.03)/Math.log(2),400.88259,.001);
                    close(420+261.5*Math.log10((linear+.01)/.19),420,.001);
                }
                for(float ev:new float[]{-3,-1,-.5f,0,.5f,1,3}){
                    float scale=RawColor.effectiveScale(lock.inputScale,ev);
                    RawColor.linearTransform(gamut,stored,scale,matrix);
                    for(int r=0;r<3;r++){
                        double linear=lock.green*(matrix[r]+matrix[r+3]+matrix[r+6]);
                        close(linear,.18*Math.pow(2,ev),1e-6);
                    }
                    close(lock.inputScale,180./code,1e-7);
                    require(Arrays.equals(wb,unity)&&Arrays.equals(stored,ccm));
                }
            }
        }
        close(RawColor.effectiveScale(1,3),8,0);
        close(RawColor.effectiveScale(2,-1),1,0);
        reject(()->RawColor.effectiveScale(1,Float.NaN),"±3");
        reject(()->RawColor.effectiveScale(1,3.01f),"±3");
        RawBalance.Lock valid=bal.get(3);
        for(int code:new int[]{40,750}){
            for(int y=0;y<108;y++)for(int x=0;x<192;x++)
                pixels.putShort(PAD+(TOP+y)*STRIDE+2*(LEFT+x),(short)(23+code));
            bal.request(true);
            bal.sample(RAW,STRIDE,X,Y,3,black,1023,unity,ccm);
            require(bal.result().contains("±2")&&bal.get(3)==valid&&bal.exposureLocked());
        }
        bal.request(true);bal.cancel();
        require(bal.get(3)==valid&&!bal.waiting());
        // WB only may still use a sound neutral patch outside the EV range.
        bal.request(false);
        bal.sample(RAW,STRIDE,X,Y,3,black,1023,unity,ccm);
        require(bal.locked()&&!bal.exposureLocked()&&bal.exposureEv()==0f&&bal.get(3).inputScale==1f);
        // Both green positions have independent gains, black levels and noise.
        for(int cfa=0;cfa<4;cfa++){
            fill(cfa,1023,STANDARD);
            float[] wb=gains(cfa);
            for(int i=0;i<4;i++)wb[i]*=.5f;
            bal.request(true);
            bal.sample(RAW,STRIDE,X,Y,cfa,BLACK,1023,wb,ccm);
            require(bal.exposureLocked());
            close(bal.get(cfa).green,.09,.001);
            close(bal.exposureEv(),1,.01);
            RawBalance.Lock shot=bal.get(cfa);
            for(int mode:new int[]{BRIGHT,DARK,SHADOW,DISAGREE}){
                fill(cfa,1023,mode);bal.request(true);
                bal.sample(RAW,STRIDE,X,Y,cfa,BLACK,1023,wb,ccm);
                require(shot==bal.get(cfa)&&bal.result()!=null);
            }
            bal.removeExposure();
            require(!bal.exposureLocked()&&bal.locked()&&bal.exposureEv()==0&&bal.get(cfa).inputScale==1f);
            bal.clear();
            require(!bal.exposureLocked()&&bal.exposureEv()==0&&bal.get(cfa)==null);
            close(shot.inputScale,2,.02);
        }
        System.out.println("18% gray +/-2 EV x manual +/-3 EV, all CFA layouts, WB-only, retries and reset OK");
    }
    public static void main(String[] args){card();matrix();lock();imported();exposure();}
}
