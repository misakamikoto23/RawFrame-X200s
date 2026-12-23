package lab.x200s.raw;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.Range;
import android.util.Size;
import android.view.Surface;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import static android.media.MediaFormat.*;
import static android.provider.MediaStore.MediaColumns.*;

/** Camera2 video sink. SDR/Log use MediaRecorder, HLG10 has its own Main10 codec path. */
final class PortableVideo {
    static final class Option {
        final int width,height,fps,bitrate;
        final boolean hevc,hlg;
        final Range<Integer> aeRange;
        Option(VideoChoice c){
            width=c.width;height=c.height;fps=c.fps;bitrate=c.bitrate;hevc=c.hevc;hlg=false;
            aeRange=new Range<>(c.ae.low,c.ae.high);
        }
        /** Called only after PortableHlg has matched the lens and a Main10 encoder. */
        Option(Option geometry,int hlgBitrate){
            width=geometry.width;height=geometry.height;fps=geometry.fps;aeRange=geometry.aeRange;
            bitrate=hlgBitrate;hevc=true;hlg=true;
        }
        String label(){
            String size=width==3840&&height==2160?"4K":width==1920&&height==1080?"1080p":
                    width==1280&&height==720?"720p":width+"×"+height;
            return (hlg?"HDR HLG10 · HEVC":hevc?"HEVC":"H.264")+" · "+size+" · 目标 "+fps+" fps";
        }
    }

    private static final class Encoder {
        final boolean hevc;
        final MediaCodecInfo.VideoCapabilities video;
        Encoder(boolean hevc,MediaCodecInfo.VideoCapabilities video){
            this.hevc=hevc;this.video=video;
        }
    }
    private static List<Encoder> encoders(){
        List<Encoder> list=new ArrayList<>();
        MediaCodecInfo[] codecs;
        try{codecs=new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();}
        catch(RuntimeException e){return list;}
        for(MediaCodecInfo codec:codecs)try{
            if(!codec.isEncoder()||codec.isAlias())continue;
            for(String type:codec.getSupportedTypes())try{
                boolean hevc=MIMETYPE_VIDEO_HEVC.equalsIgnoreCase(type);
                if(!hevc&&!MIMETYPE_VIDEO_AVC.equalsIgnoreCase(type))continue;
                MediaCodecInfo.CodecCapabilities caps=codec.getCapabilitiesForType(type);
                boolean surface=false;
                for(int f:caps.colorFormats)if(f==MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)surface=true;
                if(!surface)continue;
                if(hevc){
                    boolean main=false;
                    for(MediaCodecInfo.CodecProfileLevel p:caps.profileLevels)
                        if(p.profile==MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)main=true;
                    if(!main)continue;
                }
                MediaCodecInfo.VideoCapabilities video=caps.getVideoCapabilities();
                if(video!=null)list.add(new Encoder(hevc,video));
            }catch(RuntimeException ignored){} // A broken HEVC declaration must not disable AVC.
        }catch(RuntimeException ignored){}
        return list;
    }
    static List<Option> options(CameraCharacteristics c){
        List<Option> out=new ArrayList<>();
        List<VideoChoice.Mode> modes=new ArrayList<>();
        List<VideoChoice.Rate> rates=new ArrayList<>();
        try{
            StreamConfigurationMap map=c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Range<Integer>[] ae=c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            if(map==null||ae==null)return out;
            Size[] sizes=map.getOutputSizes(MediaRecorder.class);
            if(sizes==null)return out;
            for(Size s:sizes)if(s!=null){
                long min=0;
                try{min=map.getOutputMinFrameDuration(MediaRecorder.class,s);}
                catch(RuntimeException ignored){}
                modes.add(new VideoChoice.Mode(s.getWidth(),s.getHeight(),min));
            }
            for(Range<Integer> r:ae)if(r!=null)rates.add(new VideoChoice.Rate(r.getLower(),r.getUpper()));
        }catch(RuntimeException e){return out;}
        final List<Encoder> codecs=encoders();
        VideoChoice.Probe probe=(hevc,w,h,fps,target)->{
            for(Encoder enc:codecs)if(enc.hevc==hevc)try{
                if(enc.video.areSizeAndRateSupported(w,h,fps))
                    return enc.video.getBitrateRange().clamp(target);
            }catch(RuntimeException ignored){}
            return 0;
        };
        for(VideoChoice chosen:VideoChoice.options(modes,rates,probe))out.add(new Option(chosen));
        return out;
    }

    private static final String FOLDER="Movies/RawFrame/";
    private static final String OWN_PENDING=IS_PENDING+"=1 AND "+OWNER_PACKAGE_NAME+"=? AND "+RELATIVE_PATH+"=?";
    private final ContentResolver resolver;
    private final String[] ownership;
    private final Option option;
    private Uri pending;
    private ParcelFileDescriptor file;
    private MediaRecorder recorder;
    private PortableHlg hdr;
    private int target,range;
    private Surface input;
    private boolean started;

    @SuppressWarnings("deprecation")
    PortableVideo(Context app,Option opt,int rotationDegrees,String id)throws Exception{
        if(id==null||!id.matches("[A-Za-z0-9_-]{1,120}")||rotationDegrees%90!=0)
            throw new IOException("无效的录像名称或方向");
        option=opt;target=opt.bitrate;
        Context context=app.getApplicationContext();
        resolver=context.getContentResolver();
        ownership=new String[]{context.getPackageName(),FOLDER};
        boolean ready=false;
        try{
            ContentValues values=new ContentValues();
            values.put(DISPLAY_NAME,id+".mp4");
            values.put(MIME_TYPE,"video/mp4");
            values.put(RELATIVE_PATH,FOLDER);
            values.put(IS_PENDING,1);
            pending=resolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),values);
            if(pending==null)throw new IOException("无法创建相册视频");
            file=resolver.openFileDescriptor(pending,"rw");
            if(file==null)throw new IOException("无法打开录像文件");
            int rotation=Math.floorMod(rotationDegrees,360);
            if(opt.hlg){
                hdr=new PortableHlg(opt,file.getFileDescriptor(),rotation);
                input=hdr.surface();
                target=hdr.bitrate();
            }else{
                recorder=Build.VERSION.SDK_INT>=31?new MediaRecorder(context):new MediaRecorder();
                recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
                recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
                recorder.setVideoEncoder(opt.hevc?MediaRecorder.VideoEncoder.HEVC:MediaRecorder.VideoEncoder.H264);
                recorder.setVideoSize(opt.width,opt.height);
                recorder.setVideoFrameRate(opt.fps);
                recorder.setVideoEncodingBitRate(opt.bitrate);
                recorder.setOrientationHint(rotation);
                recorder.setOutputFile(file.getFileDescriptor());
                recorder.prepare();
                input=recorder.getSurface();
            }
            if(input==null||!input.isValid())throw new IOException("录像输入表面不可用");
            ready=true;
        }finally{if(!ready)discard();}
    }
    Surface surface(){return input;}
    int bitrate(){return target;}
    int colorRange(){return range;}
    String error(){return hdr==null?"":hdr.error();}
    void start()throws Exception{
        if(started||recorder==null&&hdr==null)throw new IOException("录像状态异常");
        if(hdr!=null){hdr.start();started=true;return;}
        try{recorder.start();started=true;}
        catch(RuntimeException e){discard();throw e;}
    }
    private void verify()throws IOException{
        MediaExtractor ex=new MediaExtractor();
        try{
            ex.setDataSource(file.getFileDescriptor());
            int track=-1;
            for(int i=0;i<ex.getTrackCount();i++){
                MediaFormat f=ex.getTrackFormat(i);
                String mime=f.getString(KEY_MIME);
                if(mime==null)continue;
                if(mime.startsWith("audio/"))throw new IOException("意外的音频轨");
                if(!mime.startsWith("video/"))continue;
                if(track!=-1||!(option.hevc?MIMETYPE_VIDEO_HEVC:MIMETYPE_VIDEO_AVC).equalsIgnoreCase(mime))
                    throw new IOException("录像编码与所选格式不符");
                if(f.getInteger(KEY_WIDTH,0)!=option.width||f.getInteger(KEY_HEIGHT,0)!=option.height)
                    throw new IOException("录像尺寸与所选格式不符");
                if(option.hlg)PortableHlg.verify(f,option.width,option.height);
                range=f.getInteger(KEY_COLOR_RANGE,0);
                track=i;
            }
            if(track<0)throw new IOException("缺少视频轨");
            ex.selectTrack(track);
            if(ex.getSampleTrackIndex()!=track||ex.getSampleSize()<=0||
                    (ex.getSampleFlags()&MediaExtractor.SAMPLE_FLAG_SYNC)==0)
                throw new IOException("缺少可用的首个关键帧");
        }finally{ex.release();}
    }
    Uri finish()throws Exception{
        try{
            if(!started||recorder==null&&hdr==null)throw new IOException("尚未开始录像");
            started=false;
            if(hdr!=null)hdr.finish();
            else recorder.stop();
            release();
            verify();
            file.close();file=null;
            ContentValues values=new ContentValues();
            values.put(IS_PENDING,0);
            if(resolver.update(pending,values,OWN_PENDING,ownership)!=1)throw new IOException("无法发布相册视频");
            Uri saved=pending;pending=null;
            return saved;
        }finally{discard();}
    }
    private void release(){
        if(hdr!=null){
            hdr.close();hdr=null;
            input=null; // LogEncoder owns this input surface.
        }
        if(recorder!=null){
            try{recorder.release();}catch(RuntimeException ignored){}
            recorder=null;
        }
        if(input!=null){
            try{input.release();}catch(RuntimeException ignored){}
            input=null;
        }
    }
    void discard(){
        started=false;
        release();
        if(file!=null){
            try{file.close();}catch(IOException ignored){}
            file=null;
        }
        if(pending!=null){
            // Only this exact still-pending row can be removed, never a published movie.
            try{resolver.delete(pending,OWN_PENDING,ownership);}catch(RuntimeException ignored){}
            pending=null;
        }
    }
}
