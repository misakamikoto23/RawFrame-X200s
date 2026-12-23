package lab.x200s.probe;

import android.graphics.ImageFormat;
import android.hardware.DataSpace;
import android.hardware.HardwareBuffer;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.DynamicRangeProfiles;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Range;
import android.util.Size;
import android.view.Surface;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static android.hardware.camera2.CameraCharacteristics.*;
import static android.media.MediaFormat.*;

/** Single-stream HLG10 input probe. No files, microphone, preview, or camera ownership. */
final class HlgStream {
    interface Sink {
        /** Borrowed until return. Consume the pixels synchronously on this worker. */
        void frame(Image p010) throws Exception;
    }

    private static final int W = 3840, H = 2160, P010 = ImageFormat.YCBCR_P010;
    private static final int MAIN10 = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10;
    private static final int WINDOW_MS = 2700, MAX_BYTES = 36 * 1024 * 1024;
    private final CameraDevice device;
    private final CameraCharacteristics info;
    private final Handler events;
    private final AtomicBoolean cancel;
    private final Sink sink;
    private final int fps;
    private final JSONObject out = new JSONObject();
    private final JSONArray warnings = new JSONArray(), errors = new JSONArray();
    private final ArrayList<Long> timestamps = new ArrayList<>();
    private final ArrayList<Packet> packets = new ArrayList<>();
    private boolean offline, sinkEntered;
    private long firstWall, lastWall, totalSink, maxSink;
    private int bytes;
    private Range<Integer> ae;
    private CameraStats stats = new CameraStats();

    static JSONObject run(CameraDevice device, CameraCharacteristics info, Handler events,
                          AtomicBoolean cancel, Sink sink, int fps) throws Exception {
        return run(device, info, events, cancel, sink, fps, false);
    }

    static JSONObject run(CameraDevice device, CameraCharacteristics info, Handler events,
                          AtomicBoolean cancel, Sink sink, int fps, boolean forceOffline) throws Exception {
        return run(device,info,events,cancel,sink,fps,forceOffline,WINDOW_MS);
    }
    private int directDuration=WINDOW_MS;
    static JSONObject run(CameraDevice device, CameraCharacteristics info, Handler events,
                          AtomicBoolean cancel, Sink sink, int fps, boolean forceOffline,int directMs) throws Exception {
        HlgStream test=new HlgStream(device, info, events, cancel, sink, fps);
        test.directDuration=directMs;return test.run(forceOffline);
    }

    private HlgStream(CameraDevice device, CameraCharacteristics info, Handler events,
                      AtomicBoolean cancel, Sink sink, int fps) {
        this.device = device;
        this.info = info;
        this.events = events;
        this.cancel = cancel;
        this.sink = sink;
        this.fps = fps;
    }

    private JSONObject run(boolean forceOffline) throws Exception {
        long started = now();
        String status = "error";
        offline = forceOffline;
        out.put("width", W).put("height", H).put("cameraId", device.getId())
                .put("forceOffline", forceOffline)
                .put("requestedFps", fps).put("requestedProfile", "HLG10")
                .put("warnings", warnings).put("errors", errors);
        try {
            check();
            if (Looper.myLooper() == events.getLooper())
                throw new IllegalArgumentException("采集与回调必须使用不同线程");
            DynamicRangeProfiles profiles = info.get(REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES);
            if (profiles == null || !profiles.getSupportedProfiles().contains(DynamicRangeProfiles.HLG10))
                throw new UnsupportedOperationException("相机未公开 HLG10");
            Range<Integer>[] ranges = info.get(CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            if (ranges != null) for (Range<Integer> r : ranges)
                if (r.getUpper() == fps && (ae == null || r.getLower() > ae.getLower())) ae = r;
            if (ae == null || fps <= 0) throw new UnsupportedOperationException("无匹配的 AE 帧率档位");
            out.put("aeRange", new JSONArray().put(ae.getLower()).put(ae.getUpper()));
            if (ae.getLower() != fps) warnings.put("AE 帧率可变");
            try {
                if (!forceOffline) direct();
            } catch (CancellationException | InterruptedException e) {
                throw e;
            } catch (Exception | LinkageError e) {
                // A sink may already have submitted GPU work. Never splice two time bases.
                if (sinkEntered) throw e;
                out.put("directError", describe(e)).put("directElapsedMs", now() - started);
                JSONObject directStats = new JSONObject();
                stats.publish(directStats);
                out.put("directCamera", directStats);
                check();
                offline = true;
                stats = new CameraStats();
                warnings.put("直出失败，改为内存 HEVC Main10 短片硬解。离线吞吐不等于实时拍摄帧率");
            }
            if (offline) {
                if (forceOffline) warnings.put("强制 HLG10 编解码验证，离线处理帧率不代表实时拍摄速度");
                encode();
                check();
                decode();
            }
            check();
            if (timestamps.size() < 2 || timestamps.get(timestamps.size() - 1) <= timestamps.get(0))
                throw new IOException("可用 P010 图像或有效时间戳不足");
            status = "ok";
        } catch (CancellationException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            status = "cancelled";
        } catch (Exception | LinkageError e) {
            status = cancel.get() ? "cancelled" : e instanceof UnsupportedOperationException ? "unsupported" : "error";
            String message = describe(e);
            if (offline) out.put("offlineError", message);
            if (out.has("directError")) errors.put(out.optString("directError"));
            errors.put(message);
            out.put("error", message);
        } finally {
            for (Packet p : packets) Arrays.fill(p.data, (byte) 0);
            packets.clear();
        }
        stats.publish(out);
        report();
        boolean ok = "ok".equals(status);
        String summary = ok ? String.format(java.util.Locale.ROOT,
                "%s 4K P010，%d 帧，图像 %.2f fps，处理 %.2f fps",
                offline ? "HEVC 离线硬解" : "HLG10 直出", timestamps.size(), out.getDouble("fps"), out.getDouble("wallFps"))
                : "cancelled".equals(status) ? "HLG10 采集已取消" : out.optString("error", "HLG10 采集失败");
        return out.put("mode", offline ? "offline" : "direct").put("offline", offline)
                .put("path", offline ? "HLG10 -> HEVC Main10 -> P010" : "HLG10 -> ImageReader P010")
                .put("ok", ok).put("success", ok).put("status", status).put("summary", summary).put("elapsedMs", now() - started);
    }

    private static long now() { return SystemClock.elapsedRealtime(); }
    private void check() {
        if (cancel.get() || Thread.currentThread().isInterrupted()) throw new CancellationException();
    }
    private static String describe(Throwable e) {
        String text = e.toString();
        if (e instanceof MediaCodec.CodecException)
            text += " " + ((MediaCodec.CodecException) e).getDiagnosticInfo();
        return text;
    }

    private void direct() throws Exception {
        StreamConfigurationMap map = info.get(SCALER_STREAM_CONFIGURATION_MAP);
        Size[] sizes = map == null ? null : map.getOutputSizes(P010);
        if (sizes == null || !Arrays.asList(sizes).contains(new Size(W, H)))
            throw new UnsupportedOperationException("未声明 4K P010 输出");
        out.put("p010MinDurationNs", map.getOutputMinFrameDuration(P010, new Size(W, H)));
        try (ImageReader reader = ImageReader.newInstance(W, H, P010, 3, HardwareBuffer.USAGE_CPU_READ_OFTEN);
             Session session = new Session()) {
            session.start(reader.getSurface());
            long begin = now(), end = begin + 4000, last = begin;
            while (now() < end) {
                check();
                try (Image image = reader.acquireNextImage()) {
                    if (image == null) {
                        if (!timestamps.isEmpty() && now() - last > 1300)
                            throw new TimeoutException("P010 直出中断");
                        Thread.sleep(2);
                        continue;
                    }
                    if (timestamps.isEmpty()) {
                        out.put("firstImageMs", now() - begin);
                        end = now() + directDuration;
                    }
                    consume(image);
                    last = now();
                }
            }
            if (timestamps.isEmpty()) throw new TimeoutException("4 秒内未收到 P010 图像");
        }
    }

    private void consume(Image image) throws Exception {
        check();
        if (image == null) throw new IOException("解码器未交付可读 Image");
        if (image.getFormat() != P010 || image.getWidth() != W || image.getHeight() != H
                || image.getCropRect().width() != W || image.getCropRect().height() != H)
            throw new IOException("未得到 4K P010，收到 format=" + image.getFormat() + " crop=" + image.getCropRect());
        long t = image.getTimestamp();
        if (!timestamps.isEmpty() && t <= timestamps.get(timestamps.size() - 1))
            throw new IOException("P010 时间戳重复或倒退 " + t);
        if (timestamps.isEmpty()) describeImage(image);
        long start = SystemClock.elapsedRealtimeNanos();
        sinkEntered = true;
        sink.frame(image);
        long end = SystemClock.elapsedRealtimeNanos();
        if (timestamps.isEmpty()) firstWall = end;
        lastWall = end;
        timestamps.add(t);
        totalSink += end - start;
        maxSink = Math.max(maxSink, end - start);
    }

    private void describeImage(Image image) throws Exception {
        Image.Plane[] planes = image.getPlanes();
        if (planes.length < 2 || planes[0].getPixelStride() != 2 || planes[1].getPixelStride() != 4)
            throw new IOException("P010 平面布局不匹配，planes=" + planes.length);
        int ds;
        try { ds = image.getDataSpace(); }
        catch (UnsupportedOperationException e) { ds = DataSpace.DATASPACE_UNKNOWN; }
        int transfer = DataSpace.getTransfer(ds), std = DataSpace.getStandard(ds);
        if ((transfer != 0 && transfer != DataSpace.TRANSFER_HLG)
                || (std != 0 && std != DataSpace.STANDARD_BT2020))
            throw new IOException("图像色彩标记与 HLG BT.2020 冲突，dataspace=" + ds);
        if (transfer == 0 || std == 0) warnings.put("图像色彩标记不完整，依据 HLG10 会话或码流配置解释");
        Image.Plane y = planes[0];
        ByteBuffer b = y.getBuffer().duplicate().order(ByteOrder.LITTLE_ENDIAN);
        int min = 1023, max = 0, lowBits = 0, padding = 0;
        int base = b.position(), stride = y.getRowStride();
        for (int row = 15; row < H; row += 60) for (int col = 15; col < W; col += 60) {
            int raw = b.getShort(base + row * stride + col * 2) & 65535;
            int code = raw >>> 6;
            min = Math.min(min, code);
            max = Math.max(max, code);
            if ((raw & 63) != 0) padding++;
            if ((code & 3) != 0) lowBits++;
        }
        if (max == 0 || padding != 0) throw new IOException("P010 亮度全零或位对齐错误，max=" + max + " padding=" + padding);
        if (lowBits == 0) warnings.put("首帧亮度抽样低两位均为零，无法确认有效精度");
        out.put("format", "YCBCR_P010").put("bitDepth", 10).put("dataSpace", ds)
                .put("colorTransfer", transfer).put("colorStandard", std).put("colorRange", DataSpace.getRange(ds))
                .put("imageHlgTagged", transfer == DataSpace.TRANSFER_HLG && std == DataSpace.STANDARD_BT2020)
                .put("planes", planes.length).put("yStride", y.getRowStride()).put("uvStride", planes[1].getRowStride())
                .put("firstMinY10", min).put("firstMaxY10", max).put("firstLowBitsNonzero", lowBits);
    }

    private void report() throws JSONException {
        int n = timestamps.size(), dropped = 0;
        long span = n > 1 ? timestamps.get(n - 1) - timestamps.get(0) : 0;
        long maxGap = 0;
        for (int i = 1; i < n; i++) {
            long dt = timestamps.get(i) - timestamps.get(i - 1);
            maxGap = Math.max(maxGap, dt);
            dropped += Math.max(0, (int) Math.round(dt * (double) fps / 1e9) - 1);
        }
        double rate = span > 0 ? (n - 1) * 1e9 / span : 0;
        double wall = lastWall > firstWall ? (n - 1) * 1e9 / (lastWall - firstWall) : 0;
        if (n > 0 && Math.abs(rate - fps) > fps * .05) warnings.put("图像时间戳帧率偏离目标超过 5%");
        if (n > 0 && wall < fps * .95) warnings.put("实际处理吞吐低于目标帧率的 95%");
        if (dropped > 0) warnings.put("帧间隔存在跳变。缺帧估算也可能包含相机降帧");
        if (stats.active != null && !"2".equals(stats.active)) warnings.put("活动镜头 ID 与预期主摄 2 不同");
        out.put("frames", n).put("fps", rate).put("wallFps", wall)
                .put("firstTimestampNs", n == 0 ? JSONObject.NULL : timestamps.get(0))
                .put("lastTimestampNs", n == 0 ? JSONObject.NULL : timestamps.get(n - 1))
                .put("spanMs", span / 1e6).put("wallMs", (lastWall - firstWall) / 1e6)
                .put("timestampsNs", new JSONArray(timestamps)).put("maxGapUs", maxGap / 1000.0)
                .put("estimatedDropped", dropped).put("sinkMeanMs", n > 0 ? totalSink / (n * 1e6) : 0)
                .put("sinkMaxMs", maxSink / 1e6).put("rateMet", n > 1 && rate >= fps * .95 && wall >= fps * .95);
    }

    private static final class CameraStats extends CameraCaptureSession.CaptureCallback {
        int count, failures;
        long first, last;
        String active;
        Float focal;
        final LinkedHashSet<String> ids = new LinkedHashSet<>();
        @Override public synchronized void onCaptureCompleted(CameraCaptureSession s, CaptureRequest req,
                                                              TotalCaptureResult r) {
            Long t = r.get(CaptureResult.SENSOR_TIMESTAMP);
            if (t != null) {
                if (count++ == 0) first = t;
                last = t;
            }
            String id = r.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID);
            if (id != null) { active = id; ids.add(id); }
            focal = r.get(CaptureResult.LENS_FOCAL_LENGTH);
        }
        @Override public synchronized void onCaptureFailed(CameraCaptureSession s, CaptureRequest req, CaptureFailure f) {
            failures++;
        }
        synchronized void publish(JSONObject target) throws JSONException {
            target.put("activePhysicalId", active == null ? JSONObject.NULL : active)
                    .put("activePhysicalIds", new JSONArray(ids)).put("cameraFrames", count)
                    .put("captureFailures", failures).put("sensorFps", last > first ? (count - 1) * 1e9 / (last - first) : 0);
            if (focal != null && Float.isFinite(focal)) target.put("focalLengthMm", (double) focal);
        }
    }

    private final class Session extends CameraCaptureSession.StateCallback implements AutoCloseable {
        final CountDownLatch ready = new CountDownLatch(1), closed = new CountDownLatch(1);
        volatile CameraCaptureSession session;
        boolean abandoned;
        void start(Surface surface) throws Exception {
            check();
            OutputConfiguration target = new OutputConfiguration(surface);
            target.setDynamicRangeProfile(DynamicRangeProfiles.HLG10);
            SessionConfiguration cfg = new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                    Collections.singletonList(target), events::post, this);
            CaptureRequest.Builder req = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
            req.addTarget(surface);
            req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, ae);
            Range<Float> zoom = info.get(CONTROL_ZOOM_RATIO_RANGE);
            if (zoom != null && zoom.contains(1f)) req.set(CaptureRequest.CONTROL_ZOOM_RATIO, 1f);
            CaptureRequest request = req.build();
            cfg.setSessionParameters(request);
            device.createCaptureSession(cfg);
            long end = now() + 4500;
            while (!ready.await(40, TimeUnit.MILLISECONDS)) {
                check();
                if (now() > end) throw new TimeoutException("HLG10 会话配置超时");
            }
            check();
            if (session == null) throw new IOException("相机拒绝 HLG10 会话配置");
            session.setRepeatingRequest(request, stats, events);
        }
        @Override public void onConfigured(CameraCaptureSession configured) {
            synchronized (this) {
                if (!abandoned) {
                    session = configured;
                    ready.countDown();
                    return;
                }
            }
            try { configured.close(); } catch (RuntimeException ignored) {}
        }
        @Override public void onConfigureFailed(CameraCaptureSession s) {
            ready.countDown();
            try { s.close(); } catch (RuntimeException ignored) {}
        }
        @Override public void onClosed(CameraCaptureSession ignored) { closed.countDown(); }
        @Override public void close() {
            synchronized (this) { abandoned = true; }
            if (session == null) return;
            try { session.stopRepeating(); } catch (Exception ignored) {}
            try { session.close(); } catch (RuntimeException ignored) {}
            try {
                long end = now() + 600;
                while (!cancel.get() && now() < end && !closed.await(30, TimeUnit.MILLISECONDS)) { }
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    private static final class Packet {
        final long pts;
        final int flags;
        final byte[] data;
        Packet(MediaCodec.BufferInfo buf, ByteBuffer encoded) {
            pts = buf.presentationTimeUs;
            flags = buf.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME;
            data = new byte[buf.size];
            encoded.get(data);
        }
    }

    private MediaFormat stream;

    private MediaCodec hardware(boolean encoder) throws Exception {
        String fallback = null;
        for (MediaCodecInfo c : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (!c.isHardwareAccelerated() || c.isAlias() || c.isEncoder() != encoder
                    || !Arrays.asList(c.getSupportedTypes()).contains(MIMETYPE_VIDEO_HEVC)) continue;
            MediaCodecInfo.CodecCapabilities caps = c.getCapabilitiesForType(MIMETYPE_VIDEO_HEVC);
            if (caps.getVideoCapabilities() == null || !caps.getVideoCapabilities().isSizeSupported(W,H)) continue;
            boolean profile = false;
            for (MediaCodecInfo.CodecProfileLevel p : caps.profileLevels)
                profile |= p.profile == MAIN10 || (!encoder && p.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10);
            if (!profile) continue;
            if (!encoder && fallback == null) fallback = c.getName();
            for (int color : caps.colorFormats) {
                if (color == (encoder ? MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                        : MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010))
                    return MediaCodec.createByCodecName(c.getName());
            }
        }
        if (fallback != null) {
            warnings.put("硬解未声明 P010，尝试请求并核对实际图像格式");
            return MediaCodec.createByCodecName(fallback);
        }
        throw new UnsupportedOperationException("未发现 4K HEVC Main10 硬件" + (encoder ? "编码器" : "解码器"));
    }

    private void encode() throws Exception {
        long start = now();
        MediaCodec codec = hardware(true);
        Surface surface = null;
        try {
            out.put("encoder", codec.getName());
            MediaFormat f = MediaFormat.createVideoFormat(MIMETYPE_VIDEO_HEVC, W, H);
            f.setInteger(KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            f.setInteger(KEY_FRAME_RATE, fps);
            f.setInteger(KEY_BIT_RATE, (int) Math.min(60_000_000, W * (double) H * fps * .18));
            f.setInteger(KEY_I_FRAME_INTERVAL, 1);
            f.setInteger(KEY_MAX_B_FRAMES, 0);
            f.setInteger(KEY_COLOR_TRANSFER, COLOR_TRANSFER_HLG);
            f.setInteger(KEY_COLOR_STANDARD, COLOR_STANDARD_BT2020);
            f.setInteger(KEY_COLOR_RANGE, COLOR_RANGE_LIMITED);
            f.setInteger(KEY_PROFILE, MAIN10);
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            surface = codec.createInputSurface();
            codec.start();
            try (Session s = new Session()) {
                s.start(surface);
                long end = now() + 4000;
                while (now() < end) {
                    check();
                    boolean first = packets.isEmpty();
                    if (drain(codec)) throw new IOException("编码器提前结束");
                    if (first && !packets.isEmpty()) end = now() + WINDOW_MS;
                }
            }
            check();
            if (packets.isEmpty()) throw new TimeoutException("未收到 HEVC 编码帧");
            codec.signalEndOfInputStream();
            long end = now() + 1800;
            while (!drain(codec)) {
                check();
                if (now() >= end) throw new TimeoutException("编码尾帧超时");
            }
            long span = packets.get(packets.size() - 1).pts - packets.get(0).pts;
            out.put("encodedFrames", packets.size()).put("encodedBytes", bytes)
                    .put("encodedFps", span > 0 ? (packets.size()-1)*1e6/span : 0)
                    .put("encodeMs", now() - start).put("encodedFormat", String.valueOf(stream));
            if (stream == null || stream.getInteger(KEY_PROFILE,-1) != MAIN10
                    || stream.getInteger(KEY_COLOR_TRANSFER,-1) != COLOR_TRANSFER_HLG
                    || stream.getInteger(KEY_COLOR_STANDARD,-1) != COLOR_STANDARD_BT2020)
                throw new IOException("HEVC 输出未确认 Main10、BT.2020 与 HLG");
        } finally {
            release(codec);
            if (surface != null) surface.release();
        }
    }

    private boolean drain(MediaCodec codec) throws Exception {
        MediaCodec.BufferInfo b = new MediaCodec.BufferInfo();
        int index = codec.dequeueOutputBuffer(b, 12_000);
        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            stream = codec.getOutputFormat();
            // Preserve the actual encoder report even if EOS or decoding subsequently fails.
            int profile = stream.getInteger(KEY_PROFILE, -1);
            int transfer = stream.getInteger(KEY_COLOR_TRANSFER, -1);
            int standard = stream.getInteger(KEY_COLOR_STANDARD, -1);
            out.put("encodedFormat", stream.toString()).put("encodedProfile", profile)
                    .put("encodedTransfer", transfer).put("encodedStandard", standard)
                    .put("encodedRange", stream.getInteger(KEY_COLOR_RANGE, -1))
                    .put("encodedMain10", profile == MAIN10)
                    .put("encodedHlgTagged", transfer == COLOR_TRANSFER_HLG && standard == COLOR_STANDARD_BT2020);
        }
        if (index < 0) return false;
        try {
            if (b.size > 0 && (b.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                if ((b.flags & MediaCodec.BUFFER_FLAG_PARTIAL_FRAME) != 0) throw new IOException("编码帧不完整");
                if (b.size > MAX_BYTES - bytes) throw new IOException("短片超出内存上限");
                if (packets.isEmpty() && (b.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) == 0)
                    throw new IOException("首帧不是 HEVC 关键帧");
                ByteBuffer src = codec.getOutputBuffer(index);
                if (src == null || src.remaining() != b.size) throw new IOException("编码缓冲区不可读");
                packets.add(new Packet(b, src));
                bytes += b.size;
            }
            return (b.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
        } finally { codec.releaseOutputBuffer(index, false); }
    }

    private void decode() throws Exception {
        long start = now();
        MediaCodec dec = hardware(false);
        try {
            out.put("decoder", dec.getName());
            MediaFormat f = MediaFormat.createVideoFormat(MIMETYPE_VIDEO_HEVC, W, H);
            f.setInteger(KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010);
            f.setInteger(KEY_PROFILE, MAIN10);
            // In verification mode let the decoder derive colour solely from the stream.
            if (!out.optBoolean("forceOffline")) {
                f.setInteger(KEY_COLOR_TRANSFER, COLOR_TRANSFER_HLG);
                f.setInteger(KEY_COLOR_STANDARD, COLOR_STANDARD_BT2020);
                f.setInteger(KEY_COLOR_RANGE, stream.getInteger(KEY_COLOR_RANGE, COLOR_RANGE_LIMITED));
            }
            f.setByteBuffer("csd-0", stream.getByteBuffer("csd-0").duplicate());
            int max = 0;
            for (Packet p : packets) max = Math.max(max, p.data.length);
            f.setInteger(KEY_MAX_INPUT_SIZE, max);
            dec.configure(f, null, null, 0);
            dec.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int next = 0;
            boolean inputEos = false;
            long end = now() + 4000;
            while (now() < start + 18000) {
                check();
                if (now() > end) throw new TimeoutException("硬解 P010 超时");
                if (!inputEos) {
                    int i = dec.dequeueInputBuffer(0);
                    if (i >= 0) {
                        if (next < packets.size()) {
                            Packet p = packets.get(next++);
                            ByteBuffer dst = dec.getInputBuffer(i);
                            if (dst == null || dst.capacity() < p.data.length) throw new IOException("解码输入空间不足");
                            dst.clear();
                            dst.put(p.data);
                            dec.queueInputBuffer(i, 0, p.data.length, p.pts, p.flags);
                        } else {
                            dec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputEos = true;
                        }
                    }
                }
                int i = dec.dequeueOutputBuffer(info, 5000);
                if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat actual = dec.getOutputFormat();
                    int transfer = actual.getInteger(KEY_COLOR_TRANSFER, -1);
                    int standard = actual.getInteger(KEY_COLOR_STANDARD, -1);
                    out.put("decodedFormat", actual.toString()).put("decodedTransfer", transfer)
                            .put("decodedStandard", standard).put("decodedRange", actual.getInteger(KEY_COLOR_RANGE, -1))
                            .put("decodedHlgTagged", transfer == COLOR_TRANSFER_HLG && standard == COLOR_STANDARD_BT2020);
                }
                if (i < 0) continue;
                try {
                    if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        try (Image image = dec.getOutputImage(i)) { consume(image); }
                        end = now() + 4000;
                    }
                } finally { dec.releaseOutputBuffer(i, false); }
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    if (timestamps.size() != packets.size()) throw new IOException("解码帧数与编码不一致");
                    return;
                }
            }
            throw new TimeoutException("离线硬解超过时间上限");
        } finally {
            release(dec);
            out.put("decodeMs", now() - start);
        }
    }

    private static void release(MediaCodec codec) {
        try { codec.stop(); } catch (RuntimeException ignored) {}
        try { codec.release(); } catch (RuntimeException ignored) {}
    }
}
