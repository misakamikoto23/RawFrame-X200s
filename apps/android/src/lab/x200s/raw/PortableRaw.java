package lab.x200s.raw;

import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.DngCreator;
import android.hardware.camera2.params.BlackLevelPattern;
import android.media.Image;
import android.util.Size;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;

/** Portable single-frame writer. The caller owns Image and any fallback sidecar. */
final class PortableRaw {
    private PortableRaw(){}

    /** One per serial burst writer. Only the exact Image that produced a
     * compact DNG plane may reuse its pixels for HDR or super-resolution.
     * Retain the allocation, never the previous frame's validity. */
    static final class Cache {
        private ByteBuffer pixels,block;
        private Image owner;
        private long timestamp;
        void invalidate(){owner=null;}
        void clear(){invalidate();pixels=null;block=null;}
        private ByteBuffer unpack(Image image,PackedBayer plane)throws IOException{
            invalidate();
            long bytes=2L*plane.width*plane.height;
            if(bytes>Integer.MAX_VALUE)throw new IOException("RAW 数据超过 DNG 缓冲区上限");
            if(pixels==null||pixels.capacity()!=bytes)pixels=ByteBuffer.allocateDirect((int)bytes);
            plane.unpackTo(pixels);
            timestamp=image.getTimestamp();
            owner=image;
            // DngCreator may rewind the buffer. Give it a separate view.
            return pixels.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN);
        }
        ByteBuffer take(Image image){
            boolean valid=owner!=null&&owner==image&&timestamp==image.getTimestamp();
            invalidate();
            return valid?pixels.duplicate():null;
        }
        private ByteBuffer scratch(PackedBayer plane){
            if(plane.rowBytes==plane.stride)return null;
            if(block==null)try{block=ByteBuffer.allocateDirect(512*1024);}
            catch(OutOfMemoryError unavailable){return null;}
            return block;
        }
    }

    private static PackedBayer plane(Image image)throws IOException{
        if(image==null)throw new IOException("缺少 RAW 图像");
        int bits;
        switch(image.getFormat()){
            case ImageFormat.RAW_SENSOR:bits=16;break;
            case ImageFormat.RAW10:bits=10;break;
            case ImageFormat.RAW12:bits=12;break;
            default:throw new IOException("无法读取该 RAW 格式");
        }
        Image.Plane[] planes=image.getPlanes();
        if(planes.length!=1||bits==16&&planes[0].getPixelStride()!=2)
            throw new IOException("RAW 平面或像素跨度异常");
        return new PackedBayer(planes[0].getBuffer(),image.getWidth(),image.getHeight(),
                               planes[0].getRowStride(),bits);
    }

    private static void checkLevels(CameraCharacteristics info,CaptureResult result,int bits)throws IOException{
        if(info==null||result==null)throw new IOException("缺少 RAW 拍摄参数");
        Integer white=result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL);
        if(white==null)white=info.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL);
        float[] black=result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL);
        if(black==null){
            BlackLevelPattern pattern=info.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN);
            if(pattern==null)throw new IOException("缺少 RAW 黑电平");
            int[] levels=new int[4];pattern.copyTo(levels,0);
            black=new float[]{levels[0],levels[1],levels[2],levels[3]};
        }
        PackedBayer.checkLevels(bits,white==null?0:white,black);
    }

    static String write(File destination,Image image,CameraCharacteristics info,
                        CaptureResult result,int exifOrientation)throws IOException{
        return write(destination,image,info,result,exifOrientation,new Cache());
    }
    static String write(File destination,Image image,CameraCharacteristics info,
                        CaptureResult result,int exifOrientation,Cache cache)throws IOException{
        cache.invalidate();
        try{
            if(exifOrientation<1||exifOrientation>8)throw new IOException("DNG 方向无效");
            PackedBayer b=plane(image);
            checkLevels(info,result,b.bits);
            publish(destination,out->{
                try(DngCreator dng=new DngCreator(info,result)){
                    dng.setOrientation(exifOrientation);
                    ByteBuffer src=image.getPlanes()[0].getBuffer();
                    // DngCreator.writeImage assumes a zero offset and may require all
                    // padding on the final row. Otherwise use a compact 16-bit copy.
                    if(b.bits==16&&src.position()==0&&src.remaining()>=(long)b.stride*b.height){
                        int limit=src.limit();
                        try{dng.writeImage(out,image);}
                        finally{src.limit(limit);src.position(0);}
                    }else{
                        ByteBuffer pixels=cache.unpack(image,b);
                        dng.writeByteBuffer(out,new Size(b.width,b.height),pixels,0L);
                    }
                }
                if(out.getChannel().size()<2L*b.width*b.height)
                    throw new IOException("系统未写完 DNG 数据");
            });
            return b.bits==16?"RAW_SENSOR · DNG":"RAW"+b.bits+" · DNG";
        }catch(OutOfMemoryError e){
            // DngCreator itself may need a large native allocation. Preserve
            // the original packed bytes even if the DNG cannot be emitted.
            cache.clear();
            throw new IOException("DNG 写入内存不足",e);
        }catch(RuntimeException e){
            throw new IOException("系统 DNG 写入失败 · "+e.getClass().getSimpleName(),e);
        }
    }

    static void original(File destination,Image image)throws IOException{
        original(destination,image,new Cache());
    }
    static void original(File destination,Image image,Cache cache)throws IOException{
        try{
            PackedBayer b=plane(image);
            publish(destination,out->{
                b.original(out.getChannel(),cache.scratch(b));
                if(out.getChannel().size()!=(long)b.rowBytes*b.height)
                    throw new IOException("RAW 原始文件长度不匹配");
            });
        }catch(RuntimeException e){
            throw new IOException("RAW 原始文件写入失败",e);
        }
    }

    private interface Writer {void write(FileOutputStream out)throws IOException;}

    private static void publish(File destination,Writer writer)throws IOException{
        File parent=destination.getAbsoluteFile().getParentFile();
        if(parent==null||!parent.isDirectory())throw new IOException("RAW 保存目录不可用");
        if(!Files.notExists(destination.toPath(),LinkOption.NOFOLLOW_LINKS))throw new IOException("原片已存在");
        File pending=File.createTempFile(".rf-raw-",".part",parent);
        boolean complete=false;
        try{
            try(FileOutputStream out=new FileOutputStream(pending)){
                writer.write(out);
                out.getChannel().force(true);
            }
            synchronized(PortableRaw.class){
                if(!Files.notExists(destination.toPath(),LinkOption.NOFOLLOW_LINKS))throw new IOException("原片已存在");
                Files.move(pending.toPath(),destination.toPath(),StandardCopyOption.ATOMIC_MOVE);
                complete=true;
            }
        }finally{
            if(!complete)Files.deleteIfExists(pending.toPath());
        }
    }
}
