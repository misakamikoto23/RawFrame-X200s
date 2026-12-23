package lab.x200s.probe;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.hardware.camera2.*;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Range;
import android.util.Size;
import android.view.Surface;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Collections;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Run on the probe worker. The supplied handler must run on a separate looper. */
final class LensTrial {
    private LensTrial() {}

    static JSONObject run(CameraDevice device, CameraCharacteristics info, Handler handler,
                          AtomicBoolean cancel) throws Exception {
        long end = now() + 4750;
        JSONArray samples = new JSONArray();
        JSONObject out = new JSONObject().put("cameraId", device.getId()).put("samples", samples)
                .put("note", "仅采集 YUV 预览的逐帧元数据。焦距为实际毫米数；焦点为镜头报告值。未提供的字段为 null。");
        ImageReader reader = null;
        SessionOpen opening = new SessionOpen();
        try {
            check(cancel);
            Size size = previewSize(info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP));
            if (size == null) return finish(out, "unsupported", "未列出 YUV 预览尺寸");
            Range<Float> zoom = Build.VERSION.SDK_INT >= 30
                    ? info.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) : null;
            boolean one = zoom != null && zoom.contains(1f);
            boolean three = one && zoom.contains(3f);
            Float nearest = info.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
            boolean focus = nearest != null && Float.isFinite(nearest) && nearest > 0
                    && supportsOff(info.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES))
                    && info.getAvailableCaptureRequestKeys().contains(CaptureRequest.LENS_FOCUS_DISTANCE);
            out.put("size", size.toString()).put("zoom3xAvailable", three)
                    .put("manualFocusAvailable", focus)
                    .put("focusCalibration", info.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION));
            if (!three && !focus) return finish(out, "unsupported", "3× 比率及手动调焦均不可测");

            reader = ImageReader.newInstance(size.getWidth(), size.getHeight(), ImageFormat.YUV_420_888, 3);
            reader.setOnImageAvailableListener(source -> {
                // Never access planes. Release all buffers including those arriving during shutdown.
                try (Image ignored = source.acquireLatestImage()) {
                    // Nothing to persist.
                } catch (IllegalStateException ignored) { /* reader closed */ }
            }, handler);
            Surface surface = reader.getSurface();
            device.createCaptureSession(Collections.singletonList(surface), opening, handler);
            await(opening.ready, Math.min(end, now() + 1500), cancel);
            CameraCaptureSession session = opening.session;
            if (session == null) return finish(out, "error", "镜头测试会话配置失败或超时");

            Trial trial = new Trial(device, session, surface, handler, cancel, end, samples);
            Float baseZoom = one ? Float.valueOf(1f) : null;
            TotalCaptureResult base = trial.read("baseline", baseZoom, null, 600);
            String z = "未开放 3× 比率";
            if (three) {
                TotalCaptureResult tele = trial.read("zoom3x", 3f, null, 850);
                String before = activeId(base), after = activeId(tele);
                boolean known = before != null && after != null;
                boolean changed = known && !before.equals(after);
                out.put("physicalIdChanged", known ? (Object) changed : JSONObject.NULL);
                Float actual = tele.get(CaptureResult.CONTROL_ZOOM_RATIO);
                if (changed) z = "物理镜头 ID " + before + " → " + after;
                else if (known) z = "物理 ID 未变，未证实切镜";
                else z = "物理 ID 缺失，无法确认切镜";
                if (actual == null || Math.abs(actual - 3f) > 0.05f) z += "（3× 未确认）";
                trial.read("return1x", 1f, null, 350);
            }
            String f = "未开放手动调焦";
            if (focus) {
                TotalCaptureResult a = trial.read("focusA", baseZoom, 0f, 650);
                TotalCaptureResult b = trial.read("focusB", baseZoom, nearest * 0.75f, 700);
                Float av = a.get(CaptureResult.LENS_FOCUS_DISTANCE);
                Float bv = b.get(CaptureResult.LENS_FOCUS_DISTANCE);
                boolean known = av != null && bv != null && Float.isFinite(av) && Float.isFinite(bv);
                boolean changed = known && Math.abs(av - bv) > 0.001f * nearest;
                out.put("focusReadbackChanged", known ? (Object) changed : JSONObject.NULL);
                f = changed ? "焦点回读有变化" : known ? "焦点回读未变化" : "缺少焦点回读";
                if (moving(a) || moving(b)) f += "（镜头尚在移动）";
            }
            check(cancel);
            return finish(out, "ok", z + "，" + f);
        } catch (CancellationException e) {
            return finish(out, "cancelled", "镜头测试已取消");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return finish(out, "cancelled", "镜头测试已中断");
        } catch (Exception e) {
            if (cancel.get()) return finish(out, "cancelled", "镜头测试已取消");
            out.put("error", e.getClass().getSimpleName());
            return finish(out, "error", e instanceof TimeoutException
                    ? "镜头测试等待回读超时" : "镜头测试未完成（" + e.getClass().getSimpleName() + "）");
        } finally {
            opening.close();
            if (reader != null) {
                try { reader.close(); } catch (RuntimeException ignored) {}
            }
        }
    }

    /** A configuration callback can run after a timeout. Close late sessions as well. */
    private static final class SessionOpen extends CameraCaptureSession.StateCallback {
        final CountDownLatch ready = new CountDownLatch(1);
        volatile CameraCaptureSession session;
        private boolean closed;
        @Override public synchronized void onConfigured(CameraCaptureSession s) {
            if (closed) release(s);
            else session = s;
            ready.countDown();
        }
        @Override public void onConfigureFailed(CameraCaptureSession s) {
            ready.countDown();
            release(s);
        }
        synchronized void close() {
            closed = true;
            if (session != null) release(session);
        }
        private static void release(CameraCaptureSession s) {
            try { s.close(); } catch (RuntimeException ignored) {}
        }
    }

    private static final class Trial {
        final CameraDevice device;
        final CameraCaptureSession session;
        final Surface surface;
        final Handler handler;
        final AtomicBoolean cancel;
        final long end;
        final JSONArray samples;

        Trial(CameraDevice device, CameraCaptureSession session, Surface surface,
              Handler handler, AtomicBoolean cancel, long end, JSONArray samples) {
            this.device = device;
            this.session = session;
            this.surface = surface;
            this.handler = handler;
            this.cancel = cancel;
            this.end = end;
            this.samples = samples;
        }

        TotalCaptureResult read(String name, Float zoom, Float focus, int budgetMs) throws Exception {
            check(cancel);
            if (now() >= end) throw new TimeoutException();
            CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            b.addTarget(surface);
            if (Build.VERSION.SDK_INT >= 30 && zoom != null) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom);
            if (focus != null) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focus);
            }
            JSONObject sample = new JSONObject().put("stage", name).put("requestedZoom", zoom)
                    .put("requestedFocus", focus);
            samples.put(sample);
            long start = now();
            CountDownLatch settled = new CountDownLatch(1);
            AtomicReference<TotalCaptureResult> latest = new AtomicReference<>();
            // A separate callback per request prevents stale frames from a previous stage.
            session.setRepeatingRequest(b.build(), new CameraCaptureSession.CaptureCallback() {
                int frames;
                @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r,
                                                         TotalCaptureResult result) {
                    latest.set(result);
                    if (++frames >= 4 && now() - start >= budgetMs * 2L / 3
                            && (focus == null || !moving(result))) settled.countDown();
                }
            }, handler);
            await(settled, Math.min(end, start + budgetMs), cancel);
            TotalCaptureResult r = latest.get();
            if (r == null) throw new TimeoutException();
            Rect crop = r.get(CaptureResult.SCALER_CROP_REGION);
            sample.put("frame", r.getFrameNumber()).put("elapsedMs", now() - start)
                    .put("activePhysicalId", nullable(activeId(r)))
                    .put("focalLengthMm", nullable(r.get(CaptureResult.LENS_FOCAL_LENGTH)))
                    .put("aperture", nullable(r.get(CaptureResult.LENS_APERTURE)))
                    .put("focusDistance", nullable(r.get(CaptureResult.LENS_FOCUS_DISTANCE)))
                    .put("lensState", nullable(r.get(CaptureResult.LENS_STATE)))
                    .put("afMode", nullable(r.get(CaptureResult.CONTROL_AF_MODE)))
                    .put("exposureNs", nullable(r.get(CaptureResult.SENSOR_EXPOSURE_TIME)))
                    .put("iso", nullable(r.get(CaptureResult.SENSOR_SENSITIVITY)))
                    .put("frameDurationNs", nullable(r.get(CaptureResult.SENSOR_FRAME_DURATION)))
                    .put("cropLTRB", crop == null ? JSONObject.NULL :
                            new JSONArray().put(crop.left).put(crop.top).put(crop.right).put(crop.bottom));
            if (Build.VERSION.SDK_INT >= 30)
                sample.put("zoom", nullable(r.get(CaptureResult.CONTROL_ZOOM_RATIO)));
            return r;
        }
    }

    private static void await(CountDownLatch latch, long until, AtomicBoolean cancel)
            throws InterruptedException {
        for (;;) {
            check(cancel);
            long left = until - now();
            if (left <= 0 || latch.await(Math.min(left, 40), TimeUnit.MILLISECONDS)) break;
        }
        check(cancel);
    }

    private static void check(AtomicBoolean cancel) {
        if (cancel.get()) throw new CancellationException();
    }

    private static long now() { return SystemClock.elapsedRealtime(); }

    private static boolean moving(TotalCaptureResult r) {
        Integer state = r.get(CaptureResult.LENS_STATE);
        return state != null && state == CaptureResult.LENS_STATE_MOVING;
    }

    private static String activeId(TotalCaptureResult r) {
        return Build.VERSION.SDK_INT >= 29 ? r.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) : null;
    }

    private static Object nullable(Object x) {
        if (x instanceof Float && !Float.isFinite((Float) x)) return JSONObject.NULL;
        return x == null ? JSONObject.NULL : x;
    }

    private static boolean supportsOff(int[] modes) {
        if (modes != null) for (int mode : modes) if (mode == CaptureRequest.CONTROL_AF_MODE_OFF) return true;
        return false;
    }

    private static Size previewSize(StreamConfigurationMap map) {
        Size[] sizes = map == null ? null : map.getOutputSizes(ImageFormat.YUV_420_888);
        Size best = null;
        long score = Long.MAX_VALUE;
        if (sizes != null) for (Size s : sizes) {
            long delta = Math.abs((long) s.getWidth() * s.getHeight() - 640L * 480);
            if (delta < score) { best = s; score = delta; }
        }
        return best;
    }

    private static JSONObject finish(JSONObject result, String status, String summary) throws JSONException {
        return result.put("status", status).put("summary", summary);
    }
}
