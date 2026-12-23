package lab.x200s.raw;

import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureResult;
import android.os.Build;
import java.io.*;
import java.nio.*;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/** File-backed input, output and JPEG conversion shared by queued HDR and super-resolution. */
final class PortableHdr implements AutoCloseable {
    final FusionJob job;
    final int w,h,cfa;
    final PortableHdrMerge.Frame[] frames;
    final PortableColor[] colors;
    private final int orientation;
    private final File dir;
    private final long wall;
    private final PortableColor color;
    private RandomAccessFile scratch;
    private ByteBuffer block;
    int count;

    static boolean supports(CameraCharacteristics info,int format,int w,int h){
        if(info==null||w<32||h<32||w>65535||h>65535||((w|h)&1)!=0||(long)w*h>26_000_000L)
            return false;
        if(format!=ImageFormat.RAW_SENSOR&&(format!=ImageFormat.RAW10&&format!=ImageFormat.RAW12||(w&3)!=0))
            return false;
        try{
            Integer c=info.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT);
            if(c==null||c<0||c>3)return false;
            Integer white=info.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL);
            int max=format==ImageFormat.RAW10?1023:format==ImageFormat.RAW12?4095:65535;
            if((white==null||white<1||white>max)&&
                !info.getAvailableCaptureResultKeys().contains(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL))return false;
            return info.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)!=null||
                info.getAvailableCaptureResultKeys().contains(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL);
        }catch(RuntimeException e){return false;}
    }
    PortableHdr(FusionJob job)throws Exception{
        this.job=job;
        dir=job.dir;
        wall=job.wall;
        orientation=job.orientation;
        w=job.width;h=job.height;cfa=job.cfa;
        frames=new PortableHdrMerge.Frame[job.target];
        colors=new PortableColor[job.target];
        JSONArray inputs=job.report.optJSONArray("fusionInputs");
        if(inputs==null){
            if(job.report.has("fusionInputs"))throw new IOException("融合参数格式无效");
            inputs=FusionInputs.legacy(dir,job.report,job.target);
            job.report.put("fusionInputs",inputs).put("legacyDngCalibration",true);
        }
        if(inputs.length()!=job.target)throw new IOException("融合参数与原片数量不匹配");
        try{
            for(int i=0;i<inputs.length();i++){
                check();
                JSONObject input=inputs.getJSONObject(i);
                String name=input.getString("file");
                long bytes=input.getLong("bytes");
                long stamp=input.getLong("timestampNs");
                if(i>0&&stamp<=frames[i-1].stamp)throw new IOException("原片时间戳乱序");
                try(FileChannel file=FusionInputs.source(dir,i,name,bytes)){
                    ByteBuffer plane=name.endsWith(".dng")?
                        new BayerDng(file,w,h,cfa).samples(file):rawPlane(file);
                    float[] black=FusionInputs.numbers(input.getJSONArray("black"),4);
                    PackedBayer.checkLevels(job.report.getInt("rawStorageBits"),input.getInt("white"),black);
                    frames[i]=new PortableHdrMerge.Frame(plane,black,input.getInt("white"),stamp,
                            input.getLong("exposureNs"),input.getInt("iso"));
                }
                colors[i]=FusionInputs.color(input);
                count++;
            }
            color=colors[0];
        }catch(Exception|Error failure){
            close();
            throw failure;
        }
    }
    void check()throws IOException{job.check();}

    private ByteBuffer rawPlane(FileChannel original)throws Exception{
        int bits=job.report.getInt("rawStorageBits");
        if(bits!=10&&bits!=12&&bits!=16||original.size()!=(long)w*h*bits/8)
            throw new IOException("原始 RAW 长度或位深无效");
        ByteBuffer source=original.map(FileChannel.MapMode.READ_ONLY,0,original.size());
        if(bits==16)return source;
        // Only packed fallback files need a temporary unpacked copy. Never modify an original.
        File cacheDir=job.app.getCacheDir();
        if(cacheDir==null||cacheDir.getUsableSpace()<(128L<<20)+2L*w*h)
            throw new FusionService.Paused("融合临时空间不足");
        if(scratch==null){
            File temp=File.createTempFile("rf-stack-",".plane",cacheDir);
            try{scratch=new RandomAccessFile(temp,"rw");}
            finally{Files.deleteIfExists(temp.toPath());}
            block=ByteBuffer.allocateDirect(2*w*64);
        }
        FileChannel output=scratch.getChannel();
        long start=output.size(),bytes=2L*w*h;
        writePlane(output,source,w,h,w*bits/8,bits,(int)(start/bytes),block,job::cancelled);
        return output.map(FileChannel.MapMode.READ_ONLY,start,bytes);
    }
    static void writePlane(FileChannel file,ByteBuffer source,int w,int h,int stride,int bits,int index,
                           ByteBuffer block,BooleanSupplier cancelled)throws IOException{
        PackedBayer data=new PackedBayer(source,w,h,stride,bits);
        long bytes=2L*w*h,start=bytes*index;
        if(index<0||file.size()!=start)throw new IOException("RAW 暂存帧序异常");
        file.position(start);
        boolean compact=bits==16&&stride==data.rowBytes;
        if(!compact&&(block==null||block.isReadOnly()||block.capacity()<2L*w*Math.min(64,h)))
            throw new IOException("RAW 暂存缓冲区无效");
        ByteBuffer part=compact?source.slice():block.duplicate();
        for(int y=0;y<h;y+=64){
            if(cancelled.getAsBoolean())throw new IOException("已取消融合");
            int rows=Math.min(64,h-y);
            if(compact){
                // Preserve bounded cancellation latency without copying a second time.
                part.limit((y+rows)*stride).position(y*stride);
            }else{
                part.clear();part.limit(2*w*rows);
                data.unpackRows(y,rows,part);
            }
            while(part.hasRemaining())if(file.write(part)<=0)throw new IOException("RAW 临时写入中断");
        }
        if(file.size()!=start+bytes)throw new IOException("RAW 暂存长度不符");
    }
    ShiftDng writer(int scale,boolean hdr)throws IOException{return writer(scale,hdr,3);}
    ShiftDng writer(int scale,boolean hdr,int baseline)throws IOException{return writer(scale,hdr,baseline,0);}
    ShiftDng writer(int scale,boolean hdr,int baseline,int reference)throws IOException{
        return writer(scale,hdr,baseline,reference,count);
    }
    ShiftDng writer(int scale,boolean hdr,int baseline,int reference,int used)throws IOException{
        check();
        if(reference<0||reference>=count)throw new IOException("无效的超分基准帧");
        if(used<1||used>count)throw new IOException("无效的融合帧数");
        if(dir.getUsableSpace()<(256L<<20)+6L*w*h*scale*scale+ShiftDng.HEADER)
            throw new IOException("合成 DNG 空间不足");
        String name=dir.getName()+"_Linear.dng";
        return new ShiftDng(dir,name,w*scale,h*scale,orientation,"",used,hdr,wall,frames[reference].time,frames[reference].iso,
                Build.MANUFACTURER,Build.MODEL,baseline);
    }
    void saved(JSONObject report,File saved,int scale,String prefix)throws Exception{
        saved(report,saved,scale,prefix,3);
    }
    void saved(JSONObject report,File saved,int scale,String prefix,int baseline)throws Exception{
        report.put("linearDng",saved.getName()).put("linearDngBytes",saved.length())
            .put("outputWidth",w*scale).put("outputHeight",h*scale)
            .put("linearRgb","D65 linear sRGB, 16-bit, "+(65536>>baseline)+" per unit, BaselineExposure +"+baseline)
            .put(prefix+"WhiteBalance",color.wbSource).put(prefix+"ColorMatrix",color.ccmSource)
            .put(prefix+"GainsSiteOrder",new JSONArray(color.gains)).put(prefix+"CcmColumnMajor",new JSONArray(color.matrix));
    }
    PortableHdrMerge.Preview preview(){
        try{return new PortableHdrMerge.Preview(w,h);}
        catch(OutOfMemoryError e){return null;}
    }
    PortableHdrMerge.Preview shiftPreview(int baseline){
        Runtime runtime=Runtime.getRuntime();
        long spare=runtime.maxMemory()-(runtime.totalMemory()-runtime.freeMemory());
        return PortableHdrMerge.Preview.shift(w,h,baseline,spare);
    }
    String finish(JSONObject report)throws Exception{
        if(count!=3)throw new IOException("三档 HDR 原片不完整");
        PortableHdrMerge merge=new PortableHdrMerge(w,h,cfa,frames,color.gains,color.matrix);
        PortableHdrMerge.Preview preview=preview();
        try(ShiftDng dng=writer(1,true)){
            merge.render(dng,preview,this::check);
            check();
            saved(report,dng.finish(),1,"hdr");
        }
        JSONArray alignment=new JSONArray();
        for(int i=0;i<3;i++){
            PortableHdrMerge.Frame f=frames[i];
            alignment.put(new JSONObject().put("actualEV",-ShiftBracket.stops(f.relative))
                .put("dx",f.dx).put("dy",f.dy).put("alignmentError",f.error)
                .put("consistentFraction",merge.accepted[i]/(double)merge.accepted[0]));
        }
        report.put("hdrRegistration",alignment);
        return album(report,preview,"HDR","hdr");
    }
    String album(JSONObject report,PortableHdrMerge.Preview preview,String label,String prefix)throws Exception{
        job.checkpointDng();
        if(preview==null)throw new IOException("内存不足，已保存合成 DNG，可稍后补存 JPEG");
        if(preview.failure!=null)throw new IOException(preview.failure);
        if("shift".equals(prefix)&&(preview.width!=2*w||preview.height!=2*h||!preview.complete()))
            throw new IOException("全分辨率 JPEG 条带不完整");
        job.publish(preview.nv21,preview.width,preview.height);
        return label+" · 合成 DNG 与相册 JPEG 已保存";
    }
    @Override public void close(){
        Arrays.fill(frames,null);count=-1;block=null;
        if(scratch!=null){
            // Reclaim even a multi-gigabyte scratch file immediately, without
            // waiting for the VM to collect the now unreachable read-only views.
            try{scratch.setLength(0);}catch(IOException ignored){}
            try{scratch.close();}catch(IOException ignored){}
            scratch=null;
        }
    }
}
