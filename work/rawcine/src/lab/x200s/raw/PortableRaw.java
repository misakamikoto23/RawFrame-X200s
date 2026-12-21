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
                        ByteBuffer pixels;
                        try{pixels=b.unpack();}
                        catch(OutOfMemoryError e){throw new IOException("DNG 解包内存不足",e);}
                        dng.writeByteBuffer(out,new Size(b.width,b.height),pixels,0L);
                    }
                }
                if(out.getChannel().size()<2L*b.width*b.height)
                    throw new IOException("系统未写完 DNG 数据");
            });
            return b.bits==16?"RAW_SENSOR · DNG":"RAW"+b.bits+" · DNG";
        }catch(RuntimeException e){
            throw new IOException("系统 DNG 写入失败 · "+e.getClass().getSimpleName(),e);
        }
    }

    static void original(File destination,Image image)throws IOException{
        try{
            PackedBayer b=plane(image);
            publish(destination,out->{
                b.original(out.getChannel());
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
