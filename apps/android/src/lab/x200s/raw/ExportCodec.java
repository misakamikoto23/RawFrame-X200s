package lab.x200s.raw;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.hardware.DataSpace;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Build;
import android.os.SystemClock;
import android.system.Os;
import android.system.StructStat;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.TimeoutException;
import org.json.JSONArray;
import org.json.JSONObject;
import static android.media.MediaFormat.*;

/**
 * Serial, offline Log-to-SDR transcode. Both descriptors are borrowed. The caller
 * owns the pending MediaStore row and must verify the muxed MP4 before publishing.
 * The Log curve comes from the recording's metadata, not HEVC transfer tags.
 */
final class ExportCodec {
    interface Progress { void update(int frames, long ptsUs, long durationUs) throws Exception; }
    private static final int W=3840, H=2160, ROW=W*2;
    private static final int MAIN10=MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10;
    private static final int P010=MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010;
    private final boolean surface;
    private final Progress progress;
    private final ArrayList<Long> pts=new ArrayList<>();
    private final MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();
    private int rotation, fps, frames, advertised, color, yStride, uvStride, dataSpace;
    private boolean srcLow, dstLow, imageLayout, bt2020;
    private long duration, surfaceBase, last=-1;
    private String decoderName;
    private ByteBuffer uvCopy;

    private ExportCodec(boolean surface, Progress progress) {
        this.surface=surface;
        this.progress=progress;
    }

    static JSONObject run(FileDescriptor input, FileDescriptor output, LogProfile profile,
                          int look, int evTenths, boolean surfaceMode, Progress progress) throws Exception {
        // LogMonitor.exportLut owns the upper bound as styles are added.
        if (profile==null || look<1) throw new IOException("请选择有效的 Log 曲线和还原风格");
        if (input==null || output==null || !input.valid() || !output.valid())
            throw new IOException("无法打开原片或目标文件");
        StructStat src=Os.fstat(input), dst=Os.fstat(output);
        if (src.st_size<32 || dst.st_size!=0 || (src.st_dev==dst.st_dev && src.st_ino==dst.st_ino))
            throw new IOException("需要有效原片和独立的空白目标文件");
        MediaExtractor ex=new MediaExtractor();
        try {
            ex.setDataSource(input);
            return new ExportCodec(surfaceMode,progress).transcode(ex,output,profile,look,evTenths);
        } finally { ex.release(); }
    }

    private MediaFormat source(MediaExtractor ex,LogProfile profile) throws IOException {
        if (ex.getTrackCount()!=1) throw new IOException("仅支持原帧单视频轨 Log 原片");
        MediaFormat f=ex.getTrackFormat(0);
        ByteBuffer csd=f.getByteBuffer("csd-0");
        if (!MIMETYPE_VIDEO_HEVC.equals(f.getString(KEY_MIME)) || csd==null ||
                f.getInteger(KEY_WIDTH,0)!=W || f.getInteger(KEY_HEIGHT,0)!=H ||
                f.getInteger(KEY_PROFILE,MAIN10)!=MAIN10 || f.getInteger(KEY_COLOR_TRANSFER,0)!=0 ||
                f.getInteger(KEY_COLOR_RANGE,0)!=COLOR_RANGE_FULL)
            throw new IOException("仅支持原帧 3840×2160 全范围 Main10 Log 原片");
        LogEncoder.Sps s;
        try { s=new LogEncoder.Sps(csd.duplicate()); }
        catch (IllegalArgumentException e) { throw new IOException("无法核对原片 HEVC SPS",e); }
        if (s.width!=W || s.height!=H || s.profile!=2 || s.luma!=10 || s.chroma!=10 ||
                s.chromaFormat!=1 || !s.vuiParsed || (s.matrix!=1 && s.matrix!=9) || s.primaries!=s.matrix ||
                s.fullRange!=1 || s.transfer!=2)
            throw new IOException("原片 SPS 与全范围 10 位 4:2:0 Log 不符");
        // SPS controls the inverse Y'CbCr matrix. The selected Log profile only
        // controls the subsequent RGB LUT. Never substitute HDR10/HLG for Log.
        bt2020=s.matrix==9;
        int sourceStandard=bt2020?COLOR_STANDARD_BT2020:COLOR_STANDARD_BT709;
        int standard=f.getInteger(KEY_COLOR_STANDARD,0);
        if (standard!=0 && standard!=sourceStandard)
            throw new IOException("原片封装与 HEVC 色彩矩阵不一致");
        if (bt2020!=(profile==LogProfile.RFLOG))
            throw new IOException(bt2020?"此原片使用 BT.2020，请选择 RF-Log":"RF-Log 需要 BT.2020 原片，请核对所选曲线");
        f.setInteger(KEY_COLOR_STANDARD,sourceStandard);
        rotation=f.getInteger(KEY_ROTATION,0);
        duration=f.getLong(KEY_DURATION,0);
        advertised=f.getNumber("frame-count",0).intValue();
        double rate=f.getNumber(KEY_FRAME_RATE,0).doubleValue();
        fps=rate<21?18:rate<27?24:30;
        if (duration<=0 || rotation<0 || rotation>=360 || rotation%90!=0 ||
                !(Math.abs(rate-fps)<=1.5)) throw new IOException("原片时长、旋转角或帧率异常");
        ex.selectTrack(0);
        // Applying rotation here as well as in the new MP4 would rotate twice.
        f.setInteger(KEY_ROTATION,0);
        if (surface) f.setInteger(KEY_ALLOW_FRAME_DROP,0);
        else f.setInteger(KEY_COLOR_FORMAT,P010);
        return f;
    }

    private MediaCodec open(MediaFormat f, ExportGpu gpu) throws Exception {
        Exception failure=null;
        for (MediaCodecInfo ci:new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (ci.isAlias() || ci.isEncoder() || !ci.isHardwareAccelerated() ||
                    !Arrays.asList(ci.getSupportedTypes()).contains(MIMETYPE_VIDEO_HEVC)) continue;
            MediaCodecInfo.CodecCapabilities c=ci.getCapabilitiesForType(MIMETYPE_VIDEO_HEVC);
            boolean ten=false, direct=false;
            for (MediaCodecInfo.CodecProfileLevel p:c.profileLevels) ten|=p.profile==MAIN10;
            for (int fmt:c.colorFormats) direct|=fmt==P010;
            if (!ten || (!surface && !direct) || c.getVideoCapabilities()==null ||
                    !c.getVideoCapabilities().isSizeSupported(W,H)) continue;
            MediaCodec codec=null;
            try {
                decoderName=ci.getName();
                codec=MediaCodec.createByCodecName(decoderName);
                codec.configure(f,surface?gpu.surface():null,null,0);
                codec.start();
                return codec;
            } catch (Exception e) {
                if (codec!=null) codec.release();
                failure=e;
            }
        }
        throw new IOException("无法启动 4K Main10 "+(surface?"Surface":"P010")+" 硬解码器",failure);
    }

    private void checkFormat(MediaFormat f) throws IOException {
        int w=f.getInteger(KEY_WIDTH,0), h=f.getInteger(KEY_HEIGHT,0);
        int standard=f.getInteger(KEY_COLOR_STANDARD,0), range=f.getInteger(KEY_COLOR_RANGE,0);
        int transfer=f.getInteger(KEY_COLOR_TRANSFER,0);
        if (w<W || h<H || f.getInteger(KEY_CROP_LEFT,0)!=0 || f.getInteger(KEY_CROP_TOP,0)!=0 ||
                f.getInteger(KEY_CROP_RIGHT,w-1)!=W-1 || f.getInteger(KEY_CROP_BOTTOM,h-1)!=H-1 ||
                f.getInteger(KEY_ROTATION,0)!=0 || (range!=0 && range!=COLOR_RANGE_FULL) ||
                (standard!=0 && standard!=(bt2020?COLOR_STANDARD_BT2020:COLOR_STANDARD_BT709)) ||
                (transfer!=0 && transfer!=COLOR_TRANSFER_SDR_VIDEO))
            throw new IOException("解码后尺寸、颜色标记或方向改变 "+f);
        color=f.getInteger(KEY_COLOR_FORMAT,0);
        if ((!surface && color!=P010) || (surface && (color==19 || color==21 ||
                color==MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)))
            throw new IOException("未取得 10 位解码格式，color-format="+color);
    }

    /** Every input access unit maps to one decoder output at exactly its original time. */
    private boolean feed(MediaExtractor ex, MediaCodec dec, int index) throws IOException {
        if (ex.getSampleTrackIndex()<0) {
            dec.queueInputBuffer(index,0,0,last+1,MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            return true;
        }
        long time=ex.getSampleTime(), n=ex.getSampleSize();
        int flags=ex.getSampleFlags();
        boolean key=(flags&MediaExtractor.SAMPLE_FLAG_SYNC)!=0;
        if (ex.getSampleTrackIndex()!=0 || (flags&~MediaExtractor.SAMPLE_FLAG_SYNC)!=0 ||
                (pts.isEmpty() && (!key || time!=0)) || time<=last || time>=duration)
            throw new IOException("原片轨道或时间顺序异常，帧 "+pts.size());
        ByteBuffer b=dec.getInputBuffer(index);
        if (b==null || n<=0 || n>b.capacity()) throw new IOException("解码输入帧尺寸异常 "+n);
        b.clear();
        if (ex.readSampleData(b,0)!=n) throw new IOException("原片帧读取不完整");
        dec.queueInputBuffer(index,0,(int)n,time,key?MediaCodec.BUFFER_FLAG_KEY_FRAME:0);
        pts.add(time);
        last=time;
        ex.advance();
        return false;
    }

    // P010 words use the high ten bits. Check padding and seek evidence of
    // non-zero low code bits, independently on both sides of the GPU.
    private static boolean sample(ByteBuffer buffer, int stride) throws IOException {
        ByteBuffer b=buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        int low=0;
        for (int r=13;r<H;r+=71) for (int x=11;x<W;x+=79) {
            int raw=b.getShort(b.position()+r*stride+x*2)&65535;
            if ((raw&63)!=0) throw new IOException("解码或转换结果不是高位对齐 P010");
            low|=raw&192;
        }
        return low!=0;
    }

    private void render(ExportGpu gpu, ByteBuffer y, ByteBuffer uv, ByteBuffer dst) throws Exception {
        if (yStride<ROW || (yStride&1)!=0 || uvStride<ROW || (uvStride&3)!=0 ||
                !y.isDirect() || !uv.isDirect() || y.remaining()<(long)(H-1)*yStride+ROW ||
                uv.remaining()<(long)(H/2-1)*uvStride+ROW) throw new IOException("P010 平面跨度或长度无效");
        if (frames%fps==0 || !srcLow) srcLow|=sample(y,yStride);
        gpu.render(y,yStride,uv,uvStride,dst);
    }

    private void direct(MediaCodec dec, int index, ExportGpu gpu, ByteBuffer dst) throws Exception {
        Image image=null;
        try { image=dec.getOutputImage(index); }
        catch (UnsupportedOperationException ignored) {}
        if (image==null) {
            // Only accept the codec buffer if its linear P010 layout is unambiguous.
            MediaFormat f=dec.getOutputFormat(index);
            int stride=f.getInteger(KEY_STRIDE,0), slice=f.getInteger(KEY_SLICE_HEIGHT,0);
            if (stride==W) stride=ROW;
            if (slice==0 && info.size==stride*H*3/2) slice=H;
            ByteBuffer b=dec.getOutputBuffer(index);
            if (b==null || stride<ROW || (stride&3)!=0 || slice<H || info.offset<0 ||
                    info.size<(slice+H/2-1L)*stride+ROW || info.offset>b.capacity()-info.size)
                throw new IOException("解码器未提供可验证的连续 P010 布局");
            b.limit(info.offset+info.size); b.position(info.offset);
            ByteBuffer y=b.slice();
            b.position(info.offset+stride*slice);
            yStride=uvStride=stride;
            render(gpu,y,b.slice(),dst);
            return;
        }
        try {
            Rect crop=image.getCropRect();
            Image.Plane[] p=image.getPlanes();
            if (image.getFormat()!=ImageFormat.YCBCR_P010 || image.getWidth()<W || image.getHeight()<H ||
                    crop.left!=0 || crop.top!=0 || crop.width()!=W || crop.height()!=H ||
                    p.length<2 || p[0].getPixelStride()!=2 || p[1].getPixelStride()!=4)
                throw new IOException("未取得原始 4K P010 解码平面");
            if (Build.VERSION.SDK_INT>=33) {
                try { dataSpace=image.getDataSpace(); } catch (UnsupportedOperationException ignored) {}
                int std=DataSpace.getStandard(dataSpace), range=DataSpace.getRange(dataSpace);
                int expected=bt2020?DataSpace.STANDARD_BT2020:DataSpace.STANDARD_BT709;
                if ((std!=0 && std!=expected) || (range!=0 && range!=DataSpace.RANGE_FULL))
                    throw new IOException("P010 色彩空间与原片不符 "+dataSpace);
            }
            imageLayout=true;
            yStride=p[0].getRowStride(); uvStride=p[1].getRowStride();
            ByteBuffer y=p[0].getBuffer(), uv=p[1].getBuffer();
            long need=(long)(H/2-1)*uvStride+ROW;
            // Some Image implementations end the Cb view at the final Cb
            // word. The missing final Cr word must come from the third plane.
            if (uv.remaining()==need-2 && uv.isDirect() && p.length>=3 &&
                    p[2].getPixelStride()==4 && p[2].getRowStride()==uvStride &&
                    uvStride>=ROW && uvStride<=ROW*2) {
                ByteBuffer cr=p[2].getBuffer();
                if (cr.remaining()<need-2) throw new IOException("P010 Cr 平面截断");
                if (uvCopy==null || uvCopy.capacity()<need) uvCopy=ByteBuffer.allocateDirect((int)need);
                int at=cr.position()+(int)need-4;
                uvCopy.clear(); uvCopy.put(uv).put(cr.get(at)).put(cr.get(at+1)); uvCopy.flip();
                uv=uvCopy;
            }
            render(gpu,y,uv,dst);
        } finally { image.close(); }
    }

    private void notifyProgress() throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("导出中断");
        if (progress!=null) progress.update(frames,frames==0?0:pts.get(frames-1),duration);
    }

    private void process(MediaExtractor ex, MediaCodec dec, LogEncoder enc, ExportGpu gpu) throws Exception {
        boolean inputEnd=false, outputEnd=false, haveFormat=false;
        long until=SystemClock.elapsedRealtime()+10000, poll=0;
        while (!outputEnd) {
            long now=SystemClock.elapsedRealtime();
            if (now>=until) throw new TimeoutException("等待解码器输出超时");
            if (now>=poll) { notifyProgress(); poll=now+250; }
            boolean fed=false;
            if (!inputEnd) {
                int ix=dec.dequeueInputBuffer(0);
                if (ix>=0) { inputEnd=feed(ex,dec,ix); fed=true; }
            }
            int index=dec.dequeueOutputBuffer(info,fed?0:5000);
            if (index==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                checkFormat(dec.getOutputFormat()); haveFormat=true;
            }
            if (index<0) continue;
            outputEnd=(info.flags&MediaCodec.BUFFER_FLAG_END_OF_STREAM)!=0;
            boolean released=false;
            try {
                if (info.size==0 || (info.flags&MediaCodec.BUFFER_FLAG_CODEC_CONFIG)!=0) continue;
                if (!haveFormat) { checkFormat(dec.getOutputFormat(index)); haveFormat=true; }
                if (frames>=pts.size() || info.presentationTimeUs!=pts.get(frames) ||
                        (info.flags&MediaCodec.BUFFER_FLAG_PARTIAL_FRAME)!=0)
                    throw new IOException("解码帧丢失或时间戳不符，帧 "+frames);
                ByteBuffer dst=enc.acquireP010();
                if (surface) {
                    dec.releaseOutputBuffer(index,true); released=true;
                    gpu.renderSurface(dst);
                    dataSpace=gpu.lastSurfaceDataSpace();
                    long stamp=gpu.lastSurfaceTimestampNs();
                    if (frames==0) surfaceBase=stamp;
                    if (Math.abs((stamp-surfaceBase)/1000L-info.presentationTimeUs)>50)
                        throw new IOException("Surface 交付帧与原片时间不符");
                } else direct(dec,index,gpu,dst);
                if (frames%fps==0 || !dstLow) dstLow|=sample(dst,ROW);
                enc.submitP010(info.presentationTimeUs);
                frames++;
            } finally { if (!released) dec.releaseOutputBuffer(index,false); }
            notifyProgress();
            until=SystemClock.elapsedRealtime()+10000;
        }
        if (!inputEnd || frames<2 || frames!=pts.size() || (advertised>0 && frames!=advertised) ||
                duration-last>Math.max(250000,3000000L/fps))
            throw new IOException("原片或解码不完整，读取 "+pts.size()+" 帧，解码 "+frames+" 帧");
        if ((!surface && !srcLow) || !dstLow)
            throw new IOException("未检出有效的 10 位低位，停止导出");
    }

    private JSONObject transcode(MediaExtractor ex, FileDescriptor output, LogProfile profile,
                                 int look,int evTenths) throws Exception {
        MediaFormat input=source(ex,profile);
        notifyProgress();
        try (ExportGpu gpu=new ExportGpu(W,H,profile,look,evTenths,bt2020);
             LogEncoder enc=LogEncoder.forExport(W,H,fps)) {
            enc.startFile(output,rotation);
            MediaCodec dec=open(input,gpu);
            try { process(ex,dec,enc,gpu); }
            finally {
                try { dec.stop(); } finally { dec.release(); }
            }
            JSONObject e=enc.finish();
            if (!e.getBoolean("valid") || e.getInt("frames")!=frames || e.getInt("muxedFrames")!=frames)
                throw new IOException("导出码流未通过 Main10 全范围 SDR 校验 "+e.optJSONArray("warnings"));
            JSONArray times=e.getJSONArray("presentationTimeUs");
            for (int i=0;i<frames;i++) if (times.getLong(i)!=pts.get(i))
                throw new IOException("编码时间戳与原片不符，帧 "+i);
            e.remove("presentationTimeUs");
            notifyProgress();
            return new JSONObject().put("valid",true).put("main10",true)
                .put("frames",frames).put("rotation",rotation).put("width",W).put("height",H)
                .put("durationUs",duration).put("spanUs",last).put("fps",(frames-1)*1e6/last)
                .put("targetFps",fps).put("mode",surface?"OES":"P010").put("decoder",decoderName)
                .put("inputSpsMatrix",bt2020?9:1)
                .put("colorFormat",color).put("dataSpace",dataSpace).put("imageLayout",imageLayout)
                .put("yStride",yStride).put("uvStride",uvStride).put("sourceLowBits",srcLow)
                .put("inputPrecisionVerified",!surface && srcLow).put("renderedLowBits",dstLow)
                .put("ptsVerified",true).put("encoder",e);
        }
    }
}
