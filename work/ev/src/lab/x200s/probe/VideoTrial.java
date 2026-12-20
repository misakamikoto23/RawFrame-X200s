package lab.x200s.probe;

import android.graphics.Rect;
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
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecInfo.CodecCapabilities;
import android.media.MediaCodecInfo.CodecProfileLevel;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Range;
import android.util.Size;
import android.view.Surface;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static android.hardware.camera2.CameraCharacteristics.*;
import static android.media.MediaFormat.*;

/** Synchronous worker-thread probe. The caller keeps ownership of the camera and callback thread. */
final class VideoTrial {
    private VideoTrial() {}

    static JSONObject run(CameraDevice device, CameraCharacteristics info, int width, int height,
                          int fps, boolean hlg, float zoom, Handler handler, AtomicBoolean cancel)
            throws Exception {
        return run(device, info, width, height, fps, hlg, zoom, handler, cancel, null, false);
    }

    static JSONObject run(CameraDevice device, CameraCharacteristics info, int width, int height,
                          int fps, boolean hlg, float zoom, Handler handler, AtomicBoolean cancel,
                          String physicalId, boolean manual60) throws Exception {
        JSONArray warnings = new JSONArray();
        JSONObject out = new JSONObject().put("cameraId", device.getId())
                .put("forcedPhysicalId", physicalId == null ? JSONObject.NULL : physicalId)
                .put("manual60", manual60)
                .put("width", width).put("height", height).put("requestedFps", fps)
                .put("requestedHlg", hlg).put("requestedZoom", Float.isFinite(zoom) ? (Object) zoom : JSONObject.NULL)
                .put("encodedFrames", 0).put("measuredFps", 0.0).put("warnings", warnings)
                .put("scope", "单路编码约 3 秒，无预览、无录音、不保存媒体。帧率按编码输出时间戳计算。");
        SessionGate gate = new SessionGate();
        CameraStats camera = new CameraStats(physicalId);
        Encoder encoder = new Encoder();
        Samples samples = new Samples();
        String status = "error", summary = "编码未完成";
        try {
            check(cancel);
            if (Looper.myLooper() == handler.getLooper())
                throw new IllegalArgumentException("采集与回调需要不同线程");
            if (width <= 0 || height <= 0 || fps <= 0 || zoom <= 0 || !Float.isFinite(zoom))
                throw new IllegalArgumentException("请求参数无效");
            if (physicalId != null && (Build.VERSION.SDK_INT < 28 || !info.getPhysicalCameraIds().contains(physicalId)))
                throw new UnsupportedOperationException("该逻辑相机没有公开物理镜头 " + physicalId);
            if (manual60 && fps != 60) throw new IllegalArgumentException("手动 60 帧试验需要设置 60 fps");
            if (hlg && (Build.VERSION.SDK_INT < 33 || !Hdr.available(info)))
                throw new UnsupportedOperationException("此相机未公开 HLG10 和 10 位输出");
            Size size = new Size(width, height);
            StreamConfigurationMap map = info.get(SCALER_STREAM_CONFIGURATION_MAP);
            Size[] sizes = map == null ? null : map.getOutputSizes(MediaCodec.class);
            if (sizes == null || !Arrays.asList(sizes).contains(size))
                throw new UnsupportedOperationException("相机未声明该编码输出尺寸");
            long minNs = map.getOutputMinFrameDuration(MediaCodec.class, size);
            out.put("minFrameDurationNs", minNs);
            if (minNs > 0 && minNs * (double) fps > 1.01e9)
                warnings.put("该尺寸声明的最短帧周期长于目标帧周期");
            CaptureRequest.Builder builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
            Range<Integer> ae = selectRange(info, fps);
            if (ae != null) {
                out.put("requestedAeRange", new JSONArray().put(ae.getLower()).put(ae.getUpper()));
                if (!manual60 && ae.getLower() != fps) warnings.put("相机只提供可变帧率 " + ae + "，不能锁帧");
                builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, ae);
            } else if (!manual60) {
                throw new UnsupportedOperationException("普通录像无上限为 " + fps + " fps 的 AE 档位");
            }
            if (manual60) setManual60(info, builder, out);
            setZoom(builder, info, zoom, warnings);
            encoder.open(width, height, fps, hlg, out, warnings, cancel);
            check(cancel);
            builder.addTarget(encoder.surface);
            CaptureRequest request = builder.build();
            if (Build.VERSION.SDK_INT >= 28) {
                Api28.create(device, encoder.surface, hlg, gate, request, handler, physicalId);
            } else {
                device.createCaptureSession(Collections.singletonList(encoder.surface), gate, handler);
            }
            CameraCaptureSession session = gate.await(cancel);
            check(cancel);
            session.setRepeatingRequest(request, camera, handler);
            samples.collect(encoder.codec, cancel);
            check(cancel);
            samples.publish(out, warnings, fps);
            if (samples.format == null || samples.pts.size() < 2 || samples.spanUs() <= 0)
                throw new IllegalStateException("编码输出或时间戳不足，无法计算帧率");
            if (samples.format.getInteger(KEY_WIDTH) != width || samples.format.getInteger(KEY_HEIGHT) != height)
                throw new IllegalStateException("编码输出尺寸与请求不符");
            if (hlg && !Hdr.verify(samples.format, out, warnings))
                throw new IllegalStateException("编码有输出，但未能核实 Main10、10 位、BT.2020 和 HLG");
            if (samples.spanUs() < 1_000_000L || samples.lastMs - samples.firstMs < 1000)
                throw new IllegalStateException("有效编码时间不足 1 秒");
            status = "ok";
            summary = String.format(Locale.ROOT, "%s 编码 %d 帧，实测 %.2f fps（目标 %d）",
                    hlg ? "HLG10" : "SDR", samples.pts.size(), out.getDouble("measuredFps"), fps);
        } catch (CancellationException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            status = "cancelled";
            summary = "已取消录像短测";
        } catch (UnsupportedOperationException e) {
            status = "unsupported";
            summary = e.getMessage() == null ? "不支持此录制组合" : e.getMessage();
        } catch (Exception | LinkageError e) {
            out.put("error", e.toString());
            summary = "短测未通过：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        } finally {
            gate.close(cancel);
            encoder.close();
        }
        if (cancel.get()) {
            status = "cancelled";
            summary = "已取消录像短测";
        }
        camera.publish(out, warnings);
        if ("ok".equals(status) && warnings.length() != 0)
            summary += "。注意：" + warnings.optString(0);
        return out.put("summary", summary).put("status", status);
    }

    private static void check(AtomicBoolean cancel) {
        if (cancel.get() || Thread.currentThread().isInterrupted()) throw new CancellationException();
    }

    private static Range<Integer> selectRange(CameraCharacteristics info, int fps) {
        Range<Integer>[] ranges = info.get(CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        Range<Integer> best = null;
        if (ranges != null) for (Range<Integer> r : ranges) {
            if (r.getUpper() == fps && (best == null || r.getLower() > best.getLower())) best = r;
        }
        return best;
    }

    private static void setManual60(CameraCharacteristics info, CaptureRequest.Builder builder,
                                    JSONObject out) throws JSONException {
        int[] caps = info.get(REQUEST_AVAILABLE_CAPABILITIES);
        boolean manual = false;
        if (caps != null) for (int v : caps) manual |= v == REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR;
        Range<Long> times = info.get(SENSOR_INFO_EXPOSURE_TIME_RANGE);
        Range<Integer> isoRange = info.get(SENSOR_INFO_SENSITIVITY_RANGE);
        Long maxNs = info.get(SENSOR_INFO_MAX_FRAME_DURATION);
        long frame = 16_666_667L;
        if (!manual || times == null || isoRange == null || times.getLower() > frame
                || (maxNs != null && maxNs < frame))
            throw new UnsupportedOperationException("当前相机不支持该手动曝光试验");
        long exposure = times.clamp(8_000_000L);
        int iso = isoRange.clamp(400);
        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
        builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure);
        builder.set(CaptureRequest.SENSOR_FRAME_DURATION, frame);
        builder.set(CaptureRequest.SENSOR_SENSITIVITY, iso);
        out.put("requestedExposureNs", exposure).put("requestedFrameDurationNs", frame).put("requestedIso", iso);
    }

    private static void setZoom(CaptureRequest.Builder b, CameraCharacteristics info, float zoom,
                                JSONArray warnings) {
        if (Build.VERSION.SDK_INT >= 30) {
            Range<Float> range = info.get(CONTROL_ZOOM_RATIO_RANGE);
            if (range != null && range.contains(zoom)) {
                b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom);
                return;
            }
        }
        if (zoom == 1f) return;
        Rect rect = info.get(SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        Float max = info.get(SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
        if (rect == null || max == null || zoom < 1f || zoom > max)
            throw new UnsupportedOperationException("相机未公开此变焦范围");
        int dx = (int) ((rect.width() - rect.width() / zoom) * .5f);
        int dy = (int) ((rect.height() - rect.height() / zoom) * .5f);
        b.set(CaptureRequest.SCALER_CROP_REGION, new Rect(rect.left + dx, rect.top + dy,
                rect.right - dx, rect.bottom - dy));
        warnings.put("使用中心裁切，不代表切换了物理镜头");
    }

    private static final class Api28 {
        static void create(CameraDevice camera, Surface surface, boolean hlg, SessionGate gate,
                           CaptureRequest request, Handler handler, String physicalId) throws Exception {
            OutputConfiguration output = new OutputConfiguration(surface);
            if (physicalId != null) output.setPhysicalCameraId(physicalId);
            if (hlg && Build.VERSION.SDK_INT >= 33) Hdr.enable(output);
            SessionConfiguration conf = new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                    Collections.singletonList(output), handler::post, gate);
            conf.setSessionParameters(request);
            camera.createCaptureSession(conf);
        }
    }

    private static final class SessionGate extends CameraCaptureSession.StateCallback {
        final CountDownLatch ready = new CountDownLatch(1), closed = new CountDownLatch(1);
        private volatile CameraCaptureSession session;
        private boolean abandoned;

        @Override public void onConfigured(CameraCaptureSession s) {
            synchronized (this) {
                if (!abandoned) {
                    session = s;
                    ready.countDown();
                    return;
                }
            }
            try { s.close(); } catch (RuntimeException ignored) {}
        }

        @Override public void onConfigureFailed(CameraCaptureSession s) {
            ready.countDown();
            try { s.close(); } catch (RuntimeException ignored) {}
        }

        @Override public void onClosed(CameraCaptureSession s) { closed.countDown(); }

        CameraCaptureSession await(AtomicBoolean cancel) throws Exception {
            long end = SystemClock.elapsedRealtime() + 4500;
            while (!ready.await(50, TimeUnit.MILLISECONDS)) {
                check(cancel);
                if (SystemClock.elapsedRealtime() > end) throw new TimeoutException("相机会话配置超时");
            }
            check(cancel);
            if (session == null) throw new UnsupportedOperationException("相机拒绝此次录制配置");
            return session;
        }

        void close(AtomicBoolean cancel) {
            synchronized (this) { abandoned = true; }
            if (session == null) return;
            try { session.stopRepeating(); } catch (Exception ignored) {}
            try { session.close(); } catch (RuntimeException ignored) {}
            try {
                long end = SystemClock.elapsedRealtime() + 550;
                while (!cancel.get() && SystemClock.elapsedRealtime() < end
                        && !closed.await(30, TimeUnit.MILLISECONDS)) { /* bounded */ }
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    private static final class Encoder {
        MediaCodec codec;
        Surface surface;

        void open(int w, int h, int fps, boolean hlg, JSONObject out, JSONArray warnings,
                  AtomicBoolean cancel) throws Exception {
            MediaCodecInfo[] all = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
            JSONArray failures = new JSONArray();
            out.put("codecAttemptsFailed", failures);
            String[] types = hlg ? new String[]{MIMETYPE_VIDEO_HEVC}
                    : new String[]{MIMETYPE_VIDEO_AVC, MIMETYPE_VIDEO_HEVC};
            boolean canClassify = Build.VERSION.SDK_INT >= 29;
            for (int pass = 0; pass < (canClassify ? 2 : 1); pass++) {
                for (String mime : types) for (MediaCodecInfo info : all) {
                    check(cancel);
                    if (!info.isEncoder() || !Arrays.asList(info.getSupportedTypes()).contains(mime)) continue;
                    if (canClassify && (info.isAlias() || info.isHardwareAccelerated() != (pass == 0))) continue;
                    try {
                        CodecCapabilities caps = info.getCapabilitiesForType(mime);
                        boolean hasSurface = false, main10 = false;
                        for (int color : caps.colorFormats) hasSurface |= color == CodecCapabilities.COLOR_FormatSurface;
                        for (CodecProfileLevel pl : caps.profileLevels) main10 |= pl.profile == CodecProfileLevel.HEVCProfileMain10;
                        if (!hasSurface || (hlg && !main10) || caps.getVideoCapabilities() == null
                                || !caps.getVideoCapabilities().areSizeAndRateSupported(w, h, fps)) continue;
                        int bps = caps.getVideoCapabilities().getBitrateRange().clamp(
                                (int) Math.min(120_000_000, w * (double) h * fps * .18));
                        MediaFormat format = MediaFormat.createVideoFormat(mime, w, h);
                        format.setInteger(KEY_COLOR_FORMAT, CodecCapabilities.COLOR_FormatSurface);
                        format.setInteger(KEY_FRAME_RATE, fps);
                        format.setInteger(KEY_I_FRAME_INTERVAL, 1);
                        format.setInteger(KEY_BIT_RATE, bps);
                        if (hlg) Hdr.configure(format);
                        codec = MediaCodec.createByCodecName(info.getName());
                        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                        surface = codec.createInputSurface();
                        codec.start();
                        out.put("encoder", info.getName()).put("mime", mime)
                                .put("requestedBitrateBps", bps).put("requestedFormat", format.toString());
                        if (canClassify) out.put("hardwareAccelerated", pass == 0);
                        if (pass == 1) warnings.put("当前编码器未声明硬件加速");
                        return;
                    } catch (java.io.IOException | RuntimeException e) {
                        failures.put(info.getName() + ": " + e);
                        close();
                    }
                }
            }
            if (failures.length() != 0) throw new IllegalStateException("可选编码器均未能启动");
            throw new UnsupportedOperationException(hlg ? "无匹配的 HEVC Main10 Surface 编码器" : "无匹配的 AVC/HEVC Surface 编码器");
        }

        void close() {
            if (codec != null) {
                try { codec.stop(); } catch (RuntimeException ignored) {}
                try { codec.release(); } catch (RuntimeException ignored) {}
                codec = null;
            }
            if (surface != null) {
                try { surface.release(); } catch (RuntimeException ignored) {}
                surface = null;
            }
        }
    }

    private static final class CameraStats extends CameraCaptureSession.CaptureCallback {
        final List<Long> stamps = new ArrayList<>();
        final LinkedHashSet<String> ids = new LinkedHashSet<>();
        final LinkedHashSet<Float> focal = new LinkedHashSet<>();
        final LinkedHashSet<Float> physicalFocal = new LinkedHashSet<>();
        final String physicalId;
        int physicalCount;
        long physicalFirstNs, physicalLastNs;
        int physicalStamps;
        Long exposure, duration;
        Integer iso, aeMode;
        boolean physicalReadFailed;
        int failed;
        Float zoom;
        Range<Integer> ae;

        CameraStats(String physicalId) { this.physicalId = physicalId; }

        @Override public synchronized void onCaptureCompleted(CameraCaptureSession session,
                CaptureRequest request, TotalCaptureResult result) {
            Long timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP);
            if (timestamp != null) stamps.add(timestamp);
            Float mm = result.get(CaptureResult.LENS_FOCAL_LENGTH);
            if (mm != null && Float.isFinite(mm)) focal.add(mm);
            ae = result.get(CaptureResult.CONTROL_AE_TARGET_FPS_RANGE);
            if (Build.VERSION.SDK_INT >= 29) {
                String id = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID);
                if (id != null) ids.add(id);
            }
            if (Build.VERSION.SDK_INT >= 30) zoom = result.get(CaptureResult.CONTROL_ZOOM_RATIO);
            CaptureResult selected = result;
            if (physicalId != null && Build.VERSION.SDK_INT >= 28) {
                try {
                    selected = Build.VERSION.SDK_INT >= 31 ? result.getPhysicalCameraTotalResults().get(physicalId)
                            : result.getPhysicalCameraResults().get(physicalId);
                } catch (RuntimeException e) {
                    physicalReadFailed = true;
                    return;
                }
                if (selected == null) return;
                physicalCount++;
                Float actual = selected.get(CaptureResult.LENS_FOCAL_LENGTH);
                if (actual != null && Float.isFinite(actual)) physicalFocal.add(actual);
                Long ns = selected.get(CaptureResult.SENSOR_TIMESTAMP);
                if (ns != null) {
                    if (physicalStamps++ == 0) physicalFirstNs = ns;
                    physicalLastNs = ns;
                }
            }
            exposure = selected.get(CaptureResult.SENSOR_EXPOSURE_TIME);
            duration = selected.get(CaptureResult.SENSOR_FRAME_DURATION);
            iso = selected.get(CaptureResult.SENSOR_SENSITIVITY);
            aeMode = selected.get(CaptureResult.CONTROL_AE_MODE);
        }

        @Override public synchronized void onCaptureFailed(CameraCaptureSession session,
                CaptureRequest request, CaptureFailure failure) { failed++; }

        synchronized void publish(JSONObject out, JSONArray warnings) throws JSONException {
            out.put("activePhysicalIds", new JSONArray(ids)).put("focalLengthsMm", new JSONArray(focal))
                    .put("physicalResultCount", physicalCount).put("physicalFocalLengthsMm", new JSONArray(physicalFocal))
                    .put("sensorMetadataSource", physicalId == null ? "logical" : "physical:" + physicalId)
                    .put("actualExposureNs", exposure == null ? JSONObject.NULL : exposure)
                    .put("actualFrameDurationNs", duration == null ? JSONObject.NULL : duration)
                    .put("actualIso", iso == null ? JSONObject.NULL : iso)
                    .put("actualAeMode", aeMode == null ? JSONObject.NULL : aeMode)
                    .put("captureFailures", failed).put("cameraFrames", stamps.size());
            if (physicalStamps > 1 && physicalLastNs > physicalFirstNs) {
                out.put("physicalSensorFps", (physicalStamps - 1) * 1e9 / (physicalLastNs - physicalFirstNs));
            }
            if (physicalId != null) {
                if (physicalReadFailed) warnings.put("读取指定物理镜头的回调失败");
                if (physicalCount == 0) warnings.put("未返回指定物理镜头的结果，不能确认实际镜头");
                else if (physicalFocal.isEmpty()) warnings.put("指定物理镜头未返回焦距");
            }
            if (out.optBoolean("manual60") && out.has("requestedExposureNs")) {
                if (exposure == null || duration == null || iso == null || aeMode == null) {
                    warnings.put("回读参数不完整，不能确认手动曝光与帧周期");
                } else {
                    boolean matched = aeMode == CaptureResult.CONTROL_AE_MODE_OFF
                            && Math.abs(exposure - out.getLong("requestedExposureNs")) <= 100_000L
                            && Math.abs(duration - out.getLong("requestedFrameDurationNs")) <= 200_000L
                            && Math.abs(iso - out.getInt("requestedIso")) <= 4;
                    out.put("manualSettingsMatched", matched);
                    if (!matched) warnings.put("最后一帧实际曝光、帧周期或 ISO 与手动请求不符");
                }
            }
            if (zoom != null && Float.isFinite(zoom)) out.put("reportedZoom", (double) zoom);
            if (ae != null) out.put("reportedAeRange", new JSONArray().put(ae.getLower()).put(ae.getUpper()));
            if (stamps.size() > 1) {
                long first = stamps.get(0), last = stamps.get(stamps.size() - 1);
                out.put("firstSensorTimestampNs", first).put("lastSensorTimestampNs", last);
                if (last > first) out.put("sensorFps", (stamps.size() - 1) * 1e9 / (last - first));
            }
            if (failed > 0) warnings.put("相机回调报告丢帧或失败");
            if (zoom != null && Math.abs(zoom - out.optDouble("requestedZoom", 1)) > .02)
                warnings.put("相机回报的变焦倍率与请求不一致");
            if (!out.optBoolean("manual60") && ae != null && ae.getUpper() != out.optInt("requestedFps"))
                warnings.put("相机回报的 AE 帧率范围与目标不一致");
            if (physicalId == null && ids.size() > 1) warnings.put("测试期间活动物理镜头发生变化");
            if (physicalId == null && ids.isEmpty() && out.optDouble("requestedZoom", 1) != 1)
                warnings.put("未回报活动物理 ID，不能确认镜头切换");
        }
    }

    private static final class Samples {
        final List<Long> pts = new ArrayList<>();
        final TreeSet<Long> sorted = new TreeSet<>();
        long firstMs, lastMs, bytes;
        int keyframes;
        MediaFormat format;

        void collect(MediaCodec codec, AtomicBoolean cancel) throws Exception {
            MediaCodec.BufferInfo buffer = new MediaCodec.BufferInfo();
            long deadline = SystemClock.elapsedRealtime() + 4000;
            while (SystemClock.elapsedRealtime() < deadline) {
                check(cancel);
                int index = codec.dequeueOutputBuffer(buffer, 25_000);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) format = codec.getOutputFormat();
                if (index < 0) continue;
                try {
                    if ((buffer.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                    if (buffer.size == 0 || (buffer.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) continue;
                    bytes += buffer.size;
                    if ((buffer.flags & MediaCodec.BUFFER_FLAG_PARTIAL_FRAME) != 0) continue;
                    lastMs = SystemClock.elapsedRealtime();
                    if (pts.isEmpty()) {
                        firstMs = lastMs;
                        deadline = firstMs + 3000;
                        if (format == null) format = codec.getOutputFormat();
                    }
                    if ((buffer.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) keyframes++;
                    pts.add(buffer.presentationTimeUs);
                    sorted.add(buffer.presentationTimeUs);
                } finally { codec.releaseOutputBuffer(index, false); }
            }
            if (pts.isEmpty()) throw new TimeoutException("4 秒内未收到编码帧");
        }

        long spanUs() { return sorted.isEmpty() ? 0L : sorted.last() - sorted.first(); }

        void publish(JSONObject out, JSONArray warnings, int requested) throws JSONException {
            double fps = spanUs() <= 0 ? 0 : (sorted.size() - 1) * 1e6 / spanUs();
            double delivery = lastMs <= firstMs ? 0 : (pts.size() - 1) * 1000.0 / (lastMs - firstMs);
            long maxGap = 0, previous = sorted.first();
            for (long stamp : sorted) {
                maxGap = Math.max(maxGap, stamp - previous);
                previous = stamp;
            }
            out.put("encodedFrames", pts.size()).put("encodedBytes", bytes).put("keyframes", keyframes)
                    .put("presentationTimeUs", new JSONArray(pts)).put("maxGapUs", maxGap)
                    .put("measuredFps", fps).put("deliveryFps", delivery).put("wallMs", lastMs - firstMs)
                    .put("outputFormat", format == null ? JSONObject.NULL : format.toString());
            if (Math.abs(fps - requested) > requested * .04) warnings.put("编码时间戳帧率偏离目标超过 4%");
            if (delivery < requested * .9 || lastMs - firstMs < 2500) warnings.put("编码交付速度或连续性不足");
            if (maxGap > 1.65e6 / requested) warnings.put("存在明显帧间隔跳变");
            if (sorted.size() != pts.size()) warnings.put("重复的编码时间戳");
            if (keyframes == 0) warnings.put("未观察到关键帧");
        }
    }

    private static final class Hdr {
        static boolean available(CameraCharacteristics info) {
            int[] caps = info.get(REQUEST_AVAILABLE_CAPABILITIES);
            boolean tenBit = false;
            if (caps != null) for (int cap : caps)
                tenBit |= cap == REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT;
            DynamicRangeProfiles p = info.get(REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES);
            return tenBit && p != null && p.getSupportedProfiles().contains(DynamicRangeProfiles.HLG10);
        }

        static void enable(OutputConfiguration output) { output.setDynamicRangeProfile(DynamicRangeProfiles.HLG10); }

        static void configure(MediaFormat f) {
            f.setInteger(KEY_PROFILE, CodecProfileLevel.HEVCProfileMain10);
            f.setInteger(KEY_COLOR_STANDARD, COLOR_STANDARD_BT2020);
            f.setInteger(KEY_COLOR_TRANSFER, COLOR_TRANSFER_HLG);
            f.setInteger(KEY_COLOR_RANGE, COLOR_RANGE_LIMITED);
        }

        static boolean verify(MediaFormat f, JSONObject out, JSONArray warnings) throws JSONException {
            boolean standard = f.containsKey(KEY_COLOR_STANDARD) && f.getInteger(KEY_COLOR_STANDARD) == COLOR_STANDARD_BT2020;
            boolean transfer = f.containsKey(KEY_COLOR_TRANSFER) && f.getInteger(KEY_COLOR_TRANSFER) == COLOR_TRANSFER_HLG;
            boolean profile = !f.containsKey(KEY_PROFILE) || f.getInteger(KEY_PROFILE) == CodecProfileLevel.HEVCProfileMain10;
            out.put("outputBt2020", standard).put("outputHlg", transfer);
            boolean bitDepth = false;
            try {
                Sps bits = new Sps(f.getByteBuffer("csd-0"));
                int layers = bits.read(7) & 7;
                bits.skip(1);
                int profileIdc = bits.read(8) & 31;
                bits.skip(88); // compatibility, constraints, level
                int flags = bits.read(2 * layers);
                if (layers != 0) bits.skip(16 - 2 * layers);
                for (int i = layers - 1; i >= 0; --i) {
                    if ((flags & (2 << (2 * i))) != 0) bits.skip(88);
                    if ((flags & (1 << (2 * i))) != 0) bits.skip(8);
                }
                bits.ue();
                int chroma = bits.ue();
                if (chroma == 3) bits.skip(1);
                bits.ue(); bits.ue();
                if (bits.read(1) != 0) for (int i = 0; i < 4; i++) bits.ue();
                int lumaBits = 8 + bits.ue(), chromaBits = 8 + bits.ue();
                out.put("spsProfileIdc", profileIdc).put("spsLumaBits", lumaBits)
                        .put("spsChromaBits", chromaBits);
                bitDepth = profileIdc == 2 && lumaBits == 10 && chromaBits == 10;
            } catch (RuntimeException e) { warnings.put("未能解析 HEVC SPS，无法确认码流位深"); }
            return MIMETYPE_VIDEO_HEVC.equals(f.getString(KEY_MIME)) && profile && bitDepth && standard && transfer;
        }
    }

    /** Parse only the prefix of the HEVC SPS, removing Annex B emulation-prevention bytes. */
    private static final class Sps {
        final byte[] data = new byte[512];
        int length, pos;
        Sps(ByteBuffer csd) {
            if (csd == null) throw new IllegalArgumentException();
            ByteBuffer src = csd.duplicate();
            for (int i = src.position(); i + 5 < src.limit(); ++i) {
                if (src.get(i) != 0 || src.get(i+1) != 0 || src.get(i+2) != 1
                        || ((src.get(i+3) & 126) >> 1) != 33) continue;
                int zeros = 0;
                for (int j = i+5; j < src.limit() && length < data.length; ++j) {
                    byte b = src.get(j);
                    if (zeros >= 2 && b == 1) break;
                    if (zeros >= 2 && b == 3) { zeros = 0; continue; }
                    data[length++] = b;
                    zeros = b == 0 ? zeros + 1 : 0;
                }
                return;
            }
            throw new IllegalArgumentException();
        }
        void skip(int n) {
            pos += n;
            if (pos > length * 8) throw new IllegalArgumentException();
        }
        int read(int n) {
            int start = pos, value = 0;
            skip(n);
            for (int i = start; i < pos; i++) value = (value << 1) | ((data[i / 8] >> (7 - i % 8)) & 1);
            return value;
        }
        int ue() {
            int n = 0;
            while (read(1) == 0) if (++n > 26) throw new IllegalArgumentException();
            return (1 << n) - 1 + read(n);
        }
    }
}
