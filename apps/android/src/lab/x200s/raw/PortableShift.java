package lab.x200s.raw;

import android.content.Context;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureResult;
import android.media.Image;
import java.io.File;
import java.io.IOException;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONObject;

/** Portable 2x burst. The owner saves each source, feeds it here, and retains
 * the group lease through close(). Only cancel() may be called concurrently. */
final class PortableShift implements AutoCloseable {
    private final PortableHdr io;
    private final int target,stops;
    private final boolean hdr;
    private final CameraCharacteristics camera;
    private final float[][] levels;
    private final PortableColor[] colors;
    private int colorFallbacks;
    volatile String status="";
    Consumer<String> progress;

    static boolean fits(int w,int h,int n,boolean wide){
        // Mapping each input separately keeps every ByteBuffer below 2 GiB.
        // Limit aggregate address space too on 32-bit processes.
        return ShiftBracket.valid(n)&&w>=128&&h>=128&&w<=32767&&h<=32767&&((w|h)&1)==0&&
            (long)w*h<=26_000_000L&&(wide||2L*w*h*n<=(650L<<20));
    }
    static boolean supports(CameraCharacteristics info,int format,int w,int h,int n){
        return fits(w,h,n,android.os.Process.is64Bit())&&PortableHdr.supports(info,format,w,h);
    }
    static long bytes(int w,int h,int n){
        // Each original and its unpacked plane, the 2x RGB16 result, DNG/EXIF
        // overhead and a preview allowance. The caller adds its free-space floor.
        if(!fits(w,h,n,true))throw new IllegalArgumentException("超分尺寸或帧数无效");
        return (4L*n+24)*w*h+n*(4L<<20)+ShiftDng.HEADER+8L*w*h;
    }
    PortableShift(Context app,CameraCharacteristics info,int format,int w,int h,int degrees,File dir,int n,int span)throws IOException{
        if(span<1||span>3)throw new IOException("HDR 包围范围无效");
        stops=n==ShiftBracket.HDR?span:1;
        if(!supports(info,format,w,h,n))throw new IOException("该 RAW 或进程无法容纳所选超分组");
        long staging=2L*w*h*n;
        File cache=app.getCacheDir();
        if(cache==null||cache.getUsableSpace()<staging+(128L<<20))
            throw new IOException("应用缓存空间不足，无法暂存整组超分");
        target=n;hdr=n==ShiftBracket.HDR;
        camera=info;levels=new float[n][];colors=new PortableColor[n];
        io=new PortableHdr(app,info,format,w,h,degrees,dir,n);
    }
    void cancel(){io.cancel();}
    void cache(PortableRaw.Cache value){io.cache=value;}

    void add(Image image,CaptureResult metadata,int index)throws Exception{
        // Keep the original lane and frame index. Registration evaluates actual
        // exposure and can omit one outlier without shifting the HDR sequence.
        PortableHdrMerge.Frame f=io.read(image,metadata,index);
        PortableColor color=io.color;
        try{
            if(index>0){color=new PortableColor();color.read(camera,io.cfa,metadata);}
            levels[index]=PortableNativeShift.calibration(f,color.gains,color.matrix);
        }catch(IOException|RuntimeException e){
            // Some HALs omit AWB metadata on non-reference RAW frames.
            if(index==0)throw e;
            color=io.color;colorFallbacks++;
            levels[index]=PortableNativeShift.calibration(f,color.gains,color.matrix);
        }
        colors[index]=color;
        io.frames[io.count++]=f;
    }

    private void notifyStatus(String text)throws IOException{
        io.check();
        if(text==null||text.isEmpty()||text.equals(status))return;
        status=text;
        if(progress!=null)progress.accept(text);
    }
    private void registration(JSONObject report,PortableShiftAlign a,PortableNativeShift nativeRun)throws Exception{
        if(a==null)return;
        JSONArray rows=new JSONArray();
        JSONObject rejected=new JSONObject();
        int[] registered=new int[3];
        for(int i=0;i<target;i++){
            PortableHdrMerge.Frame f=io.frames[i];
            JSONObject row=new JSONObject().put("index",i).put("actualEV",-ShiftBracket.stops(f.relative))
                .put("targetEV",hdr?ShiftBracket.EV[i%3]*stops:0).put("registered",a.valid[i]);
            if(a.valid[i]){
                registered[hdr?i%3:0]++;
                row.put("dx",a.dx[i]).put("dy",a.dy[i]);
                if(nativeRun==null)row.put("xx",a.xx[i]).put("xy",a.xy[i]).put("yx",a.yx[i]).put("yy",a.yy[i]);
                else row.put("trustedCells",nativeRun.inliers[i]).put("confidence",nativeRun.confidence[i])
                        .put("fusionGain",nativeRun.gain[i]);
            }else if(a.reason[i]!=null)rejected.put(a.reason[i],rejected.optInt(a.reason[i])+1);
            row.put("reason",a.reason[i]);
            if(nativeRun!=null)row.put("sparseCheck",nativeRun.check[i]);
            if(Float.isFinite(a.error[i]))row.put("error",a.error[i]);
            rows.put(row);
        }
        report.put("shiftRegistration",rows).put("shiftAccepted",a.used)
            .put("shiftReference",a.reference).put("shiftRejected",rejected)
            .put("shiftRegisteredByExposure",new JSONArray(registered))
            .put("shiftPhaseCoverage",a.coverage);
        if(nativeRun!=null)report.put("shiftDenseOnly",nativeRun.denseOnly)
                .put("shiftSeeded",nativeRun.seeded).put("shiftConflicts",nativeRun.conflicts)
                .put("shiftGridWidth",(io.w+63)/64).put("shiftGridHeight",(io.h+63)/64);
    }
    private String finishWith(JSONObject report,boolean useNative)throws Exception{
        io.check();
        report.put("shiftEngine",useNative?"native-grid":"java-affine")
            .put("shiftAlignment",useNative?"center dx/dy plus local 64px motion grid, RAW pixels":
                "source = reference + (dx,dy) + [[xx,xy],[yx,yy]] * (reference - ((w-1)/2,(h-1)/2)), RAW pixels");
        PortableNativeShift grid=useNative?new PortableNativeShift(io.w,io.h,io.cfa,io.frames,levels,stops):null;
        PortableShiftMerge sparse=useNative?null:new PortableShiftMerge(io.w,io.h,io.cfa,io.frames,io.color.gains,io.color.matrix,stops);
        PortableShiftAlign a=useNative?grid.align:sparse.align;
        long start=android.os.SystemClock.elapsedRealtime();
        try{
            if(useNative)grid.register(()->notifyStatus(grid.status));
            else a.run(()->notifyStatus(a.status));
        }finally{
            report.put("shiftRegistrationMs",android.os.SystemClock.elapsedRealtime()-start);
            registration(report,a,grid);
        }
        io.check();
        PortableHdrMerge.Preview preview=io.shiftPreview(stops+2);
        long aligned=android.os.SystemClock.elapsedRealtime();
        try(ShiftDng dng=io.writer(2,hdr,stops+2,a.reference,a.used)){
            if(useNative)grid.render(dng,preview,()->notifyStatus(grid.status));
            else sparse.renderAligned(dng,preview,()->notifyStatus(sparse.status));
            notifyStatus("超分 · 保存 2× 线性 DNG");
            File result=dng.finish();
            io.saved(report,result,2,"shift",stops+2);
            if(useNative){
                PortableColor reference=colors[a.reference];
                report.put("shiftWhiteBalance",reference.wbSource).put("shiftColorMatrix",reference.ccmSource)
                    .put("shiftGainsSiteOrder",new JSONArray(reference.gains))
                    .put("shiftCcmColumnMajor",new JSONArray(reference.matrix))
                    .put("shiftSupportPercent",grid.supportPercent());
            }
            report.put("shiftMergeMs",android.os.SystemClock.elapsedRealtime()-aligned);
        }
        String label=(useNative?"C++ ":"Java ")+(hdr?"HDR 超分 ±"+stops+" EV":"超分")+" "+a.used+"/"+target;
        if(progress!=null)progress.accept(label+" · 写入全分辨率 JPEG");
        return io.album(report,preview,label,"shift");
    }
    String finish(JSONObject report)throws Exception{
        if(io.count!=target)throw new IOException("超分原片不完整");
        report.put("shiftTarget",target).put("shiftHdr",hdr).put("shiftColorFallbacks",colorFallbacks)
            .put("shiftExposureOrder",new JSONArray(hdr?ShiftBracket.order(stops):new int[]{0}));
        if(PortableNativeShift.supports(io.w,io.h,target)){
            notifyStatus("C++ · 正在配准 "+target+" 张原片");
            try{return finishWith(report,true);}
            catch(PortableNativeShift.Unavailable|LinkageError|OutOfMemoryError e){
                // Never publish a second copy or mask storage, thermal or cancellation errors.
                if(report.has("linearDng"))throw e;
                report.put("shiftFallback",e.toString());
                if(report.has("shiftAccepted"))report.put("nativeAccepted",report.optInt("shiftAccepted"));
                for(String key:new String[]{"shiftDenseOnly","shiftSeeded","shiftConflicts","shiftGridWidth",
                    "shiftGridHeight","shiftRegistration","shiftReference","shiftPhaseCoverage","shiftAccepted",
                    "shiftRejected","shiftRegisteredByExposure"})report.remove(key);
            }
        }else report.put("shiftFallback","原生库不可用或不支持该规格");
        notifyStatus("Java 兼容配准 · "+target+" 张原片");
        return finishWith(report,false);
    }
    @Override public void close(){io.close();}
}
