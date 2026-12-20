package lab.x200s.probe;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.BlackLevelPattern;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Pair;
import android.util.Range;
import android.util.Size;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Collections;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static android.hardware.camera2.CameraCharacteristics.*;

/** Worker-thread probe. Never retains a frame after sampling or writes pixel data. */
final class RawTrial {
    private RawTrial() {}

    static JSONObject run(CameraDevice device, CameraCharacteristics info, float zoom,
                          Handler handler, AtomicBoolean cancel) throws Exception {
        return run(device, info, zoom, handler, cancel, null);
    }

    // For a forced stream, info belongs to physicalId and device is its logical parent.
    static JSONObject run(CameraDevice device, CameraCharacteristics info, float zoom,
                          Handler handler, AtomicBoolean cancel, String physicalId) throws Exception {
        JSONArray frames = new JSONArray();
        JSONObject report = new JSONObject().put("frames", frames).put("format", "RAW_SENSOR")
                .put("forcedPhysicalId", value(physicalId))
                .put("cameraId", device.getId()).put("requestedZoom", value(zoom));
        try {
            if (cancel.get()) throw new CancellationException();
            if (physicalId != null) {
                report.put("physicalVerified", false).put("rawReceived", false);
                if (Build.VERSION.SDK_INT < 28 || physicalId.isEmpty() || physicalId.equals(device.getId()))
                    return finish(report, "unsupported", "无法指定该物理镜头的 RAW 输出。");
            }
            if (Looper.myLooper() == handler.getLooper())
                throw new IllegalArgumentException("采集与回调需要不同线程");
            int[] caps = info.get(REQUEST_AVAILABLE_CAPABILITIES);
            StreamConfigurationMap map = info.get(SCALER_STREAM_CONFIGURATION_MAP);
            Size size = map == null ? null : selectSize(map);
            if (size == null)
                return finish(report, "unsupported", "此相机没有公开普通模式的 RAW_SENSOR 输出尺寸。");
            Range<Integer> isoRange = info.get(SENSOR_INFO_SENSITIVITY_RANGE);
            Range<Long> times = info.get(SENSOR_INFO_EXPOSURE_TIME_RANGE);
            boolean manual = physicalId == null && has(caps, REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
                    && isoRange != null && times != null;
            int iso = manual ? isoRange.clamp(100) : 0;
            long[] targets = manual ? new long[]{4000000L, 1000000L, 16000000L} : new long[]{0};
            report.put("size", size.toString()).put("manual", manual)
                    .put("cfa", value(info.get(SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)))
                    .put("rawAdvertised", has(caps, REQUEST_AVAILABLE_CAPABILITIES_RAW));
            // Only one request is outstanding. No burst queue of full-resolution RAW buffers.
            try (ImageReader reader = ImageReader.newInstance(size.getWidth(), size.getHeight(),
                    ImageFormat.RAW_SENSOR, 1)) {
                CompletableFuture<CameraCaptureSession> ready = new CompletableFuture<>();
                try {
                    CameraCaptureSession.StateCallback callback = new CameraCaptureSession.StateCallback() {
                                @Override public void onConfigured(CameraCaptureSession s) {
                                    if (!ready.complete(s)) s.close(); // late callback after timeout
                                }
                                @Override public void onConfigureFailed(CameraCaptureSession s) {
                                    ready.completeExceptionally(new IllegalStateException("RAW 会话配置失败"));
                                    s.close();
                                }
                            };
                    if (physicalId == null) {
                        device.createCaptureSession(Collections.singletonList(reader.getSurface()), callback, handler);
                    } else {
                        Physical.configure(device, reader, physicalId, handler, callback);
                    }
                    CameraCaptureSession session = await(ready, cancel,
                            SystemClock.elapsedRealtime() + 7000, "RAW 会话配置超时");
                    for (long target : targets) {
                        if (cancel.get()) throw new CancellationException();
                        CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
                        b.addTarget(reader.getSurface());
                        if (physicalId == null) setZoom(b, info, zoom);
                        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
                        b.set(CaptureRequest.CONTROL_AE_MODE, manual
                                ? CaptureRequest.CONTROL_AE_MODE_OFF : CaptureRequest.CONTROL_AE_MODE_ON);
                        if (Boolean.TRUE.equals(info.get(FLASH_INFO_AVAILABLE)))
                            b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF);
                        JSONObject frame = new JSONObject();
                        if (manual) {
                            long t = times.clamp(target);
                            b.set(CaptureRequest.SENSOR_SENSITIVITY, iso);
                            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, t);
                            frame.put("targetExposureNs", target).put("requestedExposureNs", t)
                                    .put("requestedIso", iso);
                        }
                        CaptureRequest request = b.build();
                        if (Build.VERSION.SDK_INT >= 30)
                            frame.put("requestedZoomRatio", value(request.get(CaptureRequest.CONTROL_ZOOM_RATIO)));
                        sample(session, request, reader, info, frame, handler, cancel, physicalId, report);
                        frames.put(frame);
                        if (physicalId != null) {
                            String problem = frame.optString("verificationError", "");
                            if (!problem.isEmpty())
                                return finish(report, "error", "收到 RAW，但镜头 " + physicalId
                                        + " 的证据不足。" + problem);
                            report.put("physicalVerified", true);
                        }
                    }
                } finally {
                    // Cancellation wins the race with onConfigured, or the published session is ours.
                    if (!ready.cancel(false) && !ready.isCompletedExceptionally()) {
                        CameraCaptureSession session = ready.getNow(null);
                        if (session != null) session.close();
                    }
                }
            }
            if (cancel.get()) throw new CancellationException();
            if (physicalId != null)
                return finish(report, "ok", "物理镜头 " + physicalId + " 已返回 1 帧 RAW " + size
                        + "，图像时间戳与该镜头的拍摄参数一致。");
            return finish(report, "ok", "RAW " + size + (manual
                    ? "，已采集 3 帧手动曝光，见各帧请求值与实测值。"
                    : "，已采集 1 帧自动曝光，缺少手动传感器控制或范围。"));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return finish(report, "cancelled", "已中断 RAW 测试。");
        } catch (Exception e) {
            if (e instanceof CancellationException || cancel.get())
                return finish(report, "cancelled", "已取消 RAW 测试。");
            Throwable cause = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
            String reason = cause.getMessage();
            report.put("error", cause.getClass().getSimpleName());
            return finish(report, "error", "RAW 测试失败，已采集 " + frames.length() + " 帧。"
                    + (reason == null ? cause.getClass().getSimpleName() : reason));
        }
    }

    private static final class Physical {
        static void configure(CameraDevice device, ImageReader reader, String id, Handler handler,
                              CameraCaptureSession.StateCallback callback) throws Exception {
            OutputConfiguration out = new OutputConfiguration(reader.getSurface());
            out.setPhysicalCameraId(id);
            device.createCaptureSession(new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                    Collections.singletonList(out), handler::post, callback));
        }

        static CaptureResult lookup(TotalCaptureResult total, String id, JSONObject frame) throws JSONException {
            java.util.Map<String, ? extends CaptureResult> results = Build.VERSION.SDK_INT >= 31
                    ? total.getPhysicalCameraTotalResults() : total.getPhysicalCameraResults();
            frame.put("physicalResultIds", new JSONArray(results.keySet()));
            CaptureResult physical = results.get(id);
            if (physical != null) frame.put("physicalResultId", id);
            return physical;
        }
    }

    private static void sample(CameraCaptureSession session, CaptureRequest request, ImageReader reader,
                               CameraCharacteristics info, JSONObject frame, Handler handler,
                               AtomicBoolean cancel, String physicalId, JSONObject report) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 6000;
        CompletableFuture<TotalCaptureResult> result = new CompletableFuture<>();
        session.capture(request, new CameraCaptureSession.CaptureCallback() {
            @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest req,
                                                     TotalCaptureResult data) {
                result.complete(data);
            }
            @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest req,
                                                  CaptureFailure failure) {
                result.completeExceptionally(new IllegalStateException("采集失败，原因码 " + failure.getReason()));
            }
            @Override public void onCaptureSequenceAborted(CameraCaptureSession s, int id) {
                result.completeExceptionally(new IllegalStateException("相机中止了采集序列"));
            }
        }, handler);
        TotalCaptureResult total = await(result, cancel, deadline, "等待 RAW 元数据超时");
        CaptureResult r = physicalId == null ? total : Physical.lookup(total, physicalId, frame);
        Long stamp = r == null ? null : r.get(CaptureResult.SENSOR_TIMESTAMP);
        // One consumer on the worker, never an Image in a delayed handler callback.
        for (;;) {
            check(cancel, deadline, "等待 RAW 图像超时");
            try (Image image = reader.acquireNextImage()) {
                if (image != null) {
                    if (physicalId != null) {
                        report.put("rawReceived", true);
                        frame.put("imageTimestampNs", image.getTimestamp()).put("timestampNs", value(stamp));
                        if (r == null || stamp == null || stamp <= 0 || image.getTimestamp() != stamp) {
                            frame.put("verificationError", r == null ? "未返回指定物理镜头的结果。"
                                    : "物理镜头时间戳缺失或与图像不匹配。");
                            return;
                        }
                        Float focal = r.get(CaptureResult.LENS_FOCAL_LENGTH);
                        Long exposure = r.get(CaptureResult.SENSOR_EXPOSURE_TIME);
                        if (focal == null || !Float.isFinite(focal) || focal <= 0 || exposure == null || exposure <= 0)
                            frame.put("verificationError", "物理镜头未返回有效焦距或曝光时间。");
                    }
                    if (stamp == null || image.getTimestamp() != stamp.longValue())
                        throw new IllegalStateException("RAW 图像和拍摄参数的时间戳无法匹配");
                    frame.put("timestampNs", stamp).put("frameNumber", r.getFrameNumber())
                            .put("exposureNs", value(r.get(CaptureResult.SENSOR_EXPOSURE_TIME)))
                            .put("iso", value(r.get(CaptureResult.SENSOR_SENSITIVITY)))
                            .put("frameDurationNs", value(r.get(CaptureResult.SENSOR_FRAME_DURATION)))
                            .put("aeMode", value(r.get(CaptureResult.CONTROL_AE_MODE)))
                            .put("aeState", value(r.get(CaptureResult.CONTROL_AE_STATE)))
                            .put("focalLengthMm", value(r.get(CaptureResult.LENS_FOCAL_LENGTH)))
                            .put("activePhysicalId", Build.VERSION.SDK_INT >= 29
                                    ? value(r.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID))
                                    : JSONObject.NULL);
                    if (Build.VERSION.SDK_INT >= 30)
                        frame.put("zoomRatio", value(r.get(CaptureResult.CONTROL_ZOOM_RATIO)));
                    Rect crop = r.get(CaptureResult.SCALER_CROP_REGION);
                    if (crop != null) frame.put("cropRegion", crop.flattenToString());
                    statistics(image, r, info, frame, cancel);
                    return;
                }
            }
            Thread.sleep(12);
        }
    }

    private static void statistics(Image image, CaptureResult r, CameraCharacteristics info,
                                   JSONObject frame, AtomicBoolean cancel) throws Exception {
        Pair<Double, Double>[] noise = r.get(CaptureResult.SENSOR_NOISE_PROFILE);
        JSONArray profile = new JSONArray();
        if (noise != null) for (Pair<Double, Double> p : noise) {
            if (p == null) profile.put(JSONObject.NULL);
            else profile.put(new JSONObject().put("S", value(p.first)).put("O", value(p.second)));
        }
        frame.put("noiseProfile", profile);
        Integer white = r.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL);
        frame.put("dynamicWhite", white != null);
        if (white == null) white = info.get(SENSOR_INFO_WHITE_LEVEL);
        float[] black = r.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL);
        frame.put("dynamicBlack", black != null && black.length >= 4);
        if (black == null || black.length < 4) {
            BlackLevelPattern pattern = info.get(SENSOR_BLACK_LEVEL_PATTERN);
            black = pattern == null ? null : new float[4];
            if (pattern != null) for (int i = 0; i < 4; i++)
                black[i] = pattern.getOffsetForIndex(i & 1, i >> 1);
        }
        JSONArray levels = new JSONArray();
        if (black != null) for (float b : black) levels.put(value(b));
        frame.put("blackLevels", levels).put("whiteLevel", value(white));
        if (black == null || white == null) {
            frame.put("statisticsUnavailable", "缺少黑白电平，无法归一化。");
            return;
        }
        for (float b : black) if (!Float.isFinite(b) || b >= white) {
            frame.put("statisticsUnavailable", "黑白电平无效。");
            return;
        }

        Image.Plane plane = image.getPlanes()[0];
        ByteBuffer buffer = plane.getBuffer().duplicate().order(ByteOrder.nativeOrder());
        int row = plane.getRowStride(), pixel = plane.getPixelStride();
        int w = image.getWidth(), h = image.getHeight(), start = buffer.position();
        if (w < 2 || h < 2 || pixel < 2 || row < (long)(w - 1) * pixel + 2
                || (long)(h - 1) * row + (long)(w - 1) * pixel + 2 > buffer.remaining())
            throw new IllegalStateException("RAW 缓冲区布局异常");
        // A bounded grid of complete 2x2 cells preserves every CFA parity and respects row padding.
        int columns = Math.min(224, w / 2), rows = Math.min(224, h / 2);
        int[][] hist = new int[5][4096]; // four spatial sites and pooled samples
        int[] clips = new int[5];
        for (int j = 0; j < rows; j++) {
            if (cancel.get()) throw new CancellationException();
            int y = 2 * (int)(((2L * j + 1) * (h / 2)) / (2 * rows));
            for (int i = 0; i < columns; i++) {
                int x = 2 * (int)(((2L * i + 1) * (w / 2)) / (2 * columns));
                int base = start + y * row + x * pixel;
                for (int site = 0; site < 4; site++) {
                    int dn = buffer.getShort(base + (site >> 1) * row + (site & 1) * pixel) & 65535;
                    float norm = (dn - black[site]) / (white - black[site]);
                    int bin = Math.max(0, Math.min(4095, Math.round(norm * 4095)));
                    hist[site][bin]++;
                    hist[4][bin]++;
                    if (dn >= white) { clips[site]++; clips[4]++; }
                }
            }
        }
        int n = columns * rows;
        JSONArray sites = new JSONArray(), buckets = new JSONArray();
        for (int i = 0; i < 4; i++) sites.put(metrics(hist[i], n, clips[i]));
        for (int k = 0; k < 16; k++) {
            int count = 0;
            for (int bin = k * 256; bin < (k + 1) * 256; bin++) count += hist[4][bin];
            buckets.put(count);
        }
        frame.put("sample", metrics(hist[4], 4 * n, clips[4]).put("histogram16", buckets)
                .put("sites2x2RowMajor", sites).put("rowStrideBytes", row).put("pixelStrideBytes", pixel));
    }

    private static JSONObject metrics(int[] hist, int count, int clips) throws JSONException {
        int rank = (int)Math.ceil(0.998 * count), total = 0, bin = 0;
        while (bin < hist.length - 1 && (total += hist[bin]) < rank) bin++;
        return new JSONObject().put("samples", count).put("p99_8", bin / 4095.0)
                .put("clippedCount", clips).put("clippedFraction", (double) clips / count);
    }

    private static void setZoom(CaptureRequest.Builder b, CameraCharacteristics info, float zoom) {
        if (!Float.isFinite(zoom) || zoom <= 0) return;
        if (Build.VERSION.SDK_INT >= 30) {
            Range<Float> range = info.get(CONTROL_ZOOM_RATIO_RANGE);
            if (range != null && info.getAvailableCaptureRequestKeys().contains(CaptureRequest.CONTROL_ZOOM_RATIO)) {
                b.set(CaptureRequest.CONTROL_ZOOM_RATIO, range.clamp(zoom));
                return;
            }
        }
        Rect active = info.get(SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        Float max = info.get(SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
        if (zoom > 1 && active != null && max != null && max > 1) {
            float z = Math.min(zoom, max);
            int dx = (int)((active.width() - active.width() / z) / 2);
            int dy = (int)((active.height() - active.height() / z) / 2);
            b.set(CaptureRequest.SCALER_CROP_REGION, new Rect(active.left + dx, active.top + dy,
                    active.right - dx, active.bottom - dy));
        }
    }

    private static Size selectSize(StreamConfigurationMap map) {
        Size best = null;
        long area = 0;
        for (int pass = 0; pass < 2; pass++) {
            Size[] sizes;
            try {
                sizes = pass == 0 ? map.getOutputSizes(ImageFormat.RAW_SENSOR)
                        : map.getHighResolutionOutputSizes(ImageFormat.RAW_SENSOR);
            } catch (IllegalArgumentException e) { continue; }
            if (sizes == null) continue;
            for (Size s : sizes) {
                if (s == null || s.getWidth() < 2 || s.getHeight() < 2) continue;
                long a = (long)s.getWidth() * s.getHeight();
                if (best == null || (area > 13000000L ? a < area : a <= 13000000L && a > area)) {
                    area = a;
                    best = s;
                }
            }
        }
        return best;
    }

    private static <T> T await(CompletableFuture<T> future, AtomicBoolean cancel, long deadline,
                               String message) throws Exception {
        for (;;) {
            check(cancel, deadline, message);
            try { return future.get(75, TimeUnit.MILLISECONDS); }
            catch (TimeoutException ignored) { /* poll cancellation and the absolute deadline */ }
        }
    }

    private static void check(AtomicBoolean cancel, long deadline, String message) throws TimeoutException {
        if (cancel.get()) throw new CancellationException();
        if (SystemClock.elapsedRealtime() >= deadline) throw new TimeoutException(message);
    }

    private static boolean has(int[] list, int target) {
        if (list != null) for (int n : list) if (n == target) return true;
        return false;
    }

    private static Object value(Object v) {
        if (v == null || (v instanceof Number && !Double.isFinite(((Number)v).doubleValue())))
            return JSONObject.NULL;
        return v;
    }

    private static JSONObject finish(JSONObject report, String status, String summary) throws JSONException {
        return report.put("status", status).put("summary", summary);
    }
}
