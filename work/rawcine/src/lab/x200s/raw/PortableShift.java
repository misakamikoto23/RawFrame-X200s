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
        return (4L*n+24)*w*h+n*(4L<<20)+ShiftDng.HEADER+4L*Math.min((long)w*h,14_000_000L);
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
        io=new PortableHdr(app,info,format,w,h,degrees,dir,n);
    }
    void cancel(){io.cancel();}

    static float relative(PortableHdrMerge.Frame base,PortableHdrMerge.Frame next,int index,boolean hdr)throws IOException{
        return relative(base,next,index,hdr,1);
    }
    static float relative(PortableHdrMerge.Frame base,PortableHdrMerge.Frame next,int index,boolean hdr,int stops)throws IOException{
        double ratio=(base.time*(double)base.iso)/(next.time*(double)next.iso);
        if(hdr){
            if(Math.abs(ShiftBracket.stops(next.iso/(double)base.iso))>.161||
                    !ShiftBracket.matchesReference(ratio,index,stops))
                throw new IOException("第 "+(index+1)+" 张 HDR 曝光与预定档位不符");
        }else if(Math.abs(ShiftBracket.stops(ratio))>.25){
            throw new IOException("第 "+(index+1)+" 张曝光偏差超过 0.25 EV，请锁定曝光或保持光照稳定");
        }
        return (float)ratio;
    }
    void add(Image image,CaptureResult metadata,int index)throws Exception{
        PortableHdrMerge.Frame f=io.read(image,metadata,index);
        if(index>0)f.relative=relative(io.frames[0],f,index,hdr,stops);
        io.frames[io.count++]=f;
    }

    private void notifyStatus(String text)throws IOException{
        io.check();
        if(text==null||text.isEmpty()||text.equals(status))return;
        status=text;
        if(progress!=null)progress.accept(text);
    }
    private void registration(JSONObject report,PortableShiftMerge merge)throws Exception{
        PortableShiftAlign a=merge.align;
        if(a==null)return;
        JSONArray rows=new JSONArray();
        int[] registered=new int[3];
        for(int i=0;i<target;i++){
            PortableHdrMerge.Frame f=io.frames[i];
            JSONObject row=new JSONObject().put("index",i).put("actualEV",-ShiftBracket.stops(f.relative))
                .put("targetEV",hdr?ShiftBracket.EV[i%3]*stops:0).put("registered",a.valid[i]);
            if(a.valid[i]){
                registered[hdr?i%3:0]++;
                row.put("dx",a.dx[i]).put("dy",a.dy[i]);
            }
            if(Float.isFinite(a.error[i]))row.put("error",a.error[i]);
            rows.put(row);
        }
        report.put("shiftRegistration",rows).put("shiftAccepted",a.used)
            .put("shiftRegisteredByExposure",new JSONArray(registered))
            .put("shiftPhaseCoverage",a.coverage);
    }
    String finish(JSONObject report)throws Exception{
        if(io.count!=target)throw new IOException("超分原片不完整");
        report.put("shiftTarget",target).put("shiftHdr",hdr).put("shiftReference",0)
            .put("shiftAlignment","source(x+dx,y+dy) matches reference(x,y), RAW pixel units")
            .put("shiftExposureOrder",new JSONArray(hdr?ShiftBracket.order(stops):new int[]{0}));
        notifyStatus("超分 · 正在配准 "+target+" 张原片");
        PortableShiftMerge merge=new PortableShiftMerge(io.w,io.h,io.cfa,io.frames,io.color.gains,io.color.matrix,stops);
        PortableHdrMerge.Preview preview=io.preview();
        try(ShiftDng dng=io.writer(2,hdr,stops+2)){
            try{merge.render(dng,preview,()->notifyStatus(merge.status));}
            finally{registration(report,merge);}
            notifyStatus("超分 · 保存 2× 线性 DNG");
            io.saved(report,dng.finish(),2,"shift",stops+2);
        }
        String label=(hdr?"HDR 超分 ±"+stops+" EV":"超分")+" "+merge.align.used+"/"+target;
        return io.album(report,preview,label,"shift");
    }
    @Override public void close(){io.close();}
}
