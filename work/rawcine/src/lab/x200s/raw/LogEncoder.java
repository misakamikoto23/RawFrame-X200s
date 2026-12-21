package lab.x200s.raw;

import android.media.MediaCodec;
import android.media.Image;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import java.io.File;
import java.io.FileDescriptor;
import android.os.SystemClock;
import android.view.Surface;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.TimeoutException;
import org.json.JSONArray;
import org.json.JSONObject;
import static android.media.MediaFormat.*;

/**
 * Encoder and video-only MP4 sink. Call on the processing thread; bytesWritten
 * is safe to poll from the UI. Raw PTS stay intact in the diagnostic table;
 * video PTS start at zero. A MediaStore descriptor is borrowed, never closed.
 */
final class LogEncoder implements AutoCloseable {
    private static final String MIME = MIMETYPE_VIDEO_HEVC;
    private static final int MAIN10 = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10;
    private static final int P010 = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010;
    private final int w, h, target;
    private final boolean p010, sony, exportSDR, rfLog;
    private final int frameBytes;
    private int pending = -1, submitted, inputStride, inputSlice, inputCapacity;
    private long submittedUs;
    private boolean planeVerified;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private final JSONArray attempts = new JSONArray(), warnings = new JSONArray();
    private final JSONArray timestamps = new JSONArray();
    private MediaCodec codec;
    private Surface input;
    private MediaFormat format;
    private String name;
    private boolean started, hlg, signaled, eos, closed, spsChanged;
    private int bitrate, keys, partial, backwards, gaps;
    private volatile long bytes;
    private long firstUs, lastUs, maxGap, firstMs, lastMs;
    private MediaMuxer mux;
    private final MediaCodec.BufferInfo sample = new MediaCodec.BufferInfo();
    private int track = -1, rotation, muxed;
    private boolean movie, muxStarted, muxFinalized;
    private long firstMuxUs, muxTotalNs, muxPeakNs;
    private Sps sps;
    private JSONObject report;
    // Opt in only for the synthetic ramp, before the first call to drain().
    boolean collectTest = false;
    byte[] firstKeyframe, config;

    LogEncoder(int width, int height, int fps) throws Exception {
        this(width, height, fps, false);
    }

    LogEncoder(int width, int height, int fps, boolean forceHlg) throws Exception {
        this(width, height, fps, forceHlg, false);
    }

    LogEncoder(int width, int height, int fps, boolean forceHlg, boolean p010) throws Exception {
        this(width,height,fps,forceHlg,p010,false);
    }

    LogEncoder(int width,int height,int fps,boolean forceHlg,boolean p010,boolean sony) throws Exception {
        this(width, height, fps, forceHlg, p010, sony, false, LogBitrate.AUTO, false);
    }

    static LogEncoder forCamera(int width, int height, int fps, LogBitrate preset,LogProfile profile) throws Exception {
        return new LogEncoder(width, height, fps, false, true, true, false, preset, profile==LogProfile.RFLOG);
    }

    /** SDR deliverable, using the P010 full-range BT.709 output for every input profile. */
    static LogEncoder forExport(int width, int height, int fps) throws Exception {
        return new LogEncoder(width, height, fps, false, true, true, true, LogBitrate.AUTO, false);
    }

    private LogEncoder(int width,int height,int fps,boolean forceHlg,boolean p010,
                       boolean sony,boolean exportSDR,LogBitrate preset,boolean rfLog) throws Exception {
        this.rfLog=rfLog;
        this.exportSDR=exportSDR;
        this.sony=sony;
        if (width <= 0 || height <= 0 || fps <= 0) throw new IllegalArgumentException("编码尺寸或帧率无效");
        w = width; h = height; target = fps;
        this.p010 = p010;
        if (p010 && ((w | h) & 1) != 0) throw new IllegalArgumentException("P010 需要偶数尺寸");
        frameBytes = p010 ? Math.multiplyExact(3, Math.multiplyExact(w, h)) : 0;
        int colorFormat = p010 ? P010 : MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface;
        MediaCodecInfo[] list = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
        int highestBps = 0;
        for (int pass = forceHlg ? 1 : 0; pass <= (sony?0:1); pass++) {
            hlg = pass == 1;
            for (MediaCodecInfo item : list) {
                if (!item.isEncoder() || item.isAlias() || !item.isHardwareAccelerated()
                        || !Arrays.asList(item.getSupportedTypes()).contains(MIME)) continue;
                name = item.getName();
                try {
                    MediaCodecInfo.CodecCapabilities caps = item.getCapabilitiesForType(MIME);
                    boolean supported = false, ten = false;
                    for (int color : caps.colorFormats) supported |= color == colorFormat;
                    for (MediaCodecInfo.CodecProfileLevel pl : caps.profileLevels) ten |= pl.profile == MAIN10;
                    MediaCodecInfo.VideoCapabilities video = caps.getVideoCapabilities();
                    if (!supported || !ten || video == null || !video.areSizeAndRateSupported(w, h, target)) continue;
                    android.util.Range<Integer> range = video.getBitrateRange();
                    highestBps = Math.max(highestBps, range.getUpper());
                    bitrate = preset.resolve(w, h, target, range.getLower(), range.getUpper());
                    if (bitrate == 0) continue;
                    MediaFormat f = MediaFormat.createVideoFormat(MIME, w, h);
                    f.setInteger(KEY_COLOR_FORMAT, colorFormat);
                    if (p010) f.setInteger(KEY_MAX_INPUT_SIZE, frameBytes);
                    f.setInteger(KEY_FRAME_RATE, target);
                    f.setInteger(KEY_BIT_RATE, bitrate);
                    f.setInteger(KEY_I_FRAME_INTERVAL, 1);
                    f.setInteger(KEY_MAX_B_FRAMES, 0);
                    f.setInteger(KEY_PROFILE, MAIN10);
                    f.setInteger(KEY_COLOR_STANDARD, sony && !rfLog ? COLOR_STANDARD_BT709 : COLOR_STANDARD_BT2020);
                    f.setInteger(KEY_COLOR_RANGE, sony ? COLOR_RANGE_FULL : COLOR_RANGE_LIMITED);
                    // Custom log has no Android transfer constant. HLG is a diagnostic fallback only.
                    if (hlg) f.setInteger(KEY_COLOR_TRANSFER, COLOR_TRANSFER_HLG);
                    else if (exportSDR) f.setInteger(KEY_COLOR_TRANSFER, COLOR_TRANSFER_SDR_VIDEO);
                    codec = MediaCodec.createByCodecName(name);
                    codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                    if (!p010) input = codec.createInputSurface();
                    codec.start();
                    started = true;
                    if (hlg) warnings.put(forceHlg ? "强制 HLG 标签测试，不能作为自定义 Log 成片。"
                            : "未指定曲线时编码器启动失败，改用 HLG 标签诊断，不能作为自定义 Log 成片。");
                    return;
                } catch (IOException | RuntimeException e) {
                    attempts.put(name + (hlg ? " HLG " : exportSDR ? " SDR " : " unspecified ") + e);
                    release();
                }
            }
        }
        if (preset != LogBitrate.AUTO) {
            if (highestBps > 0 && preset.target(w,h,target) > highestBps)
                throw new UnsupportedOperationException("硬编上限 " + (highestBps / 1_000_000) + " Mbps，请降低码率");
            throw new UnsupportedOperationException(preset.mbps+" Mbps 启动失败，请选自动");
        }
        throw new UnsupportedOperationException("无法启动 HEVC Main10 硬件编码器 " + attempts);
    }

    Surface surface() { return input; }

    private void checkNewFile(int degrees) {
        if (closed || movie || submitted != 0 || signaled || eos || timestamps.length() != 0)
            throw new IllegalStateException("请在第一帧前创建 MP4");
        if (degrees < 0 || degrees >= 360 || degrees % 90 != 0)
            throw new IllegalArgumentException("无效的 MP4 方向");
    }

    void startFile(File file, int degrees) throws IOException {
        checkNewFile(degrees);
        if (file.exists() && file.length() != 0) throw new IOException("目标文件已存在");
        attach(new MediaMuxer(file.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4), degrees);
    }

    void startFile(FileDescriptor fd, int degrees) throws IOException {
        checkNewFile(degrees);
        if (fd == null || !fd.valid()) throw new IOException("无效的 MP4 文件描述符");
        attach(new MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4), degrees);
    }

    private void attach(MediaMuxer sink, int degrees) {
        try {
            sink.setOrientationHint(degrees);
            mux = sink;
            rotation = degrees;
            movie = true;
        } catch (RuntimeException ex) {
            sink.release();
            throw ex;
        }
    }

    /** Encoded media bytes, excluding MP4 box overhead. */
    long bytesWritten() { return bytes; }
    int requestedBps() { return bitrate; }

    private void writeSample(int index, boolean key) throws IOException {
        if (!muxStarted) {
            if (!key) throw new IOException("首帧不是关键帧");
            if (format == null || format.getByteBuffer("csd-0") == null)
                throw new IOException("缺少 HEVC 视频参数");
            MediaFormat output = new MediaFormat(format);
            output.setInteger(KEY_FRAME_RATE, target);
            if (sony) {
                // The Log transfer is application-defined; do not label it PQ or HLG.
                // Hardware and muxer must agree on the YCbCr conversion.
                output.setInteger(KEY_COLOR_RANGE, COLOR_RANGE_FULL);
                output.setInteger(KEY_COLOR_STANDARD, rfLog?COLOR_STANDARD_BT2020:COLOR_STANDARD_BT709);
                if (exportSDR) output.setInteger(KEY_COLOR_TRANSFER, COLOR_TRANSFER_SDR_VIDEO);
                else output.removeKey(KEY_COLOR_TRANSFER);
            }
            track = mux.addTrack(output);
            mux.start();
            muxStarted = true;
            firstMuxUs = info.presentationTimeUs;
        }
        if (muxed > 0 && info.presentationTimeUs <= lastUs)
            throw new IOException("MP4 帧时间戳未递增");
        ByteBuffer packet = codec.getOutputBuffer(index);
        if (packet == null || info.offset < 0 || info.offset > packet.capacity() - info.size)
            throw new IOException("编码器未返回完整视频帧");
        packet.limit(info.offset + info.size);
        packet.position(info.offset);
        sample.set(info.offset, info.size, info.presentationTimeUs - firstMuxUs,
            key ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
        // No Java frame copies. Android's native MPEG4Writer owns the I/O queue.
        long begin = System.nanoTime();
        mux.writeSampleData(track, packet, sample);
        long elapsed = System.nanoTime() - begin;
        muxTotalNs += elapsed;
        muxPeakNs = Math.max(muxPeakNs, elapsed);
        muxed++;
    }

    boolean hasFinalizedSamples(){return muxFinalized && muxed>0;}
    private void endMovie() {
        MediaMuxer sink = mux;
        mux = null;
        if (sink == null) return;
        try {
            if (muxStarted) {
                // For MP4 the writer uses the preceding sample interval for
                // the final video frame. No empty sample or duplicated frame.
                sink.stop();
                muxFinalized = muxed > 0;
            }
        } finally {
            muxStarted = false;
            sink.release();
        }
    }

    private int inputIndex() throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 2500;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("P010 输入中断");
            drain();
            if (eos) throw new IOException("P010 编码提前结束");
            int i = codec.dequeueInputBuffer(3000);
            if (i >= 0) return i;
        }
        throw new TimeoutException("等待 P010 输入缓冲区超时");
    }

    private void checkLayout(int index) throws IOException {
        MediaFormat in = codec.getInputFormat();
        if (in.getInteger(KEY_COLOR_FORMAT, P010) != P010 || in.getInteger(KEY_WIDTH, w) != w
                || in.getInteger(KEY_HEIGHT, h) != h)
            throw new IOException("编码器改变了 P010 输入格式或尺寸 " + in);
        inputStride = in.getInteger(KEY_STRIDE, 0);
        inputSlice = in.getInteger(KEY_SLICE_HEIGHT, 0);
        if (inputSlice != 0 && inputSlice != h)
            throw new IOException("P010 需要无行填充，实际 slice-height=" + inputSlice);
        // Some codecs omit stride or report samples instead of bytes. Inspect the first
        // image view when available, before acquiring the writable ByteBuffer view.
        Image view = null;
        try { view = codec.getInputImage(index); }
        catch (UnsupportedOperationException | IllegalStateException ignored) {}
        if (view != null) {
            try {
                Image.Plane[] planes = view.getPlanes();
                if (planes.length < 2 || planes[0].getRowStride() != 2*w
                        || planes[0].getPixelStride() != 2 || planes[1].getRowStride() != 2*w
                        || planes[1].getPixelStride() != 4)
                    throw new IOException("P010 平面存在行填充或不是半平面布局");
                planeVerified = true;
            } finally { view.close(); }
        }
        if (inputStride != 0 && inputStride != 2*w && !(inputStride == w && planeVerified))
            throw new IOException("P010 行跨度不符，实际 stride=" + inputStride);
    }

    /** Returned memory belongs to the codec. Fill Y then UV, both in little-endian 16-bit words. */
    ByteBuffer acquireP010() throws Exception {
        if (!p010 || closed || signaled || eos || pending >= 0)
            throw new IllegalStateException("当前不能申请 P010 输入");
        pending = inputIndex();
        if (submitted == 0) checkLayout(pending);
        ByteBuffer data = codec.getInputBuffer(pending);
        if (data == null || !data.isDirect() || data.isReadOnly() || data.capacity() < frameBytes)
            throw new IOException("P010 需要 " + frameBytes + " 字节可写直接缓冲区，实际 "
                    + (data == null ? 0 : data.capacity()));
        inputCapacity = data.capacity();
        if (submitted == 0 && inputCapacity != frameBytes && (inputSlice == 0 || (inputStride == 0 && !planeVerified)))
            throw new IOException("P010 有额外空间且布局不明，capacity=" + inputCapacity
                    + " stride=" + inputStride + " slice-height=" + inputSlice);
        data.clear();
        data.limit(frameBytes);
        return data.order(ByteOrder.LITTLE_ENDIAN);
    }

    void submitP010(long ptsUs) throws Exception {
        if (!p010 || closed || signaled || eos || pending < 0)
            throw new IllegalStateException("没有待提交的 P010 输入");
        if (submitted > 0 && ptsUs <= submittedUs) throw new IllegalArgumentException("输入 PTS 未递增");
        codec.queueInputBuffer(pending, 0, frameBytes, ptsUs, 0);
        pending = -1;
        submitted++;
        submittedUs = ptsUs;
    }

    private void readConfig(ByteBuffer src) {
        if (src == null || !src.hasRemaining()) return;
        if (collectTest && config == null && src.remaining() <= 1024*1024) {
            config = new byte[src.remaining()];
            src.duplicate().get(config);
        }
        try {
            Sps parsed = new Sps(src.duplicate());
            if (sps != null && (sps.profile != parsed.profile || sps.luma != parsed.luma
                    || sps.chroma != parsed.chroma || sps.chromaFormat != parsed.chromaFormat
                    || sps.matrix!=parsed.matrix || sps.primaries!=parsed.primaries || sps.transfer!=parsed.transfer
                    || sps.fullRange!=parsed.fullRange || sps.width != parsed.width || sps.height != parsed.height))
                spsChanged = true;
            sps = parsed;
        } catch (IllegalArgumentException ignored) { /* also try the codec-config or first sync buffer */ }
    }

    private void readFormat() {
        format = codec.getOutputFormat();
        readConfig(format.getByteBuffer("csd-0"));
    }

    void drain() throws Exception {
        if (closed) throw new IllegalStateException("编码器已关闭");
        while (!eos) {
            int index = codec.dequeueOutputBuffer(info, 0);
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return;
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { readFormat(); continue; }
            if (index < 0) continue;
            try {
                eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                if (info.size <= 0) continue;
                if (format == null) readFormat();
                boolean csd = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                boolean fragment = (info.flags & MediaCodec.BUFFER_FLAG_PARTIAL_FRAME) != 0;
                if (csd || (key && (sps == null || (collectTest && firstKeyframe == null)))) {
                    ByteBuffer data = codec.getOutputBuffer(index);
                    if (data == null || info.offset < 0 || info.offset > data.capacity() - info.size)
                        throw new IOException("编码输出缓冲区无效");
                    data.limit(info.offset + info.size);
                    data.position(info.offset);
                    if (csd) readConfig(data);
                    else {
                        if (sps == null) {
                            try { sps = new Sps(data.duplicate()); }
                            catch (IllegalArgumentException ignored) {}
                        }
                        if (collectTest && firstKeyframe == null && !fragment && info.size <= 16*1024*1024) {
                            firstKeyframe = new byte[info.size];
                            data.get(firstKeyframe);
                        }
                    }
                }
                if (csd) continue;
                if (fragment) {
                    partial++;
                    if (movie) throw new IOException("编码器返回分片帧，无法封装");
                    continue;
                }
                if (movie) writeSample(index, key);
                bytes += info.size;
                if (key) keys++;
                long pts = info.presentationTimeUs;
                lastMs = SystemClock.elapsedRealtime();
                if (timestamps.length() == 0) {
                    firstUs = pts;
                    firstMs = lastMs;
                } else {
                    long gap = pts - lastUs;
                    if (gap <= 0) backwards++;
                    if (gap > 1.5e6 / target) gaps++;
                    maxGap = Math.max(gap, maxGap);
                }
                lastUs = pts;
                timestamps.put(pts);
            } finally { codec.releaseOutputBuffer(index, false); }
        }
    }

    JSONObject finish() throws Exception {
        if (report != null) return report;
        if (closed) throw new IllegalStateException("编码器已关闭");
        if (!signaled && !eos) {
            if (p010) {
                if (pending < 0) pending = inputIndex();
                else warnings.put("已丢弃未提交的 P010 输入。");
                codec.queueInputBuffer(pending, 0, 0, submittedUs + 1, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                pending = -1;
            } else codec.signalEndOfInputStream();
            signaled = true;
        }
        long end = SystemClock.elapsedRealtime() + 5000;
        while (!eos) {
            drain();
            if (eos) break;
            if (SystemClock.elapsedRealtime() >= end) throw new TimeoutException("Main10 编码等待 EOS 超时");
            Thread.sleep(2);
        }
        endMovie();
        int n = timestamps.length();
        long span = lastUs - firstUs;
        double fps = n >= 2 && span > 0 ? (n - 1) * 1e6 / span : 0;
        boolean timing = n >= 2 && span > 0 && backwards == 0;
        int width = field(KEY_WIDTH), height = field(KEY_HEIGHT);
        int transfer = field(KEY_COLOR_TRANSFER), range = field(KEY_COLOR_RANGE), color = field(KEY_COLOR_STANDARD);
        boolean ten = sps != null && !spsChanged && sps.profile == 2 && sps.luma == 10 && sps.chroma == 10
                && sps.chromaFormat == 1;
        boolean size = width == w && height == h && sps != null && sps.width == w && sps.height == h;
        boolean hdr = transfer == COLOR_TRANSFER_HLG || transfer == COLOR_TRANSFER_ST2084
                || (sps != null && (sps.transfer == 18 || sps.transfer == 16));
        // A frame timing warning alone does not change how the pixels must be read.
        boolean logSignal = sony && !exportSDR && ten && !hdr && sps.vuiParsed
                && sps.fullRange==1 && sps.matrix==(rfLog?9:1)
                && (!rfLog || (sps.primaries==9 && sps.transfer==2));
        boolean valid = ten && size && timing && keys > 0 && bytes > 0 && partial == 0
                && (!p010 || n == submitted) && MIME.equals(format.getString(KEY_MIME))
                && (!movie || (muxFinalized && n == muxed))
                && (!sony || (!hdr && sps.vuiParsed && sps.fullRange == 1 && sps.matrix == (rfLog?9:1)));
        if (p010 && n != submitted) warnings.put("P010 提交帧数与实际编码帧数不符。");
        if (!ten) warnings.put(sps == null ? "未取得可解析 SPS，无法验证位深。"
                : "码流未持续满足 Main10、4:2:0 和亮度色度均为 10 位。");
        if (!size) warnings.put("未能同时核实输出格式和 SPS 分辨率。");
        if (!timing || partial != 0 || keys == 0) warnings.put("帧数、时序或关键帧异常。");
        if (gaps > 0 || Math.abs(fps - target) > target * .04) warnings.put("帧间隔或实测帧率偏离目标。");
        if (exportSDR) {
            boolean tags = transfer == COLOR_TRANSFER_SDR_VIDEO && color == COLOR_STANDARD_BT709
                    && range == COLOR_RANGE_FULL && sps != null && sps.primaries == 1
                    && sps.chromaFormat == 1 && (sps.transfer == 1 || sps.transfer == 6
                    || sps.transfer == 14 || sps.transfer == 15);
            if (!tags) warnings.put("编码器或码流未确认 BT.709 全范围 SDR。");
            valid &= tags;
        } else if (rfLog) {
            if(!logSignal)warnings.put("RF-Log 需要 BT.2020 非恒定亮度矩阵、全范围和未指定的传递函数");
            valid &= logSignal;
        } else if (sony) {
            warnings.put("请按录制曲线手动选择输入色域。BT.709 仅用于 YCbCr 矩阵。");
            if(color!=COLOR_STANDARD_BT709||range!=COLOR_RANGE_FULL)warnings.put("编码器未确认 BT.709 全范围传输");
            if(sps==null||!sps.vuiParsed||sps.fullRange!=1||sps.matrix!=1)warnings.put("SPS 未确认全范围和 BT.709 矩阵");
        } else if (color != COLOR_STANDARD_BT2020 || range != COLOR_RANGE_LIMITED)
            warnings.put("编码器没有明确回报 BT.2020 和有限范围。");
        if (hdr && !hlg) warnings.put("编码器自行添加了 HLG 或 PQ 标签，与自定义 Log 不符。");
        if (!sony && sps != null && (!sps.vuiParsed || sps.primaries != 9 || sps.fullRange != 0))
            warnings.put("SPS 未确认 BT.2020 原色及有限范围。");
        if (!exportSDR && sps != null && sps.transfer > 0 && sps.transfer != 2 && !hdr)
            warnings.put("SPS 指定了标准传递曲线，后期需按实际自定义 Log 解释。");
        JSONObject out = new JSONObject().put("encoder", name).put("mime", MIME).put("frames", n)
                .put("width", width).put("height", height).put("fps", fps).put("targetFps", target)
                .put("encodedBytes", bytes).put("bytes", bytes).put("requestedBitrateBps", bitrate)
                .put("keyframes", keys).put("partialBuffers", partial).put("timingValid", timing)
                .put("firstUs", firstUs).put("lastUs", lastUs).put("spanUs", span)
                .put("maxGapUs", maxGap).put("gapCount", gaps).put("nonIncreasingPts", backwards)
                .put("presentationTimeUs", timestamps).put("wallMs", lastMs - firstMs)
                .put("deliveryFps", lastMs > firstMs ? (n - 1)*1000.0/(lastMs-firstMs) : 0)
                .put("main10", ten).put("valid", valid).put("sizeVerified", size)
                .put("logSignalVerified",logSignal)
                .put("profile", field(KEY_PROFILE)).put("transfer", transfer)
                .put("transferName", transferName(transfer)).put("standard", color).put("range", range)
                .put("hlgFallback", hlg).put("hdrTagged", hdr).put("spsChanged", spsChanged)
                .put("hardwareAccelerated", true).put("eos", eos).put("codecAttemptsFailed", attempts)
                .put("inputType", p010 ? "P010" : "Surface")
                .put("warnings", warnings);
        if (sony && !exportSDR) {
            out.put("codecReportedBitrateBps", field(KEY_BIT_RATE))
                    .put("meanBitrateBps", timing ? Math.round(bytes * 8.0 * fps / n) : 0L);
        }
        if (p010) out.put("inputStride", inputStride).put("inputSliceHeight", inputSlice)
                .put("inputCapacity", inputCapacity).put("inputFrameBytes", frameBytes)
                .put("planeVerified", planeVerified).put("submittedFrames", submitted);
        if (sps != null) out.put("spsProfileIdc", sps.profile).put("spsLumaBits", sps.luma)
                .put("spsChromaBits", sps.chroma).put("spsChromaFormatIdc", sps.chromaFormat)
                .put("spsWidth", sps.width).put("spsHeight", sps.height)
                .put("spsVuiParsed", sps.vuiParsed).put("spsPrimaries", sps.primaries)
                .put("spsTransfer", sps.transfer).put("spsMatrix", sps.matrix).put("spsFullRange", sps.fullRange);
        if (movie) out.put("container", "video/mp4").put("muxedFrames", muxed)
                .put("muxFinalized", muxFinalized).put("rotation", rotation)
                .put("muxMeanMs", muxed > 0 ? muxTotalNs / (muxed * 1.0e6) : 0)
                .put("muxMaxMs", muxPeakNs / 1.0e6)
                .put("fileTimestampBaseUs", firstMuxUs);
        report = out;
        return out;
    }

    private int field(String key) { return format == null ? 0 : format.getInteger(key, 0); }
    private static String transferName(int value) {
        switch (value) {
            case COLOR_TRANSFER_HLG: return "HLG";
            case COLOR_TRANSFER_ST2084: return "PQ";
            case COLOR_TRANSFER_SDR_VIDEO: return "SDR_VIDEO";
            case COLOR_TRANSFER_LINEAR: return "LINEAR";
            case 0: return "UNSPECIFIED";
            default: return "OTHER_" + value;
        }
    }

    private void release() {
        if (codec != null) {
            if (started) try { codec.stop(); } catch (RuntimeException ignored) {}
            try { codec.release(); } catch (RuntimeException ignored) {}
            codec = null;
        }
        if (input != null) {
            try { input.release(); } catch (RuntimeException ignored) {}
            input = null;
        }
        started = false;
        pending = -1;
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        try { endMovie(); } catch (RuntimeException ignored) {}
        release();
        firstKeyframe = config = null;
        format = null;
        sps = null;
    }

    /** HEVC Annex B sequence parameter set. VUI failure does not invalidate a parsed bit depth. */
    static final class Sps {
        final byte[] rbsp = new byte[4096];
        int pos, len, profile, width, height, luma, chroma, chromaFormat;
        int primaries = -1, transfer = -1, matrix = -1, fullRange = -1;
        boolean vuiParsed;

        Sps(ByteBuffer b) {
            int start = -1, end = Math.min(b.limit(), b.position() + 65536);
            for (int i = b.position(); i + 5 < end; i++) {
                if (b.get(i) == 0 && b.get(i+1) == 0 && b.get(i+2) == 1
                        && (b.get(i+3) & 254) == 66 && (b.get(i+4) & 7) != 0) {
                    start = i + 5;
                    break;
                }
            }
            if (start < 0) throw new IllegalArgumentException();
            int zeros = 0;
            for (int i = start; i < b.limit() && len < rbsp.length; i++) {
                byte t = b.get(i);
                if (zeros >= 2 && t == 1) break;
                if (zeros >= 2 && t == 3) { zeros = 0; continue; }
                rbsp[len++] = t;
                zeros = t == 0 ? zeros + 1 : 0;
            }
            skip(4);
            int layers = read(3);
            skip(1);
            profile = read(8) & 31;
            skip(88);
            int flags = read(layers*2);
            if (layers > 0) skip(16 - layers*2);
            for (int i = layers-1; i >= 0; i--) {
                if ((flags & (2 << (2*i))) != 0) skip(88);
                if ((flags & (1 << (2*i))) != 0) skip(8);
            }
            ue();
            int cf = ue();
            chromaFormat = cf;
            if (cf > 3) throw new IllegalArgumentException();
            if (cf == 3) skip(1);
            width = ue(); height = ue();
            if (read(1) != 0) {
                width -= (ue()+ue()) * (cf == 1 || cf == 2 ? 2 : 1);
                height -= (ue()+ue()) * (cf == 1 ? 2 : 1);
            }
            luma = 8 + ue(); chroma = 8 + ue();
            try { vui(layers); vuiParsed = true; }
            catch (IllegalArgumentException ignored) {}
        }

        private void vui(int layers) {
            int poc = ue()+4;
            for (int i = read(1) == 1 ? 0 : layers; i <= layers; i++) { ue(); ue(); ue(); }
            for (int i = 0; i < 6; i++) ue();
            if (read(1) != 0 && read(1) != 0) {
                for (int s = 0; s < 4; s++) for (int m = 0; m < 6; m += s == 3 ? 3 : 1) {
                    if (read(1) == 0) ue();
                    else {
                        if (s > 1) ue();
                        for (int j = 0; j < (s == 0 ? 16 : 64); j++) ue();
                    }
                }
            }
            skip(2);
            if (read(1) == 1) { skip(8); ue(); ue(); skip(1); }
            int sets = ue(), previous = 0;
            if (sets > 64) throw new IllegalArgumentException();
            for (int i = 0; i < sets; i++) {
                if (i != 0 && read(1) != 0) {
                    skip(1); ue();
                    int used = 0;
                    for (int j = 0; j <= previous; j++) if (read(1) != 0 || read(1) != 0) used++;
                    previous = used;
                } else {
                    previous = ue() + ue();
                    if (previous > 64) throw new IllegalArgumentException();
                    for (int j = 0; j < previous; j++) { ue(); skip(1); }
                }
            }
            if (read(1) != 0) {
                int n = ue();
                if (n > 32 || poc > 16) throw new IllegalArgumentException();
                skip(n * (poc + 1));
            }
            skip(2);
            if (read(1) == 0) return;
            if (read(1) != 0 && read(8) == 255) skip(32);
            if (read(1) != 0) skip(1);
            if (read(1) == 0) return;
            skip(3);
            fullRange = read(1);
            if (read(1) != 0) { primaries = read(8); transfer = read(8); matrix = read(8); }
        }
        private void skip(int n) {
            if (n < 0 || pos+n > len*8) throw new IllegalArgumentException();
            pos += n;
        }
        private int read(int n) {
            int offset = pos, v = 0;
            skip(n);
            for (int i = offset; i < pos; i++) v = 2*v + ((rbsp[i>>3] >> (7-(i&7))) & 1);
            return v;
        }
        private int ue() {
            int n = 0;
            while (read(1) == 0) if (++n > 24) throw new IllegalArgumentException();
            return (1<<n)-1+read(n);
        }
    }
}
