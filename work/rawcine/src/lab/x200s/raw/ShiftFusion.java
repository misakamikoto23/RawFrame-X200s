package lab.x200s.raw;

import android.content.*;
import android.graphics.*;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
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
    static Uri run(ShiftShot shot)throws Exception{
        final int N=shot.target;
        long start=SystemClock.elapsedRealtime();
        ByteBuffer[] raw=new ByteBuffer[N];
        float[] detail=new float[N];
        shot.status="选择参考帧";
        for(int i=0;i<N;i++){
            try(FileInputStream in=new FileInputStream(shot.files[i]);FileChannel ch=in.getChannel()){
                if(ch.size()!=CinemaDng.BYTES)throw new IOException("DNG 长度异常");
                raw[i]=ch.map(FileChannel.MapMode.READ_ONLY,CinemaDng.HEADER,CinemaDng.PIXELS)
                    .order(ByteOrder.LITTLE_ENDIAN);
                detail[i]=ShiftPlan.detail(raw[i],W,H,shot.cfa,shot.levels[i]);
            }
        }
        int ref=shot.hdr==null?ShiftPlan.reference(shot.exposure,detail):ShiftBracket.reference(shot.exposure,detail);
        shot.report.put("referenceIndex",ref);
        ByteBuffer grids=ByteBuffer.allocateDirect(bytes(0)); // zero-initialized, skipped frames stay invalid
        ByteBuffer[] frames=new ByteBuffer[N];
        float[] metadata=new float[19*N],stats=new float[5];
        int valid=1;shot.aligned[0]=1;
        try(SharedMemory memory=SharedMemory.create("RawFrameMatch",bytes(1))){
            ByteBuffer scratch=memory.mapReadWrite();
            try{
                for(int i=0;i<N;i++){
                    int j=ShiftPlan.source(i,ref);
                    shot.thermalCheck();
                    shot.status="配准  "+(i+1)+" / "+N;
                    frames[i]=raw[j];
                    double ratio=shot.exposure[ref]/shot.exposure[j];
                    float[] d=shot.levels[j];
                    d[18]=(float)ratio;
                    System.arraycopy(d,0,metadata,i*19,19);
                    JSONObject row=shot.frames.getJSONObject(j);
                    row.put("levels",new JSONArray(d)).put("detail",detail[j]);
                    if(i==0){row.put("registration","reference");continue;}
                    if(!(shot.hdr==null?ShiftPlan.compatible(ratio):ShiftBracket.matchesReference(ratio,j,shot.hdr.stops))){
                        row.put("registration","exposure rejected");continue;
                    }
                    if(!match(frames[0],frames[i],grids,i,shot.cfa,scratch,stats,metadata))
                        throw new IOException("配准缓冲区异常");
                    boolean ok=stats[4]>0;
                    if(ok){valid++;shot.aligned[shot.hdr==null?0:j%3]++;}
                    row.put("registration",ok?"matched":"unreliable").put("dx",stats[0]).put("dy",stats[1])
                       .put("confidence",stats[2]).put("inliers",(int)stats[3]);
                }
            }finally{SharedMemory.unmap(scratch);}
        }
        shot.accepted=valid;
        long aligned=SystemClock.elapsedRealtime();
        boolean bracketed=shot.hdr!=null&&shot.aligned[1]>0&&shot.aligned[2]>0;
        shot.report.put("registeredByExposure",new JSONArray(shot.aligned)).put("threeExposuresRegistered",bracketed);
        shot.report.put("registeredIncludingRef",valid).put("registrationMs",aligned-start)
           .put("outputWidth",W*2).put("outputHeight",H*2).put("jpegQuality",96);
        shot.checkpoint("registered");
        shot.status="融合  0%";
        byte[] out=new byte[W*H*6];
        JSONObject anchor=shot.frames.getJSONObject(ref);
        int baseline=shot.hdr==null?3:shot.hdr.stops+2;
        String file=shot.dir.getName()+"_Linear.dng";
        try(ShiftDng dng=new ShiftDng(shot.dir,file,W*2,H*2,shot.orientation,shot.lens,valid,bracketed,
                shot.wall,anchor.getLong("exposureNs"),anchor.getInt("iso"),null,null,baseline)){
            render(shot,frames,grids,metadata,out,dng);
            shot.status="保存 Linear DNG";
            shot.fused=dng.finish();
        }
        long merged=SystemClock.elapsedRealtime();
        shot.report.put("linearDng",file).put("linearDngBytes",shot.fused.length())
            .put("linearRgb","D65 linear sRGB, 16-bit, "+(65536>>baseline)+" per unit, BaselineExposure +"+baseline)
            .put("mergeMs",merged-aligned);
        shot.checkpoint("dng_saved");
        shot.status="写入相册 JPEG";
        shot.thermalCheck();
        Uri uri=publish(shot,out);
        shot.report.put("publishMs",SystemClock.elapsedRealtime()-merged);
        return uri;
    }
    private static void render(ShiftShot shot,ByteBuffer[] frames,ByteBuffer grids,float[] metadata,byte[] out,ShiftDng dng)throws Exception{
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
                        shot.thermalCheck();
                        int count=stripe(frames,grids,metadata,shot.cfa,y,ROWS,out,scratch,rgb,shot.hdr==null?0:shot.hdr.stops-1);
                        if(count<0||count>W*ROWS)
                            throw new IOException("融合失败，原片已保留");
                        dng.write(2*y,2*ROWS,rgb);
                        supported.addAndGet(count);
                        int n=done.addAndGet(ROWS);
                        shot.status="融合  "+(100*n/H)+"%";
                    }
                }catch(Throwable t){failure.compareAndSet(null,t);}
            });
        }finally{
            pool.shutdown();
            while(!pool.awaitTermination(1,TimeUnit.SECONDS)){ /* A stripe in JNI owns its buffers until return. */ }
        }
        if(failure.get()!=null)throw new IOException(failure.get());
        if(done.get()!=H)throw new IOException("图像不完整");
        shot.coverage=100f*supported.get()/(W*H);
        shot.report.put("supportAtLeastHalfPixels",supported.get()).put("supportPercent",shot.coverage);
    }
    private static Uri publish(ShiftShot shot,byte[] data)throws Exception{
        ContentResolver resolver=shot.ctx.getContentResolver();
        ContentValues v=new ContentValues();
        v.put(MediaStore.Images.Media.DISPLAY_NAME,shot.dir.getName()+".jpg");
        v.put(MediaStore.Images.Media.MIME_TYPE,"image/jpeg");
        v.put(MediaStore.Images.Media.DATE_TAKEN,shot.wall);
        v.put(MediaStore.Images.Media.RELATIVE_PATH,Environment.DIRECTORY_PICTURES+"/RawFrame");
        v.put(MediaStore.Images.Media.IS_PENDING,1);
        Uri uri=resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),v);
        if(uri==null)throw new IOException("无法创建相册文件");
        boolean complete=false;
        try{
            try(OutputStream dest=resolver.openOutputStream(uri,"w")){
                if(dest==null)throw new IOException("无法写入相册");
                ShiftPlan.OrientedJpeg stream=new ShiftPlan.OrientedJpeg(dest,shot.orientation);
                YuvImage jpeg=new YuvImage(data,ImageFormat.NV21,2*W,2*H,null);
                if(!jpeg.compressToJpeg(new Rect(0,0,2*W,2*H),96,stream))
                    throw new IOException("JPEG 编码失败");
                stream.flush();
            }
            BitmapFactory.Options size=new BitmapFactory.Options();size.inJustDecodeBounds=true;
            try(InputStream check=resolver.openInputStream(uri)){BitmapFactory.decodeStream(check,null,size);}
            if(size.outWidth!=2*W||size.outHeight!=2*H)throw new IOException("JPEG 尺寸检查未通过");
            try(InputStream check=resolver.openInputStream(uri)){
                if(check==null||new ExifInterface(check).getAttributeInt(ExifInterface.TAG_ORIENTATION,0)!=shot.orientation)
                    throw new IOException("JPEG 方向检查未通过");
            }
            v.clear();v.put(MediaStore.Images.Media.IS_PENDING,0);
            if(resolver.update(uri,v,null,null)!=1)throw new IOException("无法发布到相册");
            complete=true;return uri;
        }finally{
            if(!complete)try{resolver.delete(uri,null,null);}catch(Exception ignored){}
        }
    }
}
