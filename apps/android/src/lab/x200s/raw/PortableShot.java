package lab.x200s.raw;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.params.BlackLevelPattern;
import android.media.Image;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;
import org.json.JSONObject;
import static android.provider.MediaStore.MediaColumns.*;

/** Ordered, single-worker disk sink. Image lifetime and the history write lease belong to the caller. */
final class PortableShot {
    private static final String PHOTOS="Pictures/RawFrame/";
    private static final String OWN_PENDING=IS_PENDING+"=1 AND "+OWNER_PACKAGE_NAME+"=? AND "+RELATIVE_PATH+"=?";
    private static final long RESERVE=CaptureBudget.RESERVE;
    private final Context context;
    private final CameraCharacteristics camera;
    private final int format,width,height,orientation;
    private final String name,id;
    private final File dir;
    private final long wall=System.currentTimeMillis();
    private final JSONObject report=new JSONObject();
    private final FileOutputStream csv;
    private boolean closed;
    private int fallbackCount;
    private long bytesTotal,firstNs,lastNs;
    volatile int saved;
    long captureElapsedMs;
    private final PortableRaw.Cache cache=new PortableRaw.Cache();
    private long maxIntervalNs;
    private int intervals,focusSamples,movingFrames;
    private float closest,furthest;
    void queueInfo(int speed,int depth,long minNs,long stallNs,String fallback)throws Exception{
        report.put("burstDepth",depth).put("rawMinFrameNs",minNs).put("rawStallNs",stallNs);
        if(format!=ImageFormat.JPEG)
            report.put("burstSpeed",speed==RawWindow.SERIAL?"serial":speed==RawWindow.FAST?"fast":"auto");
        if(fallback!=null&&!fallback.isEmpty())report.put("burstFallback",fallback);
    }
    String rate(){
        if(intervals<1||intervals!=saved-1||lastNs<=firstNs)return "";
        return String.format(Locale.US,"%.1f fps · %.1f ms",intervals*1e9/(lastNs-firstNs),
            (lastNs-firstNs)/1e6/intervals);
    }

    private FusionInputs inputs;
    private String inputError;
    private String lastName;
    private long lastBytes;
    volatile ShiftMotion motion;
    void beginShift(DeviceCatalog.Lens lens,int count,int stops,android.os.Handler handler)throws Exception{
        report.put("mode",count==ShiftBracket.HDR?"HDR_SHIFT":"SHIFT").put("shiftTarget",count);
        if(count==ShiftBracket.HDR)report.put("bracketStops",stops).put("bracketEv",new org.json.JSONArray(ShiftBracket.order(stops)));
        MovieTake.json(dir,"capture.json",report);
        inputs=new FusionInputs(camera,report);
        try{
            CameraCharacteristics logical=lens.physical==null?camera:
                context.getSystemService(CameraManager.class).getCameraCharacteristics(lens.id);
            motion=new ShiftMotion(context,dir,logical,camera,lens.physical==null?lens.id:lens.physical,handler);
            motion.start();
        }catch(Exception e){report.put("motionError",describe(e));}
    }
    CaptureRequest request(CaptureRequest.Builder b,boolean ois){
        if(motion==null||!ois)return b.build();
        motion.request(b,true);
        try{return b.build();}finally{motion.request(b,false);}
    }
    // Sensor events and optional OIS metadata stay on the Camera2 looper.
    void motionFrame(int index,CaptureResult data,TotalCaptureResult total){
        if(motion!=null)motion.onFrame(index,data,total);
    }
    void recordInput(CaptureResult data,ShiftBracket plan)throws Exception{
        if(inputs==null||inputError!=null)return;
        try{
            if(!report.has("shiftTarget")){
                Long t=get(data,CaptureResult.SENSOR_EXPOSURE_TIME);
                Integer iso=get(data,CaptureResult.SENSOR_SENSITIVITY);
                if(t==null||iso==null||!plan.accept(saved-1,saved-1,t,iso))
                    throw new IOException("镜头未按设定的快门与 ISO 曝光");
            }
            inputs.add(data,lastName,lastBytes,lastNs,saved-1);
            report.put("saved",saved);
            if(saved==report.optInt("shiftTarget",3)){
                // A process death between the last write and service start must be retryable.
                csv.getFD().sync();
                report.put("fusionState","queued");
                MovieTake.json(dir,"capture.json",report);
            }
        }catch(Exception e){
            inputError=PortableCamera.why(e);
            if(report.has("shiftTarget"))throw e;
        }
    }
    private void finishMotion(){
        if(motion==null)return;
        try{motion.stop();report.put("motion",motion.finish());}
        catch(Exception ignored){}
        motion=null;
    }
    void beginHdr()throws Exception{
        report.put("mode","HDR3").put("bracketEv",new org.json.JSONArray(new int[]{0,-1,1}));
        if(dir.getUsableSpace()<RESERVE+CaptureBudget.hdr((long)width*height))
            throw new IOException("HDR 空间不足，请腾出空间后再拍");
        inputs=new FusionInputs(camera,report);
    }

    String enqueue()throws Exception{
        if(inputError!=null)throw new IOException(inputError);
        if(!"queued".equals(report.optString("fusionState")))throw new IOException("融合输入不完整");
        finish("");
        return FusionService.submit(context,id);
    }

    PortableShot(Context app,CameraCharacteristics c,String cameraId,int format,int width,
                 int height,int rotationDegrees)throws Exception{
        if(width<1||height<1||(long)width*height>Integer.MAX_VALUE||rotationDegrees%90!=0)
            throw new IOException("照片尺寸或方向无效");
        switch(format){
            case ImageFormat.RAW_SENSOR:name="RAW_SENSOR";break;
            case ImageFormat.RAW10:name="RAW10";break;
            case ImageFormat.RAW12:name="RAW12";break;
            case ImageFormat.JPEG:name="JPEG";break;
            default:throw new IOException("不支持该照片格式");
        }
        context=app.getApplicationContext();camera=c;
        this.format=format;this.width=width;this.height=height;
        orientation=CinemaDng.orientation(rotationDegrees);
        File root=Take.root(context);
        if(root.getUsableSpace()<RESERVE+(format==ImageFormat.JPEG?0:2L*width*height))
            throw new IOException("空间不足，至少预留 256 MiB");
        id=new SimpleDateFormat("'PORT_'yyyyMMdd_HHmmss_SSS",Locale.US).format(new Date(wall));
        dir=new File(root,id);
        if(!dir.mkdir())throw new IOException("无法新建拍摄目录");
        Files.write(new File(dir,".rawframe").toPath(),id.getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE);
        report.put("schemaVersion","1.0.0").put("coreVersion",FusionJob.CORE_VERSION).put("platform","android")
                .put("version","1.18.0").put("id",id).put("cameraId",cameraId).put("device",Build.MODEL)
                .put("createdAtMs",wall)
                .put("format",name).put("imageFormat",format).put("width",width).put("height",height)
                .put("rotationDegrees",Math.floorMod(rotationDegrees,360)).put("exifOrientation",orientation)
                .put("saved",0).put("stage","capturing").put("frames","frames.csv");
        if(format!=ImageFormat.JPEG){
            int bits=format==ImageFormat.RAW10?10:format==ImageFormat.RAW12?12:16;
            report.put("rawRowBytes",(long)width*bits/8).put("rawStorageBits",bits)
                .put("rawLayout",bits==16?"RAW_SENSOR, little-endian words, no padding":
                        "Android ImageFormat."+name+", packed rows, no padding");
            // Preserve reported calibrations for a native .raw fallback. Never invent missing values.
            if(c!=null)try{
                Integer patternId=c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT);
                if(patternId!=null&&patternId>=0&&patternId<=3)report.put("cfa",patternId);
                else if(patternId!=null)report.put("nonBayerArrangement",patternId);
                Integer white=c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL);
                if(white!=null&&white>0)report.put("whiteLevel",white);
                BlackLevelPattern pattern=c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN);
                if(pattern!=null){
                    int[] black=new int[4];pattern.copyTo(black,0);
                    report.put("blackLevel",new org.json.JSONArray(black));
                }
                report.put("colorTransform1",c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1))
                      .put("colorTransform2",c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2))
                      .put("illuminant1",c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1))
                      .put("illuminant2",c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2));
            }catch(RuntimeException e){report.put("calibrationError",describe(e));}
        }
        MovieTake.json(dir,"capture.json",report);
        csv=new FileOutputStream(new File(dir,"frames.csv"));
        try{
            csv.write(("index,file,image_timestamp_ns,metadata_timestamp_ns,metadata_available,iso,exposure_ns,"+
                "frame_duration_ns,source_row_stride,source_pixel_stride,dynamic_white,dynamic_black,"+
                "wb_gains,neutral_color,storage,bytes,dng_error,af_mode,af_state,focus_diopters,lens_state\n").getBytes(StandardCharsets.UTF_8));
        }catch(IOException e){csv.close();throw e;}
    }
    private static String describe(Exception e){
        String reason=e.getClass().getSimpleName()+(e.getMessage()==null?"":" · "+e.getMessage());
        Throwable cause=e.getCause();
        if(cause!=null&&cause.getMessage()!=null)reason+=" · "+cause.getMessage();
        return reason;
    }
    private static String quote(String s){
        return "\""+s.replace("\r"," ").replace("\n"," ").replace("\"","\"\"")+"\"";
    }
    private static <T> T get(CaptureResult result,CaptureResult.Key<T> key){
        try{return result==null?null:result.get(key);}
        catch(RuntimeException ignored){return null;}
    }
    private static String value(Object v){
        if(v==null)return "";
        if(v instanceof float[])return Arrays.toString((float[])v);
        if(v instanceof Object[])return Arrays.toString((Object[])v);
        return v.toString();
    }
    private Uri publishJpeg(ByteBuffer source)throws IOException{
        ContentResolver resolver=context.getContentResolver();
        String[] args={context.getPackageName(),PHOTOS};
        ContentValues values=new ContentValues();
        values.put(DISPLAY_NAME,id+".jpg");values.put(MIME_TYPE,"image/jpeg");
        values.put(RELATIVE_PATH,PHOTOS);values.put(DATE_TAKEN,wall);values.put(IS_PENDING,1);
        Uri uri=resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),values);
        if(uri==null)throw new IOException("无法创建相册照片");
        boolean complete=false;
        try{
            try(OutputStream out=resolver.openOutputStream(uri,"w")){
                if(out==null)throw new IOException("无法打开相册照片");
                WritableByteChannel sink=Channels.newChannel(out);
                while(source.hasRemaining())if(sink.write(source)<=0)throw new IOException("JPEG 写入中断");
            }
            BitmapFactory.Options decoded=new BitmapFactory.Options();decoded.inJustDecodeBounds=true;
            try(InputStream stream=resolver.openInputStream(uri)){
                if(stream==null)throw new IOException("无法核对 JPEG");
                BitmapFactory.decodeStream(stream,null,decoded);
            }
            if(!sizeMatches(decoded.outWidth,decoded.outHeight))throw new IOException("JPEG 尺寸不匹配");
            values.clear();values.put(IS_PENDING,0);
            if(resolver.update(uri,values,OWN_PENDING,args)!=1)throw new IOException("无法发布相册照片");
            complete=true;return uri;
        }finally{
            if(!complete)try{resolver.delete(uri,OWN_PENDING,args);}catch(RuntimeException ignored){}
        }
    }
    private boolean sizeMatches(int w,int h){
        return w==width&&h==height||format==ImageFormat.JPEG&&w==height&&h==width;
    }
    String save(Image image,CaptureResult metadata)throws Exception{
        if(closed||saved>=1_000_000||format==ImageFormat.JPEG&&saved>0)throw new IOException("当前拍摄组已结束");
        if(image==null||image.getFormat()!=format||!sizeMatches(image.getWidth(),image.getHeight()))
            throw new IOException("图像与所选格式或尺寸不符");
        Image.Plane[] planes=image.getPlanes();
        if(planes.length!=1)throw new IOException("图像平面数不符");
        boolean jpeg=format==ImageFormat.JPEG;
        long required=jpeg?planes[0].getBuffer().remaining():CaptureBudget.rawFrame((long)width*height);
        if(dir.getUsableSpace()<RESERVE+required)throw new IOException("存储空间不足，已停止拍摄");
        long time=image.getTimestamp();
        Long matched=get(metadata,CaptureResult.SENSOR_TIMESTAMP);
        String error="",storage,fileName;
        long bytes;
        if(jpeg){
            Uri uri=publishJpeg(planes[0].getBuffer().duplicate());
            bytes=required;storage=name;fileName=id+".jpg";
            report.put("galleryUri",uri.toString());
        }else{
            String base=String.format(Locale.US,"RAW_%06d",saved);
            File file=new File(dir,base+".dng");
            try{
                if(metadata==null)throw new IOException("缺少对应拍摄参数");
                if(matched!=null&&matched.longValue()!=time)throw new IOException("图像与拍摄参数时间戳不符");
                storage=PortableRaw.write(file,image,camera,metadata,orientation,cache);
            }catch(IOException e){
                error=describe(e);
                if(!report.has("firstDngError"))report.put("firstDngError",error);
                file=new File(dir,base+".raw");
                try{PortableRaw.original(file,image,cache);}
                catch(IOException rawError){rawError.addSuppressed(e);throw rawError;}
                storage=name+" · 原始 .raw";fallbackCount++;
            }
            fileName=file.getName();bytes=file.length();
        }
        lastName=fileName;lastBytes=bytes;
        int index=saved++;
        if(index==0)firstNs=time;
        else if(time>lastNs){intervals++;maxIntervalNs=Math.max(maxIntervalNs,time-lastNs);}
        lastNs=time;bytesTotal+=bytes;
        Integer iso=get(metadata,CaptureResult.SENSOR_SENSITIVITY);
        Long exposure=get(metadata,CaptureResult.SENSOR_EXPOSURE_TIME);
        Float distance=get(metadata,CaptureResult.LENS_FOCUS_DISTANCE);
        if(distance!=null&&Float.isFinite(distance)&&distance>=0){
            if(focusSamples++==0)closest=furthest=distance;
            closest=Math.max(closest,distance);furthest=Math.min(furthest,distance);
        }
        Integer lensState=get(metadata,CaptureResult.LENS_STATE);
        if(lensState!=null&&lensState==CaptureResult.LENS_STATE_MOVING)movingFrames++;
        String row=index+","+fileName+","+time+","+value(matched)+","+(metadata!=null)+","+
            value(iso)+","+value(exposure)+","+value(get(metadata,CaptureResult.SENSOR_FRAME_DURATION))+","+
            (jpeg?"":planes[0].getRowStride())+","+(jpeg?"":planes[0].getPixelStride())+","+
            value(get(metadata,CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL))+","+
            quote(value(get(metadata,CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)))+","+
            quote(value(get(metadata,CaptureResult.COLOR_CORRECTION_GAINS)))+","+
            quote(value(get(metadata,CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)))+","+
            quote(storage)+","+bytes+","+quote(error)+","+
            value(get(metadata,CaptureResult.CONTROL_AF_MODE))+","+value(get(metadata,CaptureResult.CONTROL_AF_STATE))+","+
            value(distance)+","+value(lensState)+"\n";
        csv.write(row.getBytes(StandardCharsets.UTF_8));
        if(index==0){
            report.put("firstIso",iso).put("firstExposureNs",exposure).put("firstStorage",storage);
            if(!jpeg)report.put("sourceRowStride",planes[0].getRowStride())
                          .put("sourcePixelStride",planes[0].getPixelStride());
        }
        return storage;
    }
    void finish(String issue)throws Exception{
        if(closed)return;
        closed=true;
        cache.clear();
        finishMotion();
        IOException failure=null;
        try{try{csv.getFD().sync();}finally{csv.close();}}
        catch(IOException e){failure=e;report.put("timelineError",describe(e));}
        if(!rate().isEmpty()){
            report.put("captureFps",intervals*1e9/(lastNs-firstNs))
                .put("meanIntervalMs",(lastNs-firstNs)/1e6/intervals).put("maxIntervalMs",maxIntervalNs/1e6);
        }
        if(focusSamples>0)report.put("focusSamples",focusSamples).put("focusMinDiopters",furthest)
            .put("focusMaxDiopters",closest);
        if(movingFrames>0)report.put("lensMovingFrames",movingFrames);
        if(captureElapsedMs>0)report.put("captureElapsedMs",captureElapsedMs);
        report.put("saved",saved).put("rawFallbacks",fallbackCount).put("bytesTotal",bytesTotal)
              .put("firstNs",firstNs).put("lastNs",lastNs).put("issue",issue==null?"":issue)
              .put("stage",saved>0&&failure==null&&(issue==null||issue.isEmpty())?"finished":"interrupted");
        MovieTake.json(dir,"capture.json",report);
        if(failure!=null)throw failure;
    }
}
