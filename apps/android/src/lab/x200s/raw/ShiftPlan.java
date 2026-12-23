package lab.x200s.raw;

import java.io.*;
import java.nio.ByteBuffer;
import java.util.Arrays;

/** CPU-only decisions, independent of Android classes. */
final class ShiftPlan {
    // Compare contrast at same-color green neighbors, skipping saturation and the optical borders.
    // This score only chooses the anchor. It is not a measure of recovered resolution.
    static float detail(ByteBuffer raw,int w,int h,int cfa,float[] md){
        int green=cfa^1;
        double sum=0;
        int n=0;
        for(int y=96+green/2;y<h-96;y+=22){
            int start=96+(green&1)+(y/22%5)*2;
            for(int x=start;x<w-96;x+=26){
                int k=2*(y*w+x);
                int a=raw.getShort(k)&65535,b=raw.getShort(k+4)&65535,c=raw.getShort(k+w*4)&65535;
                if(a>=md[4]-1||b>=md[4]-1||c>=md[4]-1)continue;
                double dx=a-b,dy=a-c;
                sum+=Math.min(dx*dx+dy*dy,.09*md[4]*md[4]);n++;
            }
        }
        return n==0?0:(float)(sum/n);
    }
    static int reference(double[] exposures,float[] detail){
        double[] sorted=exposures.clone();Arrays.sort(sorted);
        double middle=sorted[sorted.length/2],best=-1;
        int ref=-1;
        for(int i=0;i<exposures.length;i++){
            double ratio=exposures[i]/middle;
            if(!(ratio>=.84&&ratio<=1.19)||!Double.isFinite(exposures[i]))continue;
            double score=(.001+detail[i])/(ratio*ratio)*(1-.003*Math.abs(i-(exposures.length-1)*.5));
            if(score>best){best=score;ref=i;}
        }
        if(ref<0)throw new IllegalArgumentException("缺少有效参考帧");
        return ref;
    }
    static boolean compatible(double ratio){return ratio>=.70710678&&ratio<=1.41421357;}
    static int source(int slot,int ref){return slot==0?ref:slot==ref?0:slot;}

    /** Add one TIFF orientation tag after the SOI, without rewriting the 50 MP image. */
    static final class OrientedJpeg extends OutputStream {
        final OutputStream out;
        private int seen;
        private final int orientation;
        OrientedJpeg(OutputStream out,int orientation){
            if(orientation!=1&&orientation!=3&&orientation!=6&&orientation!=8)throw new IllegalArgumentException();
            this.out=out;this.orientation=orientation;
        }
        @Override public void write(int b)throws IOException{
            if(seen<2){
                if((b&255)!=(seen==0?255:216))throw new IOException("JPEG 头异常");
                out.write(b);
                if(++seen==2)out.write(new byte[]{-1,-31,0,34,69,120,105,102,0,0,
                    73,73,42,0,8,0,0,0,1,0,18,1,3,0,1,0,0,0,(byte)orientation,0,0,0,0,0,0,0});
            }else out.write(b);
        }
        @Override public void write(byte[] data,int first,int length)throws IOException{
            while(length>0&&seen<2){write(data[first++]);length--;}
            if(length>0)out.write(data,first,length);
        }
        @Override public void flush()throws IOException{out.flush();}
    }
}
