package lab.x200s.raw;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static lab.x200s.raw.PortableHdrMerge.*;

/** Drizzle calibrated Bayer measurements onto a 2x grid in reference coordinates.
 * Integer translations alone are insufficient: PortableShiftAlign verifies actual
 * phase diversity before we start rendering. Stripe halos keep the spatial kernel
 * identical across worker boundaries. The RAW and output RGB16 are file-backed. */
final class PortableShiftMerge {
    final PortableShiftAlign align;
    final int[] accepted=new int[3];
    volatile String status="正在配准";
    private final int w,h,block,unit;
    private final Frame[] frames;
    private final boolean hdr;
    private final float[] wb,matrix;
    private final int[] color=new int[4];

    PortableShiftMerge(int w,int h,int cfa,Frame[] frames,float[] gains,float[] ccm)throws IOException{
        this(w,h,cfa,frames,gains,ccm,1);
    }
    PortableShiftMerge(int w,int h,int cfa,Frame[] frames,float[] gains,float[] ccm,int stops)throws IOException{
        if(w<32||h<32||((w|h)&1)!=0||w>32767||h>32767||(long)w*h>26_000_000L||cfa<0||cfa>3||
            frames==null||!ShiftBracket.valid(frames.length)||gains==null||gains.length!=4||ccm==null||ccm.length!=9)
            throw new IOException("超分输入无效");
        this.w=w;this.h=h;this.frames=frames.clone();
        hdr=frames.length==ShiftBracket.HDR;
        if(!hdr)stops=1;
        if(stops<1||stops>3)throw new IOException("HDR 包围范围无效");
        // Reserve an extra bit of linear highlight headroom for each wider
        // bracket. ShiftDng records the corresponding BaselineExposure.
        unit=65536>>(stops+2);
        wb=gains.clone();matrix=ccm.clone();
        for(float v:wb)if(!(v>0&&v<=64f))throw new IOException("超分白平衡无效");
        if(!RawColor.normalize(matrix))throw new IOException("超分颜色矩阵无效");
        for(int i=0;i<4;i++)color[i]=i==cfa?0:i==(cfa^3)?2:1;
        for(int i=0;i<frames.length;i++){
            Frame f=frames[i];
            if(f==null||f.pixels.remaining()!=(long)w*h||i>0&&f.stamp<=frames[i-1].stamp)
                throw new IOException("超分原片不完整或乱序");
        }
        block=Math.max(4,Math.min(24,(65536/w)&~3));
        align=new PortableShiftAlign(w,h,cfa,this.frames,stops);
    }

    private static float smooth(float v){
        return v<=0?0:v>=1?1:v*v*(3f-2f*v);
    }
    private short linear(float v){
        return (short)Math.max(0,Math.min(65535,(int)(unit*v+.5f)));
    }
    // A Bayer cell with base index -5..width+1 can touch the output
    // through a two-pixel filter halo. Include all four sites as a unit.
    private static int firstSite(int shift){return 2*Math.max(0,(-2-shift)>>2);}
    private static int endSite(int size,int count,int shift){
        return Math.min(size,2+2*((2*count+1-shift)>>2));
    }

    private final class Band {
        static final int PAD=7;
        // Sum and weight are interleaved for each camera channel.
        final int width=2*w,pitch=2*(width+2*PAD);
        final float[][] planes=new float[3][pitch*(2*block+2*PAD)];
        final float[][] line=new float[3][pitch];
        final float[] low=new float[(block+8)*w],high=new float[low.length];
        final float[] value=new float[4],signal=new float[4],clip=new float[4];
        final short[] cells=new short[2*w],rgb=new short[6*w*2*block];
        final ByteBuffer buffer=ByteBuffer.allocateDirect(2*rgb.length).order(ByteOrder.LITTLE_ENDIAN);
        final ShortBuffer words=buffer.asShortBuffer();
        final ShortBuffer[] src=new ShortBuffer[frames.length];
        Band(){
            for(int i=0;i<src.length;i++)if(align.valid[i])src[i]=frames[i].pixels.slice();
        }

        // Min/max at the same CFA site in a small reference neighbourhood. Leave
        // room for fine structures moving across a photosite, but reject a changed
        // object or light with one shared decision for the whole 2x2 colour cell.
        void reference(int first,int count){
            Frame f=frames[align.reference];
            ShortBuffer base=src[align.reference];
            for(int y=-4;y<count+4;y+=2){
                int row=Math.max(0,Math.min(h-2,first+y));
                int up=Math.max(0,row-2)*w,mid=row*w,down=Math.min(h-2,row+2)*w;
                for(int x=0;x<w;x+=2)for(int s=0;s<4;s++){
                    int a=x+(s&1)+(s>>1)*w,lo=65535,hi=0;
                    for(int d=x==0?0:-2;d<=(x==w-2?0:2);d+=2){
                        int u=base.get(up+a+d)&65535,v=base.get(mid+a+d)&65535,z=base.get(down+a+d)&65535;
                        lo=Math.min(lo,Math.min(u,Math.min(v,z)));
                        hi=Math.max(hi,Math.max(u,Math.max(v,z)));
                    }
                    int pos=(y+4)*w+2*x+s;
                    low[pos]=Math.max(0,(lo-f.black[s])*f.scale[s]);
                    high[pos]=Math.max(0,(hi-f.black[s])*f.scale[s]);
                }
            }
        }

        float trust(int p,float ceiling){
            float diff=0;
            for(int s=0;s<4;s++){
                float a=Math.min(value[s],ceiling),l=Math.min(low[p+s],ceiling),u=Math.min(high[p+s],ceiling);
                if(a<l)diff=Math.max(diff,(l-a)/(.024f+.22f*l));
                else if(a>u)diff=Math.max(diff,(a-u)/(.024f+.22f*a));
            }
            return 1f-smooth((diff-.4f)*1.5f);
        }
        void highlight(){
            // Only neutral near-clipped cells receive reconstruction. A saturated
            // red light with weak blue and green stays red.
            float peak=0,neutral=1f;
            for(int s=0;s<4;s++){
                clip[s]=smooth((signal[s]-.963f)/.035f);
                peak=Math.max(peak,value[s]);
            }
            for(int s=0;s<4;s++)
                neutral=Math.min(neutral,clip[s]+(1f-clip[s])*smooth((value[s]/peak-.65f)/.27f));
            for(int s=0;s<4;s++)value[s]+=neutral*clip[s]*(peak-value[s]);
        }
        void project(int i,int first,int count){
            Frame f=frames[i];
            float ratio=f.relative,ceiling=.965f*Math.min(1f,ratio);
            // The matcher maps reference -> source. Invert around the optical
            // centre before depositing the four photosites onto the 2x grid.
            // For a translation the old constant weights are still exact.
            float sx=.5f-2*align.dx[i],sy=.5f-2*align.dy[i];
            int ox=(int)Math.floor(sx),oy=(int)Math.floor(sy);
            float fx=sx-ox,fy=sy-oy;
            float xx=align.xx[i],xy=align.xy[i],yx=align.yx[i],yy=align.yy[i];
            boolean affine=xx!=0||xy!=0||yx!=0||yy!=0;
            double det=(1.+xx)*(1.+yy)-(double)xy*yx;
            float du=(float)(2*((1.+yy)/det-1)),dv=(float)(-2*xy/det);
            float eu=(float)(-2*yx/det),ev=(float)(2*((1.+xx)/det-1));
            float cx=.5f*(w-1)+align.dx[i],cy=.5f*(h-1)+align.dy[i];
            // Bound the shift variation across the sensor, then crop the
            // projected cells exactly. Stripe overlap is independent of tilt.
            float rx=.5f*(w-1)+Math.abs(align.dx[i]),ry=.5f*(h-1)+Math.abs(align.dy[i]);
            int mx=(int)Math.ceil(Math.abs(du)*rx+Math.abs(dv)*ry)+1;
            int my=(int)Math.ceil(Math.abs(eu)*rx+Math.abs(ev)*ry)+1;
            int x0=firstSite(ox+mx),x1=endSite(w,w,ox-mx);
            int y0=firstSite(oy-2*first+my),y1=endSite(h,count,oy-2*first-my);
            int lane=hdr?i%3:0;
            float a=(1f-fx)*(1f-fy),b=fx*(1f-fy),c=(1f-fx)*fy,d=fx*fy;
            for(int y=y0;y<y1;y+=2){
                src[i].position(y*w);src[i].get(cells);
                float tx=sx+dv*(y-cy),ty=sy+ev*(y-cy);
                for(int x=x0;x<x1;x+=2){
                    if(affine){
                        float u=tx+du*(x-cx),v=ty+eu*(x-cx);
                        ox=(int)Math.floor(u);oy=(int)Math.floor(v);
                        fx=u-ox;fy=v-oy;
                    }
                    int xTarget=2*x+ox,yTarget=2*(y-first)+oy;
                    if(xTarget< -6||xTarget>width+2||yTarget< -6||yTarget>2*count+2)continue;
                    int refRow=(((yTarget+1)>>2)+2)*2*w;
                    float peak=0;
                    for(int s=0;s<4;s++){
                        int raw=cells[x+(s&1)+(s>>1)*w]&65535;
                        float v=Math.max(0,(raw-f.black[s])*f.scale[s]);
                        signal[s]=v;peak=Math.max(peak,v);value[s]=v*ratio;
                    }
                    int ref=refRow+4*Math.max(0,Math.min(w/2-1,((xTarget+1)>>2)));
                    float confidence=i==align.reference?1f:trust(ref,ceiling);
                    if(confidence<=0)continue;
                    if(hdr){
                        // Inverse shot-noise variance in base exposure units. Suppress
                        // near-clipped normal and long lanes together across channels.
                        float taper=lane==1?0f:smooth((peak-.76f)/.20f);
                        // Retain a small positive base weight for holes, even
                        // where the -3 EV frame is rejected due to motion.
                        confidence*=((1f-taper)+(lane==0?.00001f:0f))/ratio;
                        if(confidence<=0)continue;
                    }
                    for(int s=0;s<4;s++)value[s]*=wb[s];
                    if(peak>.963f)highlight();
                    float nw=confidence*a,ne=confidence*b,sw=confidence*c,se=confidence*d;
                    int base=(PAD+yTarget)*pitch+2*(PAD+xTarget);
                    for(int s=0;s<4;s++){
                        float[] out=planes[color[s]];
                        float v=value[s];
                        int k=base+4*(s&1)+2*pitch*(s>>1);
                        if(affine){
                            // Keep each CFA site on its own lattice. The model's
                            // bounded slopes move a neighbour by at most one
                            // extra output bin, covered by the seven-bin halo.
                            float u=fx+(s&1)*du+(s>>1)*dv,vv=fy+(s&1)*eu+(s>>1)*ev;
                            if(u<0){k-=2;u++;}else if(u>=1){k+=2;u--;}
                            if(vv<0){k-=pitch;vv++;}else if(vv>=1){k+=pitch;vv--;}
                            float top=confidence*(1-vv),bottom=confidence*vv;
                            nw=top*(1-u);ne=top*u;sw=bottom*(1-u);se=bottom*u;
                        }
                        out[k]+=nw*v;out[k+1]+=nw;out[k+2]+=ne*v;out[k+3]+=ne;
                        k+=pitch;
                        out[k]+=sw*v;out[k+1]+=sw;out[k+2]+=se*v;out[k+3]+=se;
                    }
                }
            }
        }
        // Positive, normalized kernel. Measured samples dominate at occupied
        // sites. A broader binomial footprint supplies missing colours near
        // rejected motion, borders and sparse sub-pixel phases.
        void reconstruct(int y,int channel){
            float[] p=planes[channel],row=line[channel];
            int offset=(PAD+y)*pitch;
            for(int i=0;i<pitch;i++){
                int k=i+offset;
                row[i]=p[k-2*pitch]+4*p[k-pitch]+6*p[k]+4*p[k+pitch]+p[k+2*pitch];
            }
            for(int i=2*PAD;i<2*(width+PAD);i++){
                row[i-2*PAD]=row[i-4]+4*row[i-2]+6*row[i]+4*row[i+2]+row[i+4]+640*p[offset+i];
            }
        }
        void resolve(int y){
            for(int c=0;c<3;c++)reconstruct(y,c);
            float[] r=line[0],g=line[1],b=line[2];
            int at=y*3*width;
            for(int x=0;x<width;x++){
                int j=2*x;
                float red=r[j]/r[j+1],green=g[j]/g[j+1],blue=b[j]/b[j+1];
                for(int c=0;c<3;c++)rgb[at++]=linear(matrix[c]*red+matrix[c+3]*green+matrix[c+6]*blue);
            }
        }
        void stripe(int first,int count,ShiftDng dng,Preview preview)throws IOException{
            for(float[] p:planes)Arrays.fill(p,0);
            reference(first,count);
            for(int i=0;i<frames.length;i++)if(align.valid[i]){
                if(Thread.currentThread().isInterrupted())throw new IOException("超分已中止");
                project(i,first,count);
            }
            for(int y=0;y<2*count;y++)resolve(y);
            words.clear();words.put(rgb,0,count*width*6);
            dng.write(first*2,count*2,buffer);
            if(preview!=null)preview.add(first*2,count*2,rgb);
        }
    }

    // Truncating the temporary mmap files while a stripe is still active could
    // cause SIGBUS. Always join, including cancellation, allocation and I/O errors.
    void render(ShiftDng dng,Preview preview,Guard guard)throws IOException{
        align.run(()->{status=align.status;guard.check();});
        renderAligned(dng,preview,guard);
    }
    void renderAligned(ShiftDng dng,Preview preview,Guard guard)throws IOException{
        Arrays.fill(accepted,0);
        for(int i=0;i<frames.length;i++)if(align.valid[i])accepted[hdr?i%3:0]++;
        status="融合 0%";guard.check();
        Runtime runtime=Runtime.getRuntime();
        long spare=runtime.maxMemory()-(runtime.totalMemory()-runtime.freeMemory());
        long workerBytes=(2L*w+2*Band.PAD)*(2*block+2*Band.PAD)*24+100L*w*block+1_000_000L;
        int limit=(int)Math.max(1,Math.min(3,(spare-24_000_000L)/workerBytes));
        int workers=Math.min(limit,Math.min(runtime.availableProcessors(),(h+block-1)/block));
        AtomicInteger next=new AtomicInteger(),done=new AtomicInteger();
        AtomicReference<Throwable> failure=new AtomicReference<>();
        Thread[] pool=new Thread[workers];
        Runnable work=()->{
            try{
                Band band=new Band();
                while(failure.get()==null){
                    int y=next.getAndAdd(block);
                    if(y>=h)return;
                    int count=Math.min(h-y,block);
                    band.stripe(y,count,dng,preview);
                    done.addAndGet(count);
                }
            }catch(Throwable e){failure.compareAndSet(null,e);}
        };
        boolean interrupted=false;
        try{
            for(int i=0;i<workers;i++){
                pool[i]=new Thread(work,"Shift stripe "+i);pool[i].start();
            }
            while(done.get()<h&&failure.get()==null){
                for(Thread t:pool)if(t.isAlive()){t.join(180);break;}
                status="融合 "+(100*done.get()/h)+"%";guard.check();
            }
        }catch(InterruptedException e){
            interrupted=true;failure.compareAndSet(null,e);
        }finally{
            next.set(h);
            for(Thread t:pool)if(t!=null)while(t.isAlive())try{t.join();}
            catch(InterruptedException e){interrupted=true;}
            if(interrupted)Thread.currentThread().interrupt();
        }
        Throwable e=failure.get();
        if(e instanceof IOException)throw (IOException)e;
        if(e instanceof Error)throw (Error)e;
        if(e!=null||done.get()!=h||interrupted)throw new IOException("超分融合中止",e);
        status="融合 100%";guard.check();
    }
}
