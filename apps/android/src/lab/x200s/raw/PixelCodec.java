package lab.x200s.raw;

import android.media.Image;
import java.nio.*;
import java.io.*;
import java.util.concurrent.*;

/** Two reusable output banks, 12 full-width tiles, no loss of upper bits. */
final class PixelCodec {
    static {System.loadLibrary("rawcodec");}
    static final int W=4096,H=3072,TILES=12,TILE_H=256;
    static final int ORIGINAL=0,PACK=1,JPEG=2;
    static final int PACKED=W*H*5/4;
    static final String[] LABELS={"原始 16 位","紧凑 10 位","无损 JPEG"};
    private static final ExecutorService pool=Executors.newFixedThreadPool(5);
    private static final ThreadLocal<ByteBuffer> check=new ThreadLocal<>();
    private static native int block(int mode,ByteBuffer in,int strideBytes,int tile,ByteBuffer out,ByteBuffer verification);
    private final ArrayBlockingQueue<Bank> free=new ArrayBlockingQueue<>(2);
    final int requested;
    PixelCodec(int requested){
        this.requested=requested;
        free.add(new Bank(requested));free.add(new Bank(requested));
    }
    static final class Bank{
        final ByteBuffer[] bodies=new ByteBuffer[TILES];
        final int[] offsets=new int[TILES],counts=new int[TILES];
        int actual,payload;
        long encodeNs;
        boolean checked;
        Throwable failed;
        Bank(int mode){
            if(mode>0)for(int i=0;i<TILES;i++)bodies[i]=ByteBuffer.allocateDirect(
                mode==PACK?PACKED/TILES:W*TILE_H*2+256);
        }
    }
    void release(Bank b){free.add(b);}
    Bank encode(Image raw,boolean verify)throws Exception{
        if(raw.getFormat()!=android.graphics.ImageFormat.RAW_SENSOR||raw.getWidth()!=W||raw.getHeight()!=H||
           ByteOrder.nativeOrder()!=ByteOrder.LITTLE_ENDIAN)throw new IOException("RAW 格式异常");
        Image.Plane input=raw.getPlanes()[0];
        int stride=input.getRowStride();
        ByteBuffer src=input.getBuffer().duplicate();
        if(input.getPixelStride()!=2||stride<2*W||src.limit()<(H-1)*stride+2*W)throw new IOException("RAW 行宽异常");
        Bank b=free.take();
        long start=System.nanoTime();
        try{
            b.checked=false;b.failed=null;b.actual=requested;b.payload=CinemaDng.PIXELS;
            if(requested>0){
                CountDownLatch latch=new CountDownLatch(TILES);
                for(int i=0;i<TILES;i++){
                    final int tile=i;
                    pool.execute(()->{
                        try{
                            ByteBuffer temp=null;
                            if(verify){
                                temp=check.get();
                                if(temp==null){temp=ByteBuffer.allocateDirect(W*TILE_H*2);check.set(temp);}
                            }
                            b.counts[tile]=block(requested,src,stride,tile,b.bodies[tile],temp);
                        }catch(Throwable e){b.failed=e;}
                        finally{latch.countDown();}
                    });
                }
                // Do not return our borrowed Image to the HAL while a worker can still read it.
                boolean interrupted=false;
                for(;;)try{latch.await();break;}catch(InterruptedException x){interrupted=true;}
                if(interrupted)throw new InterruptedException();
                if(b.failed!=null)throw new IOException("本地编码失败",b.failed);
                int bytes=0;
                for(int i=0;i<TILES;i++){
                    int n=b.counts[i];
                    if(n<0||n>b.bodies[i].capacity())throw new IOException("像素核验失败 ("+n+")");
                    if(n==0)b.actual=ORIGINAL;
                    b.offsets[i]=CinemaDng.HEADER+bytes;bytes+=n;
                    b.bodies[i].clear().limit(n);
                }
                if(b.actual>0){b.payload=bytes;b.checked=verify;}
            }
            b.encodeNs=System.nanoTime()-start;
            return b;
        }catch(Exception e){release(b);throw e;}
    }
}
