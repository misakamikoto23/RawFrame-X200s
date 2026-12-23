package lab.x200s.raw;

import android.os.SharedMemory;
import android.os.SystemClock;
import java.nio.file.LinkOption;
import java.nio.file.StandardOpenOption;
import java.io.*;
import java.nio.*;
import java.nio.channels.FileChannel;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.json.*;

/** File-backed RAW input, a single full-size NV21 array and independent stripe scratch buffers. */
final class ShiftFusion {
    static {System.loadLibrary("rawcodec");}
    private static final int W=CinemaDng.W,H=CinemaDng.H,ROWS=64;
    private static native int bytes(int kind);
    private static native boolean match(ByteBuffer a,ByteBuffer b,ByteBuffer grids,int slot,int cfa,
                                        ByteBuffer scratch,float[] stats,float[] metadata);
    private static native int stripe(ByteBuffer[] frames,ByteBuffer grids,float[] metadata,int cfa,
                                         int y,int rows,byte[] out,ByteBuffer scratch,ByteBuffer linear,int extraStops);
    static void run(FusionJob shot)throws Exception{
        String lens=shot.report.getString("lensId");
        JSONArray inputs=shot.report.getJSONArray("frames");
        int[] acceptedByLane=new int[3];
        boolean hdr=shot.target==ShiftBracket.HDR;
        double[] exposure=new double[shot.target];
        float[][] levels=new float[shot.target][];
        final int N=shot.target;
        long start=SystemClock.elapsedRealtime();
        ByteBuffer[] raw=new ByteBuffer[N];
        float[] detail=new float[N];
        shot.progress("选择参考帧");
        for(int i=0;i<N;i++){
            shot.check();
            JSONObject row=inputs.getJSONObject(i);
            String name=FusionInputs.shiftName(i);
            File source=new File(shot.dir,name);
            if(row.getInt("index")!=i||!name.equals(row.getString("name"))||
                    !HistoryDng.original(source.toPath(),shot.id))
                throw new IOException("专用原片与拍摄组不匹配");
            levels[i]=FusionInputs.numbers(row.getJSONArray("levels"),19);
            validateLevels(levels[i]);
            int iso=row.getInt("iso");
            long time=row.getLong("exposureNs");
            long stamp=row.getLong("sensorNs");
            if(iso<=0||time<=0||stamp<=0||i>0&&stamp<=inputs.getJSONObject(i-1).getLong("sensorNs"))
                throw new IOException("曝光元数据或原片时间戳无效");
            exposure[i]=time*(double)iso;
            try(FileChannel ch=FileChannel.open(source.toPath(),StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)){
                if(ch.size()!=CinemaDng.BYTES)throw new IOException("DNG 长度异常");
                raw[i]=ch.map(FileChannel.MapMode.READ_ONLY,CinemaDng.HEADER,CinemaDng.PIXELS)
                    .order(ByteOrder.LITTLE_ENDIAN);
                detail[i]=ShiftPlan.detail(raw[i],W,H,shot.cfa,levels[i]);
            }
        }
        int ref=!hdr?ShiftPlan.reference(exposure,detail):ShiftBracket.reference(exposure,detail);
        shot.report.put("referenceIndex",ref);
        ByteBuffer grids=ByteBuffer.allocateDirect(bytes(0)); // zero-initialized, skipped frames stay invalid
        ByteBuffer[] frames=new ByteBuffer[N];
        float[] metadata=new float[19*N],stats=new float[5];
        int valid=1;acceptedByLane[0]=1;
        try(SharedMemory memory=SharedMemory.create("RawFrameMatch",bytes(1))){
            ByteBuffer scratch=memory.mapReadWrite();
            try{
                for(int i=0;i<N;i++){
                    int j=ShiftPlan.source(i,ref);
                    shot.check();
                    shot.progress("配准  "+(i+1)+" / "+N);
                    frames[i]=raw[j];
                    double ratio=exposure[ref]/exposure[j];
                    float[] d=levels[j];
                    d[18]=(float)ratio;
                    System.arraycopy(d,0,metadata,i*19,19);
                    JSONObject row=inputs.getJSONObject(j);
                    row.put("levels",new JSONArray(d)).put("detail",detail[j]);
                    if(i==0){row.put("registration","reference");continue;}
                    boolean compatible=hdr?ShiftBracket.matchesReference(ratio,j,shot.stops):ShiftPlan.compatible(ratio);
                    if(!compatible){
                        row.put("registration","exposure rejected");continue;
                    }
                    if(!match(frames[0],frames[i],grids,i,shot.cfa,scratch,stats,metadata))
                        throw new IOException("配准缓冲区异常");
                    boolean ok=stats[4]>0;
                    if(ok){valid++;acceptedByLane[!hdr?0:j%3]++;}
                    row.put("registration",ok?"matched":"unreliable").put("dx",stats[0]).put("dy",stats[1])
                       .put("confidence",stats[2]).put("inliers",(int)stats[3]);
                }
            }finally{SharedMemory.unmap(scratch);}
        }
        long aligned=SystemClock.elapsedRealtime();
        boolean bracketed=hdr&&acceptedByLane[1]>0&&acceptedByLane[2]>0;
        shot.report.put("registeredByExposure",new JSONArray(acceptedByLane)).put("threeExposuresRegistered",bracketed);
        shot.report.put("registeredIncludingRef",valid).put("registrationMs",aligned-start)
           .put("outputWidth",W*2).put("outputHeight",H*2).put("jpegQuality",96);
        shot.report.put("stage","registered");
        MovieTake.json(shot.dir,"shift.json",shot.report);
        shot.progress("融合  0%");
        byte[] out=new byte[W*H*6];
        JSONObject anchor=inputs.getJSONObject(ref);
        int baseline=!hdr?3:shot.stops+2;
        String file=shot.dir.getName()+"_Linear.dng";
        File fused;
        try(ShiftDng dng=new ShiftDng(shot.dir,file,W*2,H*2,shot.orientation,lens,valid,bracketed,
                shot.wall,anchor.getLong("exposureNs"),anchor.getInt("iso"),null,null,baseline)){
            render(shot,frames,grids,metadata,out,dng);
            shot.check();
            shot.progress("保存 Linear DNG");
            fused=dng.finish();
        }
        long merged=SystemClock.elapsedRealtime();
        shot.report.put("linearDng",file).put("linearDngBytes",fused.length())
            .put("linearRgb","D65 linear sRGB, 16-bit, "+(65536>>baseline)+" per unit, BaselineExposure +"+baseline)
            .put("mergeMs",merged-aligned);
        shot.checkpointDng();
        shot.progress("写入相册 JPEG");
        shot.publish(out,W*2,H*2);
        shot.report.put("publishMs",SystemClock.elapsedRealtime()-merged);
    }
    private static void validateLevels(float[] levels)throws IOException{
        float white=levels[4];
        if(!(white>0&&white<=65535))throw new IOException("专用原片白电平无效");
        for(int i=0;i<4;i++){
            if(!(levels[i]>=0&&levels[i]<white&&levels[i+5]>0&&levels[i+5]<=64))
                throw new IOException("专用原片黑电平或白平衡无效");
        }
        float[] matrix=new float[9];
        for(int i=0;i<9;i++)matrix[i]=levels[9+(i%3)*3+i/3];
        if(!RawColor.normalize(matrix))throw new IOException("专用原片颜色矩阵无效");
    }
    private static void render(FusionJob shot,ByteBuffer[] frames,ByteBuffer grids,float[] metadata,byte[] out,ShiftDng dng)throws Exception{
        int workers=Math.min(3,Runtime.getRuntime().availableProcessors());
        ExecutorService pool=Executors.newFixedThreadPool(workers);
        AtomicInteger next=new AtomicInteger(),done=new AtomicInteger(),supported=new AtomicInteger();
        AtomicReference<Throwable> failure=new AtomicReference<>();
        try{
            for(int k=0;k<workers;k++)pool.execute(()->{
                try{
                    ByteBuffer scratch=ByteBuffer.allocateDirect(bytes(2));
                    ByteBuffer rgb=ByteBuffer.allocateDirect(2*W*2*ROWS*6).order(ByteOrder.LITTLE_ENDIAN);
                    for(int y;(y=next.getAndAdd(ROWS))<H&&failure.get()==null;){
                        shot.check();
                        int count=stripe(frames,grids,metadata,shot.cfa,y,ROWS,out,scratch,rgb,shot.stops-1);
                        if(count<0||count>W*ROWS)
                            throw new IOException("融合失败，原片已保留");
                        dng.write(2*y,2*ROWS,rgb);
                        supported.addAndGet(count);
                        int n=done.addAndGet(ROWS);
                        shot.progress("融合  "+(100*n/H)+"%");
                    }
                }catch(Throwable t){failure.compareAndSet(null,t);}
            });
        }finally{
            pool.shutdown();
            while(!pool.awaitTermination(1,TimeUnit.SECONDS)){ /* A stripe in JNI owns its buffers until return. */ }
        }
        if(failure.get()!=null)throw new IOException(failure.get());
        if(done.get()!=H)throw new IOException("图像不完整");
        float coverage=100f*supported.get()/(W*H);
        shot.report.put("supportAtLeastHalfPixels",supported.get()).put("supportPercent",coverage);
    }
}
