package lab.x200s.raw;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** Scene-neutral trim for the current lens. Camera2 arrays here use physical
 * 2x2 site order (top-left, top-right, bottom-left, bottom-right). A known
 * gray reference can set the exposure scale. It cannot profile colors. */
final class RawColor {
    private RawColor() {}
    private static final int W=192,H=108, TW=16,TH=18;
    private static final int TILES=(W/TW)*(H/TH), SITES=TW*TH/4;
    private static final int LEFT=(3840-W)/2,TOP=(2160-H)/2;
    static final float GRAY=.18f;

    /** Rec.709 transfer and shoulder used by the dedicated native stills / Standard monitor. */
    static double standard709(double scene, boolean hdr) {
        if (scene <= 0) return 0;
        double x;
        if (hdr && scene > .5) x = 1 - .4375 / (1 + 27 * (scene - .5) / 14);
        else if (scene <= .75) x = 1.5 * scene / (1 + 2 * scene / 3);
        else x = 1 - .25 / (1 + 8 * (scene - .75) / 3);
        return x < .018053968510807 ? 4.5 * x : 1.09929682680944 * Math.pow(x, .45) - .09929682680944;
    }

    static final class Card {
        final float[] trim;
        final float green;
        Card(float[] trim,float green){this.trim=trim;this.green=green;}

        // With red and blue matched to green, both the camera CCM and gamut
        // transform preserve this scalar. This correction is independent of WB.
        float scale18(){
            float s=GRAY/green;
            if(!(s>=.25f&&s<=4f))
                throw new IllegalArgumentException("修正超出 ±2 EV，请核对 18% 灰卡和拍摄曝光");
            return s;
        }
    }

    private static boolean gainsValid(float[] wb,int cfa){
        if(cfa<0||cfa>3||wb==null||wb.length!=4)return false;
        for(float g:wb)if(!(g>0f&&g<=64f))return false;
        return true;
    }
    static boolean valid(float[] trim){
        return trim!=null&&trim.length==3&&trim[1]==1f&&
                trim[0]>=.5f&&trim[0]<=2f&&trim[2]>=.5f&&trim[2]<=2f;
    }

    /** Read a centered 5% x 5% patch of the UHD crop, before applying a
     * previous trim. The input position represents the first full-frame
     * pixel, and is never changed. Sample only at the user's request. */
    static Card sample(ByteBuffer raw,int stride,int cropX,int cropY,int cfa,
                       float[] black,int white,float[] wb){
        if(raw==null||cropX<0||cropY<0||((cropX|cropY|stride)&1)!=0||
                stride<2L*(cropX+3840L)||
                ((long)cropY+TOP+H-1)*stride+2L*(cropX+LEFT+W)>raw.remaining())
            throw new IllegalArgumentException("灰卡采样区域超出 RAW 画面");
        if(black==null||black.length!=4||white<=0||white>65535||!gainsValid(wb,cfa))
            throw new IllegalArgumentException("灰卡采样缺少有效的白平衡或黑白电平");
        double[] scale=new double[4];
        for(int s=0;s<4;s++){
            if(!(black[s]>=0&&black[s]<white))
                throw new IllegalArgumentException("灰卡采样缺少有效的黑白电平");
            scale[s]=1.0/(white-black[s]);
        }
        ByteBuffer b=raw.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        int start=b.position()+(cropY+TOP)*stride+(cropX+LEFT)*2;
        double[] red=new double[TILES],green=new double[TILES],blue=new double[TILES];
        double[] sums=new double[4],squares=new double[4];
        int clipped=0,dark=0,lowMeans=0,highMeans=0,good=0;
        for(int y=0;y<H;y+=TH)for(int x=0;x<W;x+=TW){
            Arrays.fill(sums,0);Arrays.fill(squares,0);
            for(int j=0;j<TH;j++){
                int p=start+(j+y)*stride+2*x;
                for(int i=0;i<TW;i++,p+=2){
                    int s=(j&1)*2+(i&1);
                    double z=((b.getShort(p)&65535)-black[s])*scale[s];
                    if(z>=.97)clipped++;
                    if(z<=.01)dark++;
                    sums[s]+=z;squares[s]+=z*z;
                }
            }
            boolean uniform=true;
            for(int s=0;s<4;s++){
                double mean=sums[s]/SITES;
                // Reject texture, very dim channels and patches at the shoulder.
                if(mean<.02){lowMeans++;uniform=false;}
                if(mean>.92){highMeans++;uniform=false;}
                if(squares[s]/SITES-mean*mean>.09*mean*mean)uniform=false;
                sums[s]=mean*wb[s];
            }
            if(!uniform)continue;
            double g1=sums[cfa^1],g2=sums[cfa^2],g=.5*(g1+g2);
            if(Math.abs(g1-g2)>.12*g)continue;
            red[good]=g/sums[cfa];
            blue[good]=g/sums[cfa^3];
            green[good++]=g;
        }
        // Robust medians tolerate individual hot pixels and small card defects.
        if(clipped>W*H/400||highMeans>TILES/4)throw new IllegalArgumentException("灰卡过亮，请降低曝光");
        if(dark>W*H/20||lowMeans>TILES/4)throw new IllegalArgumentException("灰卡过暗，请提高曝光");
        if(good*10<TILES*9)throw new IllegalArgumentException("请让均匀受光的中性灰卡覆盖取样区，避开阴影和反光");
        float r=median(red,good,.12),bGain=median(blue,good,.12);
        float measured=median(green,good,.2);
        float[] trim={r,1f,bGain};
        if(!valid(trim))throw new IllegalArgumentException("颜色偏差过大，请确认使用中性灰卡并等待白平衡稳定");
        return new Card(trim,measured);
    }
    private static float median(double[] a,int n,double tolerance){
        Arrays.sort(a,0,n);
        double m=(a[n/2]+a[(n-1)/2])*.5;
        if(a[n/10]<m*(1-tolerance)||a[n-1-n/10]>m*(1+tolerance))
            throw new IllegalArgumentException("灰卡亮度或颜色不均，请避开混合光和阴影");
        return (float)m;
    }
    /** Apply once per frame to the fresh, unmodified Camera2 gains. */
    static void apply(float[] wb,int cfa,float[] correction){
        if(correction==null)return;
        if(!gainsValid(wb,cfa)||!valid(correction))throw new IllegalArgumentException("无效的灰卡修正");
        wb[cfa]*=correction[0];wb[cfa^3]*=correction[2];
    }

    /** Camera2 sensor-to-linear-sRGB transform, column-major for GLES.
     * Normalizing output rows preserves the neutral axis after WB.
     * Leave the input intact on invalid metadata so the caller can retry
     * with the parent camera's matrix. No allocations in the frame path. */
    static boolean normalize(float[] m){
        if(m==null||m.length!=9)return false;
        for(int i=0;i<9;i++)if(!Float.isFinite(m[i]))return false;
        float a=m[0]+m[3]+m[6],b=m[1]+m[4]+m[7],c=m[2]+m[5]+m[8];
        if(!(a>=.5f&&a<=2f&&b>=.5f&&b<=2f&&c>=.5f&&c<=2f))return false;
        for(int i=0;i<9;i+=3){
            if(Math.abs(m[i])>4*a||Math.abs(m[i+1])>4*b||Math.abs(m[i+2])>4*c)return false;
        }
        float det=m[0]*(m[4]*m[8]-m[7]*m[5])-m[3]*(m[1]*m[8]-m[7]*m[2])
                +m[6]*(m[1]*m[5]-m[4]*m[2]);
        if(!(det>.001f*a*b*c))return false;
        for(int i=0;i<9;i+=3){m[i]/=a;m[i+1]/=b;m[i+2]/=c;}
        return true;
    }

    /** User Log EV is an independent control. Sampling the gray card never
     * incorporates this multiplier, even when the card is measured again. */
    static float effectiveScale(float cardScale,float manualEv){
        if(!(manualEv>=-3f&&manualEv<=3f))
            throw new IllegalArgumentException("Log 手动增益应在 ±3 EV 内");
        return manualEv==0f?cardScale:(float)(cardScale*Math.pow(2.,manualEv));
    }

    /** Compose the output transform once per frame, for both preview and
     * recording. In GLSL this matrix is applied after RAW highlight protection
     * and before the Log transfer. Do not scale sensor gains or clip levels. */
    static void linearTransform(double[] gamut,float[] camera,float scale,float[] out){
        for(int c=0;c<3;c++)for(int r=0;r<3;r++){
            double q=0;
            for(int k=0;k<3;k++)q+=gamut[3*r+k]*camera[c*3+k];
            out[3*c+r]=(float)(q*scale);
        }
    }
}
