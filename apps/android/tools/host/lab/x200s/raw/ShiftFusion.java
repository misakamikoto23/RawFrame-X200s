package lab.x200s.raw;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.CRC32;

/** Desktop JNI test. Compiled separately from the Android application. No image files. */
public final class ShiftFusion {
    private static native int bytes(int type);
    private static native boolean match(ByteBuffer ref,ByteBuffer img,ByteBuffer grids,
                                        int i,int cfa,ByteBuffer scratch,float[] stats,float[] metadata);
    private static native int stripe(ByteBuffer[] frames,ByteBuffer grids,float[] metadata,
            int cfa,int y0,int rows,byte[] out,ByteBuffer scratch,ByteBuffer linear,int extraStops);
    private static int stripe(ByteBuffer[] frames,ByteBuffer grids,float[] metadata,
            int cfa,int y0,int rows,byte[] out,ByteBuffer scratch,ByteBuffer linear){
        return stripe(frames,grids,metadata,cfa,y0,rows,out,scratch,linear,0);
    }
    private static final int W=4096,H=3072,STRIDE=W*2,Y=STRIDE*2*H,N=16,CFA=1;
    private static final int RAW=W*H*2,NV21=Y+Y/2,RGB=2*STRIDE*6;
    private static final float[] DX={0,.5f,-.5f,1,0,.5f,-.5f,1,0,.5f,-.5f,1,7.35f,-8.45f,3.15f};
    private static final float[] DY={0,0,0,0,.5f,.5f,.5f,.5f,-.5f,-.5f,-.5f,-.5f,-4.7f,6.25f,-9.45f};
    private static final byte MARK=(byte)0xa5;
    private static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);}
    private static final class Guarded {
        final int offset;
        final ByteBuffer storage,data;
        Guarded(int size,int offset){
            this.offset=offset;
            storage=ByteBuffer.allocateDirect(offset+size+47);
            for(int i=0;i<offset;i++)storage.put(i,MARK);
            for(int i=offset+size;i<storage.capacity();i++)storage.put(i,MARK);
            storage.position(offset).limit(offset+size);
            data=storage.slice().order(ByteOrder.nativeOrder());
            storage.clear();
        }
        void verify(){
            for(int i=0;i<offset;i++)check(storage.get(i)==MARK,"prefix guard");
            for(int i=offset+data.capacity();i<storage.capacity();i++)
                check(storage.get(i)==MARK,"suffix guard");
        }
    }
    private static long checksum(ByteBuffer b){
        CRC32 sum=new CRC32();sum.update(b.duplicate());return sum.getValue();
    }
    private static ByteBuffer shortByOne(ByteBuffer data){
        ByteBuffer b=data.duplicate();b.limit(data.capacity()-1);return b.slice();
    }
    private static float hash(int x,int y){
        int a=x*0x21ca17f5+y*0x3204a097;
        a=(a^(a>>>16))*0x7feb352d;a=(a^(a>>>15))*0x846ca68b;
        return ((a^(a>>>16))&65535)/32768f-1;
    }
    private static float texture(int x,int y,int scale){
        int i=x/scale,j=y/scale;
        float u=(x%scale)/(float)scale,v=(y%scale)/(float)scale;
        u=u*u*(3-2*u);v=v*v*(3-2*v);
        return ((1-u)*hash(i,j)+u*hash(i+1,j))*(1-v)+((1-u)*hash(i,j+1)+u*hash(i+1,j+1))*v;
    }
    /** A textured registration area, two constant calibration patches and a
     * vertical ramp. Positive dx means a sample moves right in the next frame. */
    private static void generate(ByteBuffer[] frames,float[] meta){
        int pitch=W+64;
        float[] field=new float[pitch*(H+64)];
        for(int y=0;y<H+64;y++)for(int x=0;x<pitch;x++)
            field[y*pitch+x]=.35f+.12f*texture(x,y,71)+.08f*texture(x,y,23)
                    +.075f*texture(x,y,7)+.045f*texture(x,y,3);
        for(int n=0;n<N;n++){
            int k=n*19;
            for(int p=0;p<4;p++){meta[k+p]=64+3*p;meta[k+p+5]=1;}
            meta[k+4]=1023;meta[k+9]=meta[k+13]=meta[k+17]=meta[k+18]=1;
            ShortBuffer pixels=frames[n].asShortBuffer();
            if(n==N-1){
                // Only uniform green signal, no features to register.
                while(pixels.hasRemaining())pixels.put((short)512);
                continue;
            }
            int ix=(int)Math.floor(-DX[n]),iy=(int)Math.floor(-DY[n]);
            float fx=-DX[n]-ix,fy=-DY[n]-iy;
            for(int y=0;y<H;y++){
                int base=(y+32+iy)*pitch+32+ix;
                for(int x=0;x<W;x++){
                    int site=2*(y&1)+(x&1),color=site^CFA;
                    float u=x-DX[n],value;
                    if(u>=3800)value=.12f+.52f*(y-DY[n])/(H-1);
                    else if(u>=3220&&u<3510)value=color==0?.36f:color==3?.12f:.22f;
                    else if(u>=2850&&u<3130)value=.18f;
                    else{
                        int a=base+x;
                        value=(field[a]*(1-fx)+field[a+1]*fx)*(1-fy)
                             +(field[a+pitch]*(1-fx)+field[a+pitch+1]*fx)*fy;
                    }
                    pixels.put((short)Math.round(meta[k+site]+value*(1023-meta[k+site])));
                }
            }
        }
    }
    private static double standard(double v){
        double x=1.5*v/(1+2*v/3);
        return 255*(1.09929682680944*Math.pow(x,.45)-.09929682680944);
    }
    private static void near(byte got,double expected,String message){
        if(Math.abs((got&255)-expected)>1.5)throw new AssertionError(message+" "+(got&255)+" vs "+expected);
    }
    private static void validate(byte[] out){
        double r=standard(.36),g=standard(.22),b=standard(.12),l=.299*r+.587*g+.114*b;
        for(int y=0;y<H;y++){
            int base=2*y*STRIDE,uv=Y+y*STRIDE;
            for(int j=0;j<2;j++)for(int i=0;i<2;i++){
                int a=base+j*STRIDE+i;
                near(out[a+6000],standard(.18),"neutral Y");
                near(out[a+6720],l,"patch Y");
                near(out[a+7950],standard(.12+.52*y/(H-1)),"ramp Y");
            }
            near(out[uv+6000],128,"neutral V");near(out[uv+6001],128,"neutral U");
            near(out[uv+6720],128+.7132668*(r-l),"patch V");
            near(out[uv+6721],128+.5643341*(b-l),"patch U");
        }
        for(int i=0;i<out.length;i++)if((out[i]&255)==255)
            throw new AssertionError("unwritten byte or clipped synthetic value at "+i);
    }
    private static void invalid(ByteBuffer[] f,ByteBuffer grid,float[] md,byte[] out,ByteBuffer a,ByteBuffer s,ByteBuffer rgb){
        ByteBuffer r=f[0],v=f[1];
        float[] stats=new float[5];
        ByteBuffer odd=ByteBuffer.allocateDirect(RAW+1);odd.position(1);
        check(!match(odd.slice(),v,grid,1,CFA,a,stats,md),"odd RAW pointer");
        check(!match(null,v,grid,1,CFA,a,stats,md),"missing RAW");
        check(!match(r,shortByOne(v),grid,1,CFA,a,stats,md),"short RAW");
        check(!match(r,v,grid,0,CFA,a,stats,md)&&!match(r,v,grid,N,CFA,a,stats,md),"frame index");
        check(!match(r,v,grid,1,4,a,stats,md),"match CFA");
        check(!match(r,v,grid,1,CFA,a,new float[4],md),"short stats");
        check(!match(r,v,shortByOne(grid),1,CFA,a,stats,md),"short grid");
        check(!match(r,v,grid,1,CFA,shortByOne(a),stats,md),"short align scratch");
        check(stripe(f,grid,md,CFA,0,1,new byte[1],s,rgb)<0,"short output");
        check(stripe(f,grid,new float[md.length-1],CFA,0,1,out,s,rgb)<0,"short metadata");
        check(stripe(f,grid,md,CFA,0,1,out,shortByOne(s),rgb)<0,"short merge scratch");
        check(stripe(f,shortByOne(grid),md,CFA,0,1,out,s,rgb)<0,"short merge grid");
        check(stripe(f,grid,md,-1,0,1,out,s,rgb)<0,"merge CFA");
        check(stripe(Arrays.copyOf(f,15),grid,md,CFA,0,1,out,s,rgb)<0,"short frame list");
        for(int[] pair:new int[][]{{0,0},{0,65},{-1,1},{H-1,2},{Integer.MAX_VALUE,1}})
            check(stripe(f,grid,md,CFA,pair[0],pair[1],out,s,rgb)<0,"stripe bounds");
        check(!match(r,v,grid,1,CFA,a,stats,null),"missing match metadata");
        check(!match(r,v,grid,1,CFA,a,stats,new float[md.length+1]),"partial match metadata");
        check(!match(r,v,grid,1,CFA,a,stats,new float[19*24]),"unsupported count");
        check(stripe(Arrays.copyOf(f,24),grid,new float[19*24],CFA,0,1,out,s,rgb)<0,"unsupported merge count");
        check(stripe(f,grid,md,CFA,0,1,out,s,null)<0,"missing RGB");
        check(stripe(f,grid,md,CFA,0,1,out,s,rgb,1)<0,"wrong DNG scale on non-HDR capture");
        check(stripe(f,grid,md,CFA,0,1,out,s,ByteBuffer.allocate(RGB))<0,"heap RGB");
        check(stripe(f,grid,md,CFA,0,1,out,s,odd.slice())<0,"unaligned RGB");
        check(stripe(f,grid,md,CFA,0,1,out,s,ByteBuffer.allocateDirect(RGB-1))<0,"short RGB");
        check(stripe(f,grid,md,CFA,H-64,64,out,s,shortByOne(rgb))<0,"short RGB max stripe");
        f[1]=null;check(stripe(f,grid,md,CFA,0,1,out,s,rgb)<0,"missing frame");
        f[1]=ByteBuffer.allocate(16);check(stripe(f,grid,md,CFA,0,1,out,s,rgb)<0,"heap frame");
        f[1]=shortByOne(v);check(stripe(f,grid,md,CFA,0,1,out,s,rgb)<0,"truncated frame");
        f[1]=v;
        float[] bad=md.clone();bad[4]=bad[0];
        check(stripe(f,grid,bad,CFA,0,1,out,s,rgb)<0,"invalid white");
        bad=md.clone();bad[9]=Float.NaN;
        check(stripe(f,grid,bad,CFA,0,1,out,s,rgb)<0,"invalid matrix");
        for(float scale:new float[]{.099f,10.001f,Float.NaN,Float.POSITIVE_INFINITY}){
            bad=md.clone();bad[18]=scale;
            check(stripe(f,grid,bad,CFA,0,1,out,s,rgb)<0,"invalid exposure scale");
        }
        for(byte b:out)if(b!=-1)throw new AssertionError("failed request changed output");
    }
    private static void sample(ByteBuffer rgb,int row,int x,int channel,double expected){
        int value=rgb.getShort(6*(row*STRIDE+x)+2*channel)&65535;
        if(Math.abs(value-expected*8192)>12)
            throw new AssertionError("linear "+row+","+x+","+channel+" "+value+" vs "+expected*8192);
    }
    private static void checkLinear(ByteBuffer rgb,int y,int rows,long[] checks,boolean compare){
        ByteBuffer pair=rgb.duplicate();
        for(int i=0;i<rows;i++){
            pair.limit((i+1)*RGB).position(i*RGB);
            long crc=checksum(pair);
            if(compare)check(checks[y+i]==crc,"linear partition or rejected frame at "+(y+i));
            else checks[y+i]=crc;
            for(int j=0;j<2;j++)for(int c=0;c<3;c++){
                sample(rgb,2*i+j,6000,c,.18);
                sample(rgb,2*i+j,6720,c,c==0?.36:c==1?.22:.12);
                sample(rgb,2*i+j,7950,c,.12+.52*(y+i)/(H-1));
            }
        }
    }
    // Dim the textured background for wider brackets so the longer frame
    // can still register. The last bright patch is visible only in the short frame.
    private static void expose(ByteBuffer dst,ByteBuffer src,float ratio,int factor){
        ShortBuffer raw=dst.asShortBuffer(),input=src.asShortBuffer();
        for(int y=0;y<H;y++)for(int x=0;x<W;x++){
            int black=64+3*(2*(y&1)+(x&1));
            float signal=(input.get()-black)*(2.f/factor);
            if(x>=3550&&x<3700)signal=.75f*factor*(1023-black);
            raw.put((short)Math.min(1023,black+Math.round(signal/ratio)));
        }
    }
    private static void extraCounts(ByteBuffer[] frames,float[] md,byte[] out,ByteBuffer a,ByteBuffer s){
        ByteBuffer[] bracket=new ByteBuffer[3];
        for(int i=0;i<3;i++)bracket[i]=ByteBuffer.allocateDirect(RAW).order(ByteOrder.nativeOrder());
        for(int variant:new int[]{32,64,1,2,3}){
            int count=variant<=3?48:variant;
            int factor=count==48?1<<variant:1;
            float[] ratio={1,factor,1.f/factor};
            if(count==48){
                expose(bracket[0],frames[0],1,factor);
                expose(bracket[1],frames[1],ratio[1],factor);
                expose(bracket[2],frames[6],ratio[2],factor);
            }
            Guarded grid=new Guarded(bytes(0),5);
            ByteBuffer g=grid.data;
            ByteBuffer[] many=new ByteBuffer[count];
            float[] levels=new float[count*19],stats=new float[5];
            for(int i=0;i<count;i++){
                many[i]=count==48?bracket[i%3]:frames[i%15];
                System.arraycopy(md,0,levels,i*19,19);
                if(count==48)levels[i*19+18]=ratio[i%3];
            }
            for(int i=1;i<count;i++){
                check(match(many[0],many[i],g,i,CFA,a,stats,levels)&&stats[4]==1,
                        count+" registration "+i+" "+Arrays.toString(stats));
            }
            check(!match(many[0],many[1],g,count,CFA,a,stats,levels),"index beyond burst");
            int y=1021,rows=7;
            Guarded linear=new Guarded(rows*RGB,18);
            ByteBuffer rgb=linear.data;
            check(stripe(many,g,levels,CFA,y,rows,out,s,shortByOne(rgb))<0,"short RGB burst");
            check(stripe(many,g,levels,CFA,H-rows+1,rows,out,s,rgb)<0,"burst end");
            int covered=stripe(many,g,levels,CFA,y,rows,out,s,rgb);
            check(covered>=0&&covered<=rows*W,"burst stripe");
            if(count!=48||variant==1)checkLinear(rgb,y,rows,new long[H],false);
            if(count==48){
                int extra=variant-1,units=8192>>extra;
                byte[] yPlane=Arrays.copyOfRange(out,y*2*STRIDE,(y+rows)*2*STRIDE);
                byte[] vuPlane=Arrays.copyOfRange(out,Y+y*STRIDE,Y+(y+rows)*STRIDE);
                for(int bad:new int[]{-1,3,Integer.MAX_VALUE})
                    check(stripe(many,g,levels,CFA,y,rows,out,s,rgb,bad)<0,"invalid headroom");
                check(stripe(many,g,levels,CFA,y,rows,out,s,rgb,extra)==covered,"wide HDR support");
                check(Arrays.equals(yPlane,Arrays.copyOfRange(out,y*2*STRIDE,(y+rows)*2*STRIDE))&&
                      Arrays.equals(vuPlane,Arrays.copyOfRange(out,Y+y*STRIDE,Y+(y+rows)*STRIDE)),
                      "linear scaling affected JPEG");
                int value=rgb.getShort(6*7250)&65535;
                System.out.println("HDR ±"+variant+" EV highlight code "+value+" (nominal white "+units+")");
                for(int i=0;i<2*rows;i++)for(int c=0;c<3;c++){
                    int code=rgb.getShort(6*(i*STRIDE+7250)+2*c)&65535;
                    check(Math.abs(code-.75*factor*units)<12,"clipped or mis-scaled HDR highlight");
                }
            }
            grid.verify();linear.verify();
            System.out.println(count+" frames, "+covered+" supported sites, RGB and bounds passed");
        }
    }
    public static void main(String[] args)throws Exception{
        System.load(args[0]);
        Guarded[] guards=new Guarded[N];
        ByteBuffer[] frames=new ByteBuffer[N];
        for(int i=0;i<N;i++){guards[i]=new Guarded(RAW,18);frames[i]=guards[i].data;}
        Guarded grid=new Guarded(bytes(0),37),align=new Guarded(bytes(1),19),merge=new Guarded(bytes(2),23);
        ByteBuffer g=grid.data,s=merge.data;
        float[] md=new float[19*N],stats=new float[5];
        generate(frames,md);
        long[] sums=new long[N];
        for(int i=0;i<N;i++){
            frames[i]=frames[i].asReadOnlyBuffer().order(ByteOrder.nativeOrder());
            sums[i]=checksum(frames[i]);
        }
        byte[] out=new byte[NV21];Arrays.fill(out,(byte)-1);
        Guarded[] linear={new Guarded(64*RGB,18),new Guarded(64*RGB,6),new Guarded(64*RGB,32)};
        ByteBuffer rgb=linear[0].data;
        long[] rowChecks=new long[H];
        invalid(frames,g,md,out,align.data,s,rgb);
        double maxError=0;
        for(int i=1;i<N-1;i++){
            check(match(frames[0],frames[i],g,i,CFA,align.data,stats,md),"match JNI");
            double error=Math.hypot(stats[0]-DX[i],stats[1]-DY[i]);
            check(stats[4]==1&&stats[3]>1000&&stats[2]>.3&&error<.2,
                    "registration "+i+" "+Arrays.toString(stats));
            maxError=Math.max(maxError,error);
        }
        // Reuse a previously valid slot. Stale registration must be cleared.
        check(match(frames[0],frames[1],g,15,CFA,align.data,stats,md)&&stats[4]==1,"pre-fill");
        check(match(frames[0],frames[15],g,15,CFA,align.data,stats,md)&&stats[4]==0
                &&stats[3]==0&&stats[2]==0,"flat frame not rejected");
        System.out.printf(Locale.ROOT,"14 shifts accepted, 1 rejected, max displacement error %.4f px%n",maxError);
        long gridSum=checksum(g),start=System.nanoTime();
        // Production uses up to three workers writing disjoint spans of one
        // Java array, each with its own scratch region. Shuffle the stripes.
        java.util.concurrent.atomic.AtomicInteger support=new java.util.concurrent.atomic.AtomicInteger();
        Guarded[] scratch={merge,new Guarded(bytes(2),17),new Guarded(bytes(2),32)};
        ExecutorService pool=Executors.newFixedThreadPool(scratch.length);
        Future<?>[] jobs=new Future<?>[scratch.length];
        try{
            for(int k=0;k<jobs.length;k++){
                final int slot=k;
                jobs[k]=pool.submit(()->{
                    for(int i=slot;i<48;i+=scratch.length){
                        int y=64*((17*i)%48);
                        int n=stripe(frames,g,md,CFA,y,64,out,scratch[slot].data,linear[slot].data);
                        checkLinear(linear[slot].data,y,64,rowChecks,false);
                        check(n>=0&&n<=64*W,"64-row stripe "+y);
                        support.addAndGet(n);
                    }
                });
            }
            for(Future<?> job:jobs)job.get();
        }finally{pool.shutdown();}
        for(Guarded block:scratch)block.verify();
        for(Guarded block:linear)block.verify();
        validate(out);
        double seconds=(System.nanoTime()-start)/1e9;
        // Repartition without a shared 64-row boundary. Changing only the
        // rejected image must also leave every output byte intact.
        byte[] copy=new byte[NV21];
        ByteBuffer rejected=frames[15];frames[15]=frames[7];
        int irregular=0;
        for(int y=0;y<H;){
            int rows=Math.min(y==H-1?1:H-1-y,61);
            int n=stripe(frames,g,md,CFA,y,rows,copy,s,rgb);
            checkLinear(rgb,y,rows,rowChecks,true);
            check(n>=0&&n<=rows*W,"irregular stripe "+y);
            irregular+=n;
            y+=rows;
        }
        check(irregular==support.get()&&irregular>0,"inconsistent coverage");
        System.out.println("Raw sites with coverage >= 0.5: "+irregular);
        frames[15]=rejected;
        check(Arrays.equals(out,copy),"stripes or rejected content influenced NV21");
        check(checksum(g)==gridSum,"merge altered grids");
        // Reference-only control. Check real multi-frame contribution, plus
        // byte-exact preservation outside one unaligned strip in both planes.
        ByteBuffer empty=ByteBuffer.allocateDirect(bytes(0));
        int y=57,rows=23;
        check(stripe(frames,empty,md,CFA,y,rows,copy,s,rgb)==0,"reference control");
        int changed=0;
        for(int i=0;i<NV21;i++)if(out[i]!=copy[i]){
            check((i>=2*y*STRIDE&&i<2*(y+rows)*STRIDE)||
                    (i>=Y+y*STRIDE&&i<Y+(y+rows)*STRIDE),"write outside stripe");
            changed++;
        }
        check(changed>1000,"all frames silently ignored");
        System.out.printf(Locale.ROOT,"RGB16: %,d bytes checked via %d row-pair CRCs%n",RGB*H,H);
        extraCounts(frames,md,copy,align.data,s);
        for(Guarded block:linear)block.verify();
        for(int i=0;i<N;i++){
            check(sums[i]==checksum(frames[i]),"input modified");guards[i].verify();
        }
        grid.verify();align.verify();merge.verify();
        System.out.printf(Locale.ROOT,
                "8192x6144 NV21: %,d bytes equal across partitions, %d control differences, %.2f s three-worker host pass%n",
                NV21,changed,seconds);
        System.out.printf(Locale.ROOT,
                "JNI guards passed. Direct input %d MiB, grid %d bytes, scratch %d / %d bytes, NV21 %d MiB%n",
                N*RAW/1048576,bytes(0),bytes(1),bytes(2),NV21/1048576);
    }
}
