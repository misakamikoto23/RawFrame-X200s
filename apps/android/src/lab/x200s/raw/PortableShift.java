package lab.x200s.raw;

import android.hardware.camera2.CameraCharacteristics;
import java.io.File;
import java.io.IOException;
import org.json.JSONArray;
import org.json.JSONObject;

/** One replayable, file-backed 2x job. The service owns the input lifetime. */
final class PortableShift {
    private final PortableHdr io;
    private final int target,stops;
    private final boolean hdr;
    private final float[][] levels;
    private String status="";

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
    PortableShift(PortableHdr io,int stops)throws IOException{
        this.io=io;
        this.stops=stops;
        target=io.frames.length;
        hdr=target==ShiftBracket.HDR;
        levels=new float[target][];
        for(int i=0;i<target;i++){
            PortableColor color=io.colors[i];
            levels[i]=PortableNativeShift.calibration(io.frames[i],color.gains,color.matrix);
        }
    }

    private void notifyStatus(String text)throws IOException{
        io.check();
        if(text==null||text.isEmpty()||text.equals(status))return;
        status=text;
        io.job.progress(text);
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
        PortableColor first = io.colors[0];
        PortableShiftMerge sparse = useNative ? null : new PortableShiftMerge(io.w, io.h, io.cfa,
                io.frames, first.gains, first.matrix, stops);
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
                PortableColor reference=io.colors[a.reference];
                report.put("shiftWhiteBalance",reference.wbSource).put("shiftColorMatrix",reference.ccmSource)
                    .put("shiftGainsSiteOrder",new JSONArray(reference.gains))
                    .put("shiftCcmColumnMajor",new JSONArray(reference.matrix))
                    .put("shiftSupportPercent",grid.supportPercent());
            }
            report.put("shiftMergeMs",android.os.SystemClock.elapsedRealtime()-aligned);
        }
        String label=(useNative?"C++ ":"Java ")+(hdr?"HDR 超分 ±"+stops+" EV":"超分")+" "+a.used+"/"+target;
        io.job.progress(label+" · 写入全分辨率 JPEG");
        return io.album(report,preview,label,"shift");
    }
    String finish(JSONObject report)throws Exception{
        if(io.count!=target)throw new IOException("超分原片不完整");
        report.put("shiftTarget",target).put("shiftHdr",hdr).put("shiftColorFallbacks",report.optInt("shiftColorFallbacks"))
            .put("shiftExposureOrder",new JSONArray(hdr?ShiftBracket.order(stops):new int[]{0}));
        if(PortableNativeShift.supports(io.w,io.h,target)){
            notifyStatus("C++ · 正在配准 "+target+" 张原片");
            try{return finishWith(report,true);}
            catch(PortableNativeShift.Unavailable|LinkageError e){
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
}
