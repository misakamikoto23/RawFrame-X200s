package lab.x200s.raw;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static lab.x200s.raw.PortableHdrMerge.*;

/** Dynamic Bayer alignment and linear fusion. No model/codec whitelist.
 * The sparse matcher independently checks aliases and offers large-shift
 * candidates. Only validated dense grids enter the native reconstruction. */
final class PortableNativeShift {
    static final class Unavailable extends IOException {
        Unavailable(String message){super(message);}
    }
    private static native int bytes(int kind,int w,int h,int count);
    private static native boolean find(ByteBuffer ref,ByteBuffer src,int w,int h,int cfa,int slot,
        ByteBuffer grids,ByteBuffer scratch,float[] metadata,float[] stats,float[] seed);
    private static native int stripe(ByteBuffer[] planes,ByteBuffer grids,float[] md,int w,int h,
        int cfa,int y,int rows,ByteBuffer scratch,ByteBuffer out,int extraStops);
    private static final boolean loaded=load();
    private static boolean load(){
        try{
            System.loadLibrary("rawshift");
            return bytes(0,4096,3072,16)>0;
        }catch(LinkageError|SecurityException e){return false;}
    }
    static boolean available(){return loaded;}
    static boolean supports(int w,int h,int count){
        return loaded&&bytes(0,w,h,count)>0;
    }
    private final int w,h,cfa,n,stops;
    private final ByteBuffer[] planes;
    private final float[] md;
    private final ByteBuffer grids;
    final PortableShiftAlign align;
    final int[] inliers;
    final float[] confidence,gain;
    final String[] check;
    int denseOnly,seeded,conflicts;
    volatile String status="准备原生配准";
    private boolean ready;
    int support;
    static float[] calibration(Frame f,float[] wb,float[] matrix)throws IOException{
        float[] light=new float[19];
        System.arraycopy(f.black,0,light,0,4);light[4]=f.white;
        for(int j=0;j<4;j++){
            if(!(wb[j]>0&&wb[j]<=64))throw new IOException("白平衡数值无效");
            light[5+j]=wb[j];
        }
        float[] m=matrix.clone();
        if(!RawColor.normalize(m))throw new IOException("颜色矩阵无效");
        // Android PortableColor uses column major, the native fusion kernels use rows.
        for(int j=0;j<9;j++)light[9+j]=m[(j%3)*3+j/3];
        light[18]=1;
        return light;
    }
    private static ByteBuffer alloc(int size)throws Unavailable{
        if(size<=0)throw new Unavailable("当前尺寸没有原生缓冲区");
        return ByteBuffer.allocateDirect(size).order(ByteOrder.LITTLE_ENDIAN);
    }
    PortableNativeShift(int width,int height,int phase,Frame[] frames,float[][] levels,int bracket)throws IOException{
        w=width;h=height;cfa=phase;n=frames.length;
        if(!supports(w,h,n)||phase<0||phase>3||levels==null||levels.length!=n)
            throw new Unavailable("当前 RAW 规格无法使用原生库");
        stops=n==ShiftBracket.HDR?bracket:1;
        float[] scores=new float[n];
        double[] exposures=new double[n];
        for(int i=0;i<n;i++){
            Frame f=frames[i];
            if(f==null||!f.plane.isDirect()||f.plane.remaining()!=2*w*h||
                    levels[i]==null||levels[i].length!=19)throw new Unavailable("原生 RAW 数据不完整");
            exposures[i]=f.time*(double)f.iso;
            if(n!=ShiftBracket.HDR||i%3==0)scores[i]=ShiftPlan.detail(f.plane,w,h,cfa,levels[i]);
        }
        int ref=n==ShiftBracket.HDR?ShiftBracket.reference(exposures,scores):ShiftPlan.reference(exposures,scores);
        align=new PortableShiftAlign(w,h,cfa,frames,stops,ref);
        planes=new ByteBuffer[n];md=new float[19*n];
        grids=alloc(bytes(0,w,h,n));
        confidence=new float[n];inliers=new int[n];gain=new float[n];check=new String[n];
        for(int slot=0;slot<n;slot++){
            int i=ShiftPlan.source(slot,ref);
            System.arraycopy(levels[i],0,md,slot*19,19);
            md[slot*19+18]=gain[i]=(float)(exposures[ref]/exposures[i]);
            planes[slot]=frames[i].plane;
        }
        confidence[ref]=1;
    }
    void register(Guard guard)throws IOException{
        if(ready)throw new IOException("配准已完成");
        align.estimate(()->{status="C++ · 广域复核 "+align.status;guard.check();});
        boolean javaOK=true;
        try{align.verify();}catch(IOException rejected){javaOK=false;}
        float[] r=new float[6],seed=new float[6];
        ByteBuffer work=alloc(bytes(1,w,h,n));
        final int ref=align.reference;
        check[ref]="reference";
        for(int slot=1;slot<n;slot++){
            status="原生局部配准 "+(slot+1)+" / "+n;guard.check();
            int i=ShiftPlan.source(slot,ref);
            check[i]=align.reason[i];
            if("exposure".equals(check[i])){
                planes[slot]=null;continue;
            }
            boolean coarse=align.valid[i];
            if(!find(planes[0],planes[slot],w,h,cfa,slot,grids,work,md,r,null))
                throw new Unavailable("原生配准缓冲区异常");
            boolean ok=r[4]>0;
            boolean disagree=coarse&&ok&&(Math.abs(align.dx[i]-r[0])>1f||Math.abs(align.dy[i]-r[1])>1f);
            if(disagree)conflicts++;
            boolean retried=coarse&&(!ok||disagree);
            if(retried){
                // A second independently justified motion must also survive
                // the full native local support and correlation tests.
                seed[0]=align.dx[i];seed[1]=align.dy[i];seed[2]=align.xx[i];seed[3]=align.xy[i];
                seed[4]=align.yx[i];seed[5]=align.yy[i];
                if(!find(planes[0],planes[slot],w,h,cfa,slot,grids,work,md,r,seed))
                    throw new Unavailable("原生扩展搜索缓冲区异常");
                ok=r[4]>0&&Math.abs(seed[0]-r[0])<=1f&&Math.abs(seed[1]-r[1])<=1f;
            }
            if(!coarse&&"ambiguous".equals(check[i]))ok=false;
            align.valid[i]=ok;
            if(!ok){
                planes[slot]=null;
                if(disagree)align.reason[i]="ambiguous";
                else if(coarse||"consensus".equals(check[i]))align.reason[i]="local";
                continue;
            }
            if(retried)seeded++;
            else if(!coarse)denseOnly++;
            if(!Float.isFinite(r[0])||!Float.isFinite(r[1])||!(r[2]>0&&r[2]<=1)||
                    !(r[5]>=.1f&&r[5]<=10f))throw new Unavailable("原生局部数据无效");
            align.reason[i]=retried?"seeded":"dense";
            align.dx[i]=r[0];align.dy[i]=r[1];align.error[i]=Float.NaN;
            confidence[i]=r[2];inliers[i]=(int)r[3];
            md[slot*19+18]=gain[i]=r[5];
        }
        // A periodic texture can yield a convincing match one period away.
        // Drop only isolated weak results without an independent sparse match.
        boolean[] outliers=isolated(align.valid,align.dx,align.dy,confidence,check,ref);
        for(int i=0;i<n;i++)if(outliers[i]){
            align.valid[i]=false;align.reason[i]="outlier";denseOnly--;
            planes[ShiftPlan.source(i,ref)]=null;
        }
        try{align.verify();}
        catch(IOException quality){
            if(javaOK)throw new Unavailable("局部支持不足，广域配准可用");
            throw quality;
        }
        ready=true;
    }
    static boolean[] isolated(boolean[] valid,float[] x,float[] y,float[] q,String[] sparse,int ref){
        int n=valid.length,count=0;
        boolean[] rejected=new boolean[n];
        double[] nearest=new double[n],distances=new double[n];
        for(int i=0;i<n;i++)if(valid[i]){
            double best=Double.POSITIVE_INFINITY;
            for(int j=0;j<n;j++)if(i!=j&&valid[j])best=Math.min(best,Math.hypot(x[i]-x[j],y[i]-y[j]));
            distances[count++]=nearest[i]=best;
        }
        if(count<6)return rejected;
        Arrays.sort(distances,0,count);
        double median=distances[count/2];
        for(int i=0;i<count;i++)distances[i]=Math.abs(distances[i]-median);
        Arrays.sort(distances,0,count);
        double limit=Math.max(12,Math.max(4*median,median+6*distances[count/2]));
        for(int i=0;i<n;i++)rejected[i]=valid[i]&&i!=ref&&q[i]<.45f&&
            !"accepted".equals(sparse[i])&&nearest[i]>limit;
        return rejected;
    }
    double supportPercent(){return support*100.0/(w*h);}

    void render(ShiftDng dng,Preview preview,Guard guard)throws IOException{
        if(!ready)throw new IOException("局部配准未通过");
        final int rows=Math.min(64,Math.max(4,(262144/w)&~3));
        final int rgbBytes=24*w*rows;
        final int scratchBytes=bytes(2,w,h,n);
        Runtime vm=Runtime.getRuntime();
        long spare=vm.maxMemory()-vm.totalMemory()+vm.freeMemory();
        int budget=(int)Math.max(1,Math.min(3,(spare-(20L<<20))/(rgbBytes+scratchBytes)));
        int workers=Math.min(vm.availableProcessors(),Math.min(budget,(h+rows-1)/rows));
        AtomicInteger next=new AtomicInteger(),done=new AtomicInteger(),covered=new AtomicInteger();
        AtomicReference<Throwable> failure=new AtomicReference<>();
        Thread[] pool=new Thread[workers];
        Runnable work=()->{
            try{
                ByteBuffer tile=alloc(scratchBytes),linear=alloc(rgbBytes);
                while(failure.get()==null){
                    int y=next.getAndAdd(rows);
                    if(y>=h)return;
                    int count=Math.min(h-y,rows);
                    linear.clear();
                    int supported=stripe(planes,grids,md,w,h,cfa,y,count,tile,linear,stops-1);
                    if(supported<0||supported>w*count)throw new Unavailable("原生融合未通过条带检查");
                    dng.write(y*2,count*2,linear);
                    if(preview!=null)preview.add(y*2,count*2,linear);
                    covered.addAndGet(supported);
                    done.addAndGet(count);
                }
            }catch(Throwable e){failure.compareAndSet(null,e);}
        };
        status="原生融合 0%";guard.check();
        boolean interrupted=false;
        try{
            for(int j=0;j<workers;j++){pool[j]=new Thread(work,"Native RAW "+j);pool[j].start();}
            while(done.get()<h&&failure.get()==null){
                for(Thread t:pool)if(t.isAlive()){t.join(160);break;}
                status="原生融合 "+(done.get()*100/h)+"%";guard.check();
            }
        }catch(InterruptedException e){interrupted=true;}
        finally{
            // The mapped planes remain valid until the very last JNI call returns.
            next.set(h);
            for(Thread t:pool)if(t!=null)while(t.isAlive())try{t.join();}
                catch(InterruptedException e){interrupted=true;}
            if(interrupted)Thread.currentThread().interrupt();
        }
        Throwable e=failure.get();
        if(e instanceof IOException)throw (IOException)e;
        if(e instanceof Error)throw (Error)e;
        if(e!=null||interrupted||done.get()!=h)throw new IOException("原生融合中断",e);
        support=covered.get();
        if(support==0)throw new Unavailable("未测得有效多帧区域");
    }
}
