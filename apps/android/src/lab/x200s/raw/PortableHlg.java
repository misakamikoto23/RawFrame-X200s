package lab.x200s.raw;

import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.params.DynamicRangeProfiles;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Range;
import android.util.Size;
import android.view.Surface;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import static android.hardware.camera2.CameraCharacteristics.*;
import static android.hardware.camera2.params.DynamicRangeProfiles.HLG10;
import static android.hardware.camera2.params.DynamicRangeProfiles.STANDARD;
import static android.media.MediaFormat.*;

/** Camera2 supplies HLG pixels directly to a hardware HEVC Main10 encoder.
 * The TextureView is an independent SDR stream, never the source of the movie. */
final class PortableHlg implements AutoCloseable {
    // Both entry points check SDK_INT before resolving the Android 13 profile APIs.
    @android.annotation.TargetApi(33)
    private static final class Api33 {
        static boolean supported(CameraCharacteristics c){
            int[] capabilities=c.get(REQUEST_AVAILABLE_CAPABILITIES);
            boolean ten=false;
            if(capabilities!=null)for(int cap:capabilities)
                if(cap==REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT)ten=true;
            if(!ten)return false;
            DynamicRangeProfiles profiles=c.get(REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES);
            return profiles!=null&&profiles.getSupportedProfiles().contains(HLG10)
                &&profiles.getSupportedProfiles().contains(STANDARD)
                &&mixed(profiles.getProfileCaptureRequestConstraints(STANDARD),
                         profiles.getProfileCaptureRequestConstraints(HLG10));
        }
        static void apply(OutputConfiguration display,OutputConfiguration recorder){
            display.setDynamicRangeProfile(STANDARD);
            recorder.setDynamicRangeProfile(HLG10);
        }
    }

    // An empty set means unrestricted. Some devices only permit matching profiles.
    static boolean mixed(Set<Long> standard,Set<Long> hdr){
        return standard!=null&&hdr!=null&&(standard.isEmpty()||standard.contains(HLG10))
                &&(hdr.isEmpty()||hdr.contains(STANDARD));
    }
    static void configure(CameraCharacteristics c,OutputConfiguration display,
                          OutputConfiguration recorder)throws IOException{
        try{
            if(Build.VERSION.SDK_INT<33||!Api33.supported(c))
                throw new IOException("该镜头不支持 HLG10 与 SDR 取景同时输出");
            Api33.apply(display,recorder);
        }catch(RuntimeException|LinkageError e){throw new IOException("无法配置 HLG10 输出",e);}
    }
    private static List<MediaCodecInfo.VideoCapabilities> main10(){
        List<MediaCodecInfo.VideoCapabilities> out=new ArrayList<>();
        for(MediaCodecInfo item:new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos())try{
            if(!item.isEncoder()||item.isAlias()||!item.isHardwareAccelerated()
                    ||!Arrays.asList(item.getSupportedTypes()).contains(MIMETYPE_VIDEO_HEVC))continue;
            MediaCodecInfo.CodecCapabilities caps=item.getCapabilitiesForType(MIMETYPE_VIDEO_HEVC);
            boolean surface=false,ten=false;
            for(int color:caps.colorFormats)surface|=color==MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface;
            for(MediaCodecInfo.CodecProfileLevel pl:caps.profileLevels)
                ten|=pl.profile==MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10;
            if(surface&&ten&&caps.getVideoCapabilities()!=null)out.add(caps.getVideoCapabilities());
        }catch(RuntimeException ignored){}
        return out;
    }
    static List<PortableVideo.Option> options(CameraCharacteristics c,List<PortableVideo.Option> sdr){
        List<PortableVideo.Option> out=new ArrayList<>();
        if(Build.VERSION.SDK_INT<33||sdr.isEmpty())return out;
        try{
            if(!Api33.supported(c))return out;
            StreamConfigurationMap map=c.get(SCALER_STREAM_CONFIGURATION_MAP);
            Size[] sizes=map==null?null:map.getOutputSizes(MediaCodec.class);
            if(sizes==null)return out;
            List<MediaCodecInfo.VideoCapabilities> encoders=main10();
            Set<Size> available=new HashSet<>(Arrays.asList(sizes));
            // Reuse only camera geometry/rate, never infer HDR from an SDR encoder.
            for(PortableVideo.Option opt:sdr){
                Size size=new Size(opt.width,opt.height);
                if(!available.contains(size))continue;
                long ns;
                try{ns=map.getOutputMinFrameDuration(MediaCodec.class,size);}
                catch(RuntimeException ignored){continue;}
                if(ns>0&&opt.fps>1_001_000_030L/ns)continue;
                for(MediaCodecInfo.VideoCapabilities video:encoders)try{
                    if(!video.areSizeAndRateSupported(opt.width,opt.height,opt.fps))continue;
                    Range<Integer> range=video.getBitrateRange();
                    int bps=LogBitrate.AUTO.resolve(opt.width,opt.height,opt.fps,range.getLower(),range.getUpper());
                    if(bps<=0)continue;
                    out.add(new PortableVideo.Option(opt,bps));
                    available.remove(size);
                    break;
                }catch(RuntimeException ignored){}
            }
        }catch(RuntimeException|LinkageError ignored){} // A broken profile must not disable SDR.
        return out;
    }

    // All operations run on PortableCamera's worker looper, including codec drain and close.
    private final Handler handler=new Handler(Looper.myLooper());
    private final LogEncoder encoder;
    private IOException failure;
    private final Runnable pump=this::drain;
    PortableHlg(PortableVideo.Option opt,FileDescriptor fd,int rotation)throws Exception{
        if(Build.VERSION.SDK_INT<33||!opt.hlg)throw new IOException("当前格式不支持 HLG10");
        // Surface input, BT.2020 limited, HLG transfer. No P010 CPU copy or JNI dependency.
        encoder=new LogEncoder(opt.width,opt.height,opt.fps,true);
        boolean ready=false;
        try{
            encoder.startFile(fd,rotation);
            if(!handler.post(pump))throw new IOException("HLG10 工作线程不可用");
            ready=true;
        }finally{if(!ready)close();}
    }
    Surface surface(){return encoder.surface();}
    int bitrate(){return encoder.requestedBps();}
    String error(){return failure==null?"":failure.getMessage();}
    private void drain(){
        try{
            encoder.drain();
            if(!handler.postDelayed(pump,10))throw new IOException("工作线程已退出");
        }catch(Exception e){failure=new IOException("HLG10 编码中断 · "+e.getMessage(),e);}
    }
    // The encoder is already running when Camera2 queues its first frame.
    void start()throws IOException{if(failure!=null)throw failure;}
    void finish()throws Exception{
        handler.removeCallbacks(pump);
        if(failure!=null)throw failure;
        if(!encoder.finish().optBoolean("valid"))throw new IOException("Main10 编码帧或时序异常");
    }
    @Override public void close(){
        handler.removeCallbacks(pump);
        encoder.close();
    }

    // Check both the finalized MP4 track and actual HEVC sample description before publication.
    static void verify(MediaFormat track,int width,int height)throws IOException{
        verify(track.getInteger(KEY_COLOR_STANDARD,-1),track.getInteger(KEY_COLOR_TRANSFER,-1),
               track.getInteger(KEY_COLOR_RANGE,-1),track.getByteBuffer("csd-0"),width,height);
    }
    static void verify(int standard,int transfer,int range,ByteBuffer csd,int width,int height)throws IOException{
        if(standard!=COLOR_STANDARD_BT2020||transfer!=COLOR_TRANSFER_HLG||range!=COLOR_RANGE_LIMITED)
            throw new IOException("MP4 未确认 HLG、BT.2020 和有限范围");
        if(csd==null)throw new IOException("HLG10 缺少 HEVC 参数");
        LogEncoder.Sps s;
        try{s=new LogEncoder.Sps(csd.duplicate());}
        catch(IllegalArgumentException e){throw new IOException("无法读取 HLG10 的 SPS",e);}
        if(s.profile!=2||s.chromaFormat!=1||s.luma!=10||s.chroma!=10||s.width!=width||s.height!=height
                ||!s.vuiParsed||s.primaries!=9||s.transfer!=18||s.matrix!=9||s.fullRange!=0)
            throw new IOException("HEVC 码流未确认 HLG10、BT.2020 和 10 位 4:2:0");
    }
}
