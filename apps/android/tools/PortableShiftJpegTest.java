package lab.x200s.raw;

import java.nio.*;
import java.util.Arrays;
import lab.x200s.raw.PortableHdrMerge.Preview;

/** Host-side checks of Android YuvImage's exact input. No user media, image
 * decoders, or native library needed. Run with at least 128 MiB Java heap. */
public final class PortableShiftJpegTest {
    private static void check(boolean b,String msg){if(!b)throw new AssertionError(msg);}
    private static void compare(int baseline){
        Preview java=Preview.shift(410,306,baseline,128L<<20);
        Preview nativePath=Preview.shift(410,306,baseline,128L<<20);
        int w=java.width,h=java.height,unit=65536>>baseline;
        check(w==820&&h==612&&java.nv21.length==6*410*306,"dynamic output size");
        check(!java.complete()&&!nativePath.complete(),"untouched image");
        // Force a short final band and pass the native ByteBuffer at a nonzero
        // position in big-endian order. Input bytes are always little-endian.
        short[] samples=new short[w*3*16];
        ByteBuffer buf=ByteBuffer.allocateDirect(2*samples.length);
        for(int first=0;first<h;first+=16){
            int n=Math.min(16,h-first);
            for(int i=0;i<n*w;i++){
                int row=first+i/w;
                int value=((i+row)&1)==0?unit/4:unit;
                samples[3*i]=(short)value;samples[3*i+1]=(short)value;samples[3*i+2]=(short)value;
                if(i%w>=w/2)samples[3*i]=(short)65535;
            }
            java.add(first,n,samples);
            buf.clear();buf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(samples);
            buf.order(ByteOrder.BIG_ENDIAN);buf.limit(6*w*n);buf.position(7);
            nativePath.add(first,n,buf);
            check(buf.position()==7&&buf.limit()==6*w*n&&buf.order()==ByteOrder.BIG_ENDIAN,"buffer mutated");
            if(first+n<h)check(!java.complete()&&!nativePath.complete(),"partial output");
        }
        check(java.complete()&&nativePath.complete(),"finished stripes");
        check(Arrays.equals(java.nv21,nativePath.nv21),"native and Java RGB16 disagree");
        int dark=java.nv21[0]&255,light=java.nv21[1]&255;
        check(dark>150&&dark<160&&light>220&&light<235,"tone table baseline "+baseline);
        check((java.nv21[w]&255)==light&&(java.nv21[w+1]&255)==dark,"luma downsampled");
        check((java.nv21[w*h]&255)==128&&(java.nv21[w*h+1]&255)==128,"neutral chroma");
        check((java.nv21[w*h+w-2]&255)>128&&(java.nv21[w*h+w-1]&255)<128,"NV21 VU order");
        java.add(0,2,new short[2]);
        nativePath.add(1,2,buf);
        check(!java.complete()&&!nativePath.complete(),"malformed bands escaped");
    }
    private static void fullSize()throws Exception{
        int w=4096,h=3072;
        Preview jpeg=Preview.shift(w,h,3,256L<<20);
        check(jpeg!=null&&jpeg.width==8192&&jpeg.height==6144&&jpeg.nv21.length==72*1024*1024,"50 MP allocation");
        Thread[] pool=new Thread[3];
        for(int j=0;j<pool.length;j++){
            final int worker=j;
            pool[j]=new Thread(()->{
                short[] stripe=new short[3*jpeg.width*16];
                Arrays.fill(stripe,(short)(2048<<worker));
                for(int y=worker*16;y<jpeg.height;y+=pool.length*16)jpeg.add(y,16,stripe);
            });
            pool[j].start();
        }
        for(Thread t:pool)t.join();
        check(jpeg.complete(),"out-of-order strip gap");
        for(int y=0;y<jpeg.height;y++){
            int a=y*jpeg.width,ref=(y/16%3)*16*jpeg.width;
            check(jpeg.nv21[a]==jpeg.nv21[ref]&&jpeg.nv21[a+jpeg.width-1]==jpeg.nv21[ref],"luma seam");
            int vu=jpeg.width*jpeg.height+y/2*jpeg.width;
            check((jpeg.nv21[vu]&255)==128&&(jpeg.nv21[vu+jpeg.width-1]&255)==128,"chroma seam");
        }
    }
    public static void main(String[] args)throws Exception{
        check(Preview.shift(6500,4000,3,192L<<20)==null,"26 MP input must respect heap reserve");
        check(Preview.shift(4096,3072,5,95L<<20)==null,"low memory fallback");
        for(int baseline=3;baseline<=5;baseline++)compare(baseline);
        fullSize();
        System.out.println("Portable shift JPEG input passed: 8192x6144 NV21, RGB16 parity, 3 baselines, parallel stripes, memory checks");
    }
}
