package lab.x200s.raw;

import android.content.*;
import android.graphics.*;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.params.*;
import android.media.ExifInterface;
import android.media.Image;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.MediaStore;
import java.io.*;
import java.nio.*;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;
import static android.provider.MediaStore.MediaColumns.*;

/** 0, −1, +1 EV. The caller has committed each original before add() and keeps
 * the history lease until close(). A failed bracket never replaces a source. */
final class PortableHdr implements AutoCloseable {
    private static final String ALBUM="Pictures/RawFrame/";
    private static final String PENDING=IS_PENDING+"=1 AND "+OWNER_PACKAGE_NAME+"=? AND "+RELATIVE_PATH+"=?";
    private final Context context;
    private final CameraCharacteristics info;
    private final int format,orientation;
    final int w,h,cfa;
    private final File dir;
    private final long wall=System.currentTimeMillis();
    final PortableHdrMerge.Frame[] frames;
    final PortableColor color=new PortableColor();
    private RandomAccessFile scratch;
    private ByteBuffer block;
    PortableRaw.Cache cache;
    private volatile boolean cancelled;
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
    PortableHdr(Context app,CameraCharacteristics info,int format,int w,int h,int degrees,File dir)throws IOException{
        this(app,info,format,w,h,degrees,dir,3);
    }
    /** The same input staging, output writer and preview serve both the three
     * exposure bracket and the longer PortableShift stack. */
    PortableHdr(Context app,CameraCharacteristics info,int format,int w,int h,int degrees,File dir,int target)throws IOException{
        if(!supports(info,format,w,h)||degrees%90!=0||target!=3&&!ShiftBracket.valid(target))
            throw new IOException("当前 RAW 不符合融合条件");
        frames=new PortableHdrMerge.Frame[target];
        context=app.getApplicationContext();this.info=info;this.format=format;this.w=w;this.h=h;this.dir=dir;
        orientation=CinemaDng.orientation(degrees);
        cfa=info.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT);
    }
    void cancel(){cancelled=true;}
    void check()throws IOException{
        if(cancelled||Thread.currentThread().isInterrupted())throw new IOException("已取消融合");
        if(context.getSystemService(PowerManager.class).getCurrentThermalStatus()>=PowerManager.THERMAL_STATUS_CRITICAL)
            throw new IOException("温度过高，已停止融合");
    }

    // Use an unlinked app-private file so Android can reclaim clean mapped pages.
    // Write before mapping; a full volume must cause an IOException, not SIGBUS.
    private ByteBuffer stage(Image image,Image.Plane plane,int bits)throws IOException{
        File cacheDir=context.getCacheDir();
        if(cacheDir==null||cacheDir.getUsableSpace()<(128L<<20)+2L*w*h)throw new IOException("融合临时空间不足");
        if(scratch==null){
            File temp=File.createTempFile("rf-stack-",".plane",cacheDir);
            boolean unlinked=false;
            try{
                scratch=new RandomAccessFile(temp,"rw");
                Files.delete(temp.toPath());unlinked=true;
            }finally{if(!unlinked){close();temp.delete();}}
        }
        long bytes=2L*w*h,start=bytes*count;
        FileChannel file=scratch.getChannel();
        ByteBuffer compact=cache==null?null:cache.take(image);
        if(compact!=null){
            // Already unpacked for DngCreator on this same writer thread.
            writePlane(file,compact,w,h,2*w,16,count,null,()->cancelled);
        }else{
            int stride=plane.getRowStride();
            if(block==null&&(bits!=16||stride!=2*w))block=ByteBuffer.allocateDirect(2*w*64);
            writePlane(file,plane.getBuffer(),w,h,stride,bits,count,block,()->cancelled);
        }
        return file.map(FileChannel.MapMode.READ_ONLY,start,bytes);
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
    PortableHdrMerge.Frame read(Image image,CaptureResult r,int index)throws Exception{
        check();
        if(index!=count||index<0||index>=frames.length||image==null||r==null||image.getFormat()!=format||
            image.getWidth()!=w||image.getHeight()!=h)throw new IOException("RAW 帧序、尺寸或元数据异常");
        Long time=r.get(CaptureResult.SENSOR_EXPOSURE_TIME),stamp=r.get(CaptureResult.SENSOR_TIMESTAMP);
        Integer iso=r.get(CaptureResult.SENSOR_SENSITIVITY);
        if(time==null||iso==null||stamp==null||stamp!=image.getTimestamp()||index>0&&stamp<=frames[index-1].stamp)
            throw new IOException("拍摄参数缺失、乱序或与原片不匹配");
        int bits=format==ImageFormat.RAW10?10:format==ImageFormat.RAW12?12:16;
        Image.Plane[] planes=image.getPlanes();
        if(planes.length!=1||bits==16&&planes[0].getPixelStride()!=2)throw new IOException("RAW 平面异常");
        float[] black=r.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL);
        Integer white=r.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL);
        if(white==null)white=info.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL);
        if(black==null){
            BlackLevelPattern pattern=info.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN);
            if(pattern==null)throw new IOException("缺少 RAW 黑电平");
            int[] fixed=new int[4];pattern.copyTo(fixed,0);
            black=new float[]{fixed[0],fixed[1],fixed[2],fixed[3]};
        }
        PackedBayer.checkLevels(bits,white==null?0:white,black);
        // Use a single white balance and colour matrix across the bracket.
        if(index==0)color.read(info,cfa,r);
        return new PortableHdrMerge.Frame(stage(image,planes[0],bits),black,white,stamp,time,iso);
    }
    void add(Image image,CaptureResult r,int index)throws Exception{
        PortableHdrMerge.Frame frame=read(image,r,index);
        if(index>0)frame.verify(frames[0],index);
        frames[count++]=frame;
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
        boolean shift="shift".equals(prefix);
        try{
            if(preview==null)throw new IOException("内存不足");
            if(shift){
                if(preview.failure!=null)throw new IOException(preview.failure);
                if(preview.width!=2*w||preview.height!=2*h||!preview.complete())
                    throw new IOException("全分辨率 JPEG 条带不完整");
            }
            check();
            Uri uri=publish(preview);
            report.put("galleryUri",uri.toString()).put("jpegWidth",preview.width).put("jpegHeight",preview.height);
            return label+" · 合成 DNG 与相册 JPEG 已保存"+(shift?" · "+preview.width+"×"+preview.height:"");
        }catch(Exception|OutOfMemoryError e){
            report.put(prefix+"PreviewError",e.toString());
            if(shift){
                String why=e instanceof OutOfMemoryError?"内存不足":e.getMessage();
                if(why==null||why.isEmpty())why="编码或相册写入失败";
                return label+" · 合成 DNG 已保存，未发布全分辨率 JPEG · "+why;
            }
            return label+" · 合成 DNG 已保存，未发布 JPEG";
        }
    }
    private Uri publish(PortableHdrMerge.Preview p)throws Exception{
        ContentResolver resolver=context.getContentResolver();
        String[] args={context.getPackageName(),ALBUM};
        ContentValues v=new ContentValues();
        v.put(DISPLAY_NAME,dir.getName()+".jpg");v.put(MIME_TYPE,"image/jpeg");
        v.put(RELATIVE_PATH,ALBUM);v.put(DATE_TAKEN,wall);v.put(IS_PENDING,1);
        Uri uri=resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),v);
        if(uri==null)throw new IOException("无法创建相册照片");
        boolean complete=false;
        try{
            try(OutputStream out=resolver.openOutputStream(uri,"w")){
                if(out==null)throw new IOException("无法写入相册");
                ShiftPlan.OrientedJpeg stream=new ShiftPlan.OrientedJpeg(out,orientation);
                YuvImage image=new YuvImage(p.nv21,ImageFormat.NV21,p.width,p.height,null);
                if(!image.compressToJpeg(new Rect(0,0,p.width,p.height),96,stream))throw new IOException("JPEG 编码失败");
                stream.flush();
            }
            BitmapFactory.Options options=new BitmapFactory.Options();options.inJustDecodeBounds=true;
            try(InputStream in=resolver.openInputStream(uri)){BitmapFactory.decodeStream(in,null,options);}
            if(options.outWidth!=p.width||options.outHeight!=p.height)throw new IOException("JPEG 尺寸不符");
            try(InputStream in=resolver.openInputStream(uri)){
                if(in==null||new ExifInterface(in).getAttributeInt(ExifInterface.TAG_ORIENTATION,0)!=orientation)
                    throw new IOException("JPEG 方向不符");
            }
            check();
            v.clear();v.put(IS_PENDING,0);
            if(resolver.update(uri,v,PENDING,args)!=1)throw new IOException("相册发布失败");
            complete=true;
            return uri;
        }finally{
            if(!complete)try{resolver.delete(uri,PENDING,args);}catch(RuntimeException ignored){}
        }
    }
    /** Called on the owner after all rendering workers have exited. cancel()
     * only sets a flag and must never invalidate a mapping in use. */
    @Override public void close(){
        Arrays.fill(frames,null);count=-1;block=null;
        if(cache!=null){cache.clear();cache=null;}
        if(scratch!=null){
            // Reclaim even a multi-gigabyte scratch file immediately, without
            // waiting for the VM to collect the now unreachable read-only views.
            try{scratch.setLength(0);}catch(IOException ignored){}
            try{scratch.close();}catch(IOException ignored){}
            scratch=null;
        }
    }
}
