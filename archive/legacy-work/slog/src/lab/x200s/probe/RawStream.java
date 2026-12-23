package lab.x200s.probe;

import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Range;
import android.util.Size;
import android.view.Surface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static android.hardware.camera2.CameraCharacteristics.*;

/** Continuous RAW benchmark. The worker exclusively acquires and closes all Images. */
final class RawStream {
    private RawStream() {}

    interface Sink {
        /** Borrowed until return. Finish reading/uploading the plane before returning. */
        void frame(Image raw, TotalCaptureResult result) throws Exception;
    }

    private static final Size SIZE = new Size(4096, 3072);
    private static final long RUN_NS = 2800000000L;
    private static final int WARMUP = 6;

    static JSONObject run(CameraDevice device, CameraCharacteristics info, Handler events,
                          AtomicBoolean cancel, Sink sink) throws Exception {
        return run(device, info, events, cancel, sink, 30);
    }

    static JSONObject run(CameraDevice device, CameraCharacteristics info, Handler events,
                          AtomicBoolean cancel, Sink sink, int fps) throws Exception {
        return run(device,info,events,cancel,sink,fps,0);
    }
    static JSONObject run(CameraDevice device, CameraCharacteristics info, Handler events,
                          AtomicBoolean cancel, Sink sink, int fps,int variant) throws Exception {
        return run(device,info,events,cancel,sink,fps,variant,RUN_NS);
    }
    static JSONObject run(CameraDevice device,CameraCharacteristics info,Handler events,
                          AtomicBoolean cancel,Sink sink,int fps,int variant,long durationNs)throws Exception{
        boolean record=variant==1||variant==4||variant==6;
        boolean yuv=variant==3||variant==4||variant==6;
        boolean burst=variant==2||variant==4||variant==5;
        int sourceFps=variant==6?30:fps;
        if (fps <= 0 || fps > 1000000000) throw new IllegalArgumentException("目标帧率无效");
        JSONObject out = new JSONObject().put("cameraId", device.getId())
                .put("width", SIZE.getWidth()).put("height", SIZE.getHeight())
                .put("format", "RAW_SENSOR").put("sinkEnabled", sink != null)
                .put("requestedFps", fps).put("targetWallMs", durationNs / 1000000);
        out.put("variant",variant).put("template",record?"RECORD":"PREVIEW").put("additionalYuv",yuv)
            .put("repeatLength",burst?6:variant==6?2:1).put("physicalIdRequested",variant==7?"2":"none");
        Measure m = new Measure();
        m.period = Math.round(1e9 / fps);
        out.put("targetPeriodNs", m.period);
        Feed feed = new Feed();
        String status = "ok";
        try {
            check(cancel);
            if (Looper.myLooper() == events.getLooper())
                throw new IllegalArgumentException("相机回调线程须与测试线程分开");
            StreamConfigurationMap map = info.get(SCALER_STREAM_CONFIGURATION_MAP);
            Size[] sizes = map == null ? null : map.getOutputSizes(ImageFormat.RAW_SENSOR);
            boolean supported = false;
            if (sizes != null) for (Size size : sizes) if (SIZE.equals(size)) supported = true;
            if (!supported) throw new UnsupportedOperationException("未列出 4096×3072 RAW_SENSOR");
            long minNs = map.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, SIZE);
            long stall = map.getOutputStallDuration(ImageFormat.RAW_SENSOR, SIZE);
            out.put("minFrameDurationNs", minNs).put("stallDurationNs", stall)
                    .put("theoreticalFps", minNs > 0 ? (Object) (1e9 / minNs) : JSONObject.NULL)
                    .put("cfa", info.get(SENSOR_INFO_COLOR_FILTER_ARRANGEMENT));
            try (ImageReader reader = ImageReader.newInstance(SIZE.getWidth(), SIZE.getHeight(),
                    ImageFormat.RAW_SENSOR, variant==5?7:3);
                 ImageReader extra=yuv?ImageReader.newInstance(640,480,ImageFormat.YUV_420_888,3):null) {
                if(extra!=null)extra.setOnImageAvailableListener(q->{
                    try(Image ignored=q.acquireLatestImage()){}catch(IllegalStateException ignored){}
                },events);
                feed.alternate=variant==6;
                reader.setOnImageAvailableListener(source -> feed.wake(), events);
                CameraCaptureSession session = null;
                try {
                    CaptureRequest request = request(device, info, reader.getSurface(),
                            Math.max(Math.round(1e9/sourceFps), minNs), sourceFps, out,record,extra);
                    if(variant==7){
                        OutputConfiguration output=new OutputConfiguration(reader.getSurface());
                        output.setPhysicalCameraId("2");
                        output.setTimestampBase(OutputConfiguration.TIMESTAMP_BASE_SENSOR);
                        device.createCaptureSession(new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                            Collections.singletonList(output),events::post,feed.state));
                    }else if(yuv)device.createCaptureSession(java.util.Arrays.asList(reader.getSurface(),extra.getSurface()),feed.state,events);
                    else device.createCaptureSession(Collections.singletonList(reader.getSurface()), feed.state, events);
                    session = feed.awaitSession(cancel);
                    if(burst)session.setRepeatingBurst(Collections.nCopies(6,request),feed,events);
                    else if(variant==6){
                        CaptureRequest other=request(device,info,null,33333333L,sourceFps,new JSONObject(),true,extra);
                        session.setRepeatingBurst(java.util.Arrays.asList(request,other),feed,events);
                    }else session.setRepeatingRequest(request, feed, events);
                    collect(reader, feed, m, cancel, sink,durationNs);
                } finally {
                    m.stop();
                    feed.close(session, reader, cancel);
                }
            }
            check(cancel);
            if (m.frames < 2) throw new IllegalStateException("匹配并处理的 RAW 帧不足");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            status = "cancelled";
        } catch (Exception e) {
            status = e instanceof CancellationException || cancel.get() ? "cancelled"
                    : e instanceof UnsupportedOperationException ? "unsupported" : "error";
            out.put("error", e.getClass().getSimpleName());
            m.errors.put(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
        feed.describe(out, m.errors);
        m.describe(out);
        String summary = "ok".equals(status)
                ? String.format(Locale.US, "RAW 4096×3072，%d 帧，图像时间 %.2f fps，实际处理 %.2f fps",
                        m.frames, out.optDouble("fps"), out.optDouble("wallFps"))
                : "cancelled".equals(status) ? "RAW 连续采集已取消"
                : "RAW 连续采集未完成，" + m.errors.optString(0, "缺少有效帧");
        return out.put("status", status).put("summary", summary);
    }

    private static CaptureRequest request(CameraDevice device, CameraCharacteristics info,
            Surface surface, long period, int fps, JSONObject out,boolean record,ImageReader extra) throws Exception {
        CaptureRequest.Builder b = device.createCaptureRequest(record?CameraDevice.TEMPLATE_RECORD:CameraDevice.TEMPLATE_PREVIEW);
        if(surface!=null)b.addTarget(surface);
        if(extra!=null)b.addTarget(extra.getSurface());
        b.setTag(surface==null?"Y":"R");
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
        Range<Float> zoom = info.get(CONTROL_ZOOM_RATIO_RANGE);
        if (zoom != null && zoom.contains(1f)) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, 1f);
        if (Boolean.TRUE.equals(info.get(FLASH_INFO_AVAILABLE)))
            b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF);
        Range<Integer>[] rates = info.get(CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        Range<Integer> best = null;
        if (rates != null) for (Range<Integer> r : rates) {
            if (r == null || !r.contains(fps)) continue;
            if (best == null || r.getUpper() < best.getUpper()
                    || (r.getUpper().equals(best.getUpper()) && r.getLower() > best.getLower())) best = r;
        }
        if (best != null) {
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, best);
            out.put("aeRange", new JSONArray().put(best.getLower()).put(best.getUpper()));
        }
        int[] caps = info.get(REQUEST_AVAILABLE_CAPABILITIES);
        boolean manual = false;
        if (caps != null) for (int c : caps)
            if (c == REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) manual = true;
        Range<Long> times = info.get(SENSOR_INFO_EXPOSURE_TIME_RANGE);
        Range<Integer> isos = info.get(SENSOR_INFO_SENSITIVITY_RANGE);
        manual &= times != null && isos != null;
        out.put("manual", manual);
        b.set(CaptureRequest.CONTROL_AE_MODE, manual
                ? CaptureRequest.CONTROL_AE_MODE_OFF : CaptureRequest.CONTROL_AE_MODE_ON);
        if (manual) {
            long ns = times.clamp(10000000L);
            int iso = isos.clamp(200);
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, ns);
            b.set(CaptureRequest.SENSOR_SENSITIVITY, iso);
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, Math.max(period, ns));
            out.put("requestedExposureNs", ns).put("requestedIso", iso)
                    .put("requestedFrameDurationNs", Math.max(period, ns));
        }
        return b.build();
    }

    private static void collect(ImageReader reader, Feed feed, Measure m,
                                AtomicBoolean cancel, Sink sink,long durationNs) throws Exception {
        long startupDeadline = now() + 6000000000L;
        long previous = 0;
        while (m.start == 0 || now() - m.start < durationNs) {
            check(cancel);
            if (m.start == 0 && now() > startupDeadline) throw new TimeoutException("RAW 预热超时");
            if (feed.done) throw new IllegalStateException("相机提前结束 RAW 序列");
            try (Image raw = reader.acquireNextImage()) {
                if (raw == null) {
                    feed.pause(12);
                    continue;
                }
                m.images++;
                long ts = raw.getTimestamp();
                if (ts <= previous) { m.nonIncreasing++; continue; }
                previous = ts;
                long deadline = Math.min(now() + 450000000L,
                        m.start == 0 ? startupDeadline : m.start + durationNs + 50000000L);
                TotalCaptureResult result = feed.match(ts, deadline, cancel);
                if (result == null) { m.unmatched++; continue; }
                m.matched++;
                String id = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID);
                if (id != null && !"2".equals(id)) {
                    m.active = id;
                    throw new IllegalStateException("当前物理镜头为 " + id + "，未使用预期主摄 2");
                }
                if (m.warmup < WARMUP) {
                    if (++m.warmup == WARMUP) m.start = now();
                    continue;
                }
                check(cancel);
                long before = now();
                if (sink != null) {
                    try { sink.frame(raw, result); }
                    catch (Exception e) { m.sinkFailures++; throw e; }
                }
                m.add(ts, result, id, now() - before);
            }
        }
    }

    /** Callbacks never wait for the worker, and never acquire an image. */
    private static final class Feed extends CameraCaptureSession.CaptureCallback {
        final LinkedHashMap<Long, TotalCaptureResult> pending = new LinkedHashMap<>();
        CameraCaptureSession configured;
        boolean failed, closing;
        volatile boolean done;
        boolean alternate;
        int results, noTimestamp, failures, lost, evicted, duplicates;
        long newest;
        final CameraCaptureSession.StateCallback state = new CameraCaptureSession.StateCallback() {
            @Override public void onConfigured(CameraCaptureSession s) {
                synchronized (Feed.this) {
                    if (!closing) {
                        configured = s;
                        Feed.this.notifyAll();
                        return;
                    }
                }
                release(s);
            }
            @Override public void onConfigureFailed(CameraCaptureSession s) {
                synchronized (Feed.this) {
                    failed = true;
                    Feed.this.notifyAll();
                }
                release(s);
            }
        };
        synchronized CameraCaptureSession awaitSession(AtomicBoolean cancel) throws Exception {
            long limit = now() + 6500000000L;
            while (configured == null && !failed) {
                check(cancel);
                if (now() >= limit) throw new TimeoutException("RAW 会话配置超时");
                wait(40);
            }
            check(cancel);
            if (failed) throw new IllegalStateException("RAW 会话配置失败");
            return configured;
        }
        synchronized void wake() { notifyAll(); }
        synchronized void pause(long millis) throws InterruptedException { wait(millis); }

        @Override public synchronized void onCaptureCompleted(CameraCaptureSession session,
                CaptureRequest request, TotalCaptureResult result) {
            if (closing) return;
            if(alternate&&"Y".equals(request.getTag()))return;
            TotalCaptureResult physical=result.getPhysicalCameraTotalResults().get("2");
            if(physical!=null&&result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)==null)result=physical;
            results++;
            Long stamp = result.get(CaptureResult.SENSOR_TIMESTAMP);
            if (stamp == null || stamp <= 0) noTimestamp++;
            else {
                newest = Math.max(newest, stamp);
                if (pending.put(stamp, result) != null) duplicates++;
                if (pending.size() > 24) {
                    pending.remove(pending.keySet().iterator().next());
                    evicted++;
                }
            }
            notifyAll();
        }
        @Override public synchronized void onCaptureFailed(CameraCaptureSession session,
                CaptureRequest request, CaptureFailure failure) {
            if (!closing) failures++;
            notifyAll();
        }
        @Override public synchronized void onCaptureBufferLost(CameraCaptureSession s,
                CaptureRequest request, Surface surface, long frameNumber) {
            if (!closing) lost++;
            notifyAll();
        }
        @Override public void onCaptureSequenceAborted(CameraCaptureSession s, int seq) { done = true; wake(); }
        @Override public void onCaptureSequenceCompleted(CameraCaptureSession s, int seq, long last) {
            done = true;
            wake();
        }
        synchronized TotalCaptureResult match(long ts, long limit, AtomicBoolean cancel)
                throws InterruptedException {
            for (;;) {
                check(cancel);
                TotalCaptureResult exact = pending.remove(ts);
                if (exact != null || newest > ts || now() >= limit || done) return exact;
                wait(15);
            }
        }
        private static void release(CameraCaptureSession s) {
            try { s.close(); } catch (RuntimeException ignored) {}
        }
        void close(CameraCaptureSession session, ImageReader reader, AtomicBoolean cancel) {
            synchronized (this) {
                closing = true;
                if (session == null) session = configured;
                pending.clear();
            }
            if (session == null) return;
            try {
                session.stopRepeating();
                long limit = now() + 450000000L;
                while (!done && !cancel.get() && now() < limit) {
                    try (Image tail = reader.acquireNextImage()) {
                        if (tail == null) pause(8);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception ignored) {
                // A disconnected device may reject stopRepeating. Still close the session.
            } finally {
                release(session);
            }
        }
        synchronized void describe(JSONObject out, JSONArray errors) throws Exception {
            out.put("results", results).put("captureFailures", failures).put("buffersLost", lost)
                    .put("missingTimestamps", noTimestamp).put("duplicateResults", duplicates)
                    .put("evictedResults", evicted);
            if (failures + lost > 0) errors.put("采集失败或缓冲区丢失");
            if (noTimestamp + duplicates + evicted > 0) errors.put("相机回读时间戳缺失、重复或积压");
        }
    }

    private static final class Measure {
        long start, end, first, last, maxGap, period, work, longest, dropped, previousFrame, skippedNumbers;
        int frames, warmup, images, matched, unmatched, nonIncreasing, sinkFailures, mainFrames;
        Long exposure, duration;
        Integer iso;
        Float focal;
        String active;
        final ArrayList<Long> intervals = new ArrayList<>();
        final JSONArray timestamps = new JSONArray();
        final JSONArray errors = new JSONArray();
        void stop() { if (start != 0) end = now(); }
        void add(long ts, TotalCaptureResult r, String id, long cost) {
            if (frames == 0) first = ts;
            else {
                long gap = ts - last;
                intervals.add(gap);
                maxGap = Math.max(maxGap, gap);
                if (gap > period * 1.5) dropped += Math.max(0L, Math.round((double) gap / period) - 1);
                skippedNumbers += Math.max(0L, r.getFrameNumber() - previousFrame - 1);
            }
            previousFrame = r.getFrameNumber();
            timestamps.put(ts);
            last = ts;
            frames++;
            work += cost;
            longest = Math.max(longest, cost);
            if ("2".equals(id)) mainFrames++;
            active = id;
            exposure = r.get(CaptureResult.SENSOR_EXPOSURE_TIME);
            iso = r.get(CaptureResult.SENSOR_SENSITIVITY);
            duration = r.get(CaptureResult.SENSOR_FRAME_DURATION);
            focal = r.get(CaptureResult.LENS_FOCAL_LENGTH);
        }
        void describe(JSONObject out) throws Exception {
            if (unmatched + nonIncreasing > 0) errors.put("有 RAW 未匹配或时间戳未递增");
            Collections.sort(intervals);
            int p95 = (int) Math.ceil(intervals.size() * .95) - 1;
            out.put("frames", frames).put("warmup", warmup).put("images", images)
                    .put("matched", matched).put("unmatched", unmatched).put("nonIncreasing", nonIncreasing)
                    .put("fps", last > first ? (frames - 1) * 1e9 / (last - first) : 0)
                    .put("wallFps", end > start ? frames * 1e9 / (end - start) : 0)
                    .put("wallMs", (end - start) / 1e6).put("firstTimestampNs", first)
                    .put("lastTimestampNs", last).put("maxGapMs", maxGap / 1e6)
                    .put("p95GapMs", p95 >= 0 ? intervals.get(p95) / 1e6 : 0)
                    .put("estimatedDropped", dropped).put("skippedFrameNumbers", skippedNumbers)
                    .put("timestampsNs", timestamps).put("avgProcessMs", frames > 0 ? work / 1e6 / frames : 0)
                    .put("maxProcessMs", longest / 1e6).put("activePhysicalId", value(active))
                    .put("verifiedMainFrames", mainFrames).put("focalLengthMm", value(focal))
                    .put("exposureNs", value(exposure)).put("iso", value(iso))
                    .put("frameDurationNs", value(duration)).put("sinkFailures", sinkFailures)
                    .put("errors", errors).put("scope", "图像数及匹配数含预热，不含停止后的排空。帧率与处理耗时排除预热。曝光为末帧回读，缺帧数按目标周期估算。");
        }
    }

    private static Object value(Object x) { return x == null ? JSONObject.NULL : x; }
    private static long now() { return SystemClock.elapsedRealtimeNanos(); }
    private static void check(AtomicBoolean cancel) {
        if (cancel.get()) throw new CancellationException();
    }
}
