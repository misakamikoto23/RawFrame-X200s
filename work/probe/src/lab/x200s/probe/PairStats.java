package lab.x200s.probe;

import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** Only scalar metadata from the same completed request is paired. No buffers or images. */
final class PairStats extends CameraCaptureSession.CaptureCallback {
    private final String mainId, wideId, logicalFor;
    private final List<Frame> frames = new ArrayList<>();
    private final List<Long> failedFrames = new ArrayList<>();
    private int failures;

    PairStats(String mainId, String wideId, String logicalFor) {
        this.mainId = mainId;
        this.wideId = wideId;
        this.logicalFor=logicalFor;
    }

    synchronized int count() { return frames.size(); }

    @SuppressWarnings("deprecation")
    @Override public synchronized void onCaptureCompleted(CameraCaptureSession session,
            CaptureRequest request, TotalCaptureResult result) {
        Frame f = new Frame();
        try {
            f.number = result.getFrameNumber();
            f.logical = new Values(result);
            f.active=get(result,CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID);
            Map<String, ? extends CaptureResult> physical = null;
            if (Build.VERSION.SDK_INT >= 31) {
                physical = result.getPhysicalCameraTotalResults();
            } else if (Build.VERSION.SDK_INT >= 28) {
                physical = result.getPhysicalCameraResults();
            }
            if (physical != null) {
                f.main = new Values(physical.get(mainId));
                f.wide = new Values(physical.get(wideId));
            }
            if(logicalFor!=null && logicalFor.equals(f.active)){
                if(mainId.equals(logicalFor)&&!f.main.present){f.main=f.logical;f.fromLogical=mainId;}
                if(wideId.equals(logicalFor)&&!f.wide.present){f.wide=f.logical;f.fromLogical=wideId;}
            }
        } catch (RuntimeException e) {
            f.error = e.getClass().getSimpleName();
        }
        frames.add(f);
    }

    @Override public synchronized void onCaptureFailed(CameraCaptureSession session,
            CaptureRequest request, CaptureFailure failure) {
        failures++;
        try {
            if (failure != null) failedFrames.add(failure.getFrameNumber());
        } catch (RuntimeException ignored) { /* The failure count is still available. */ }
    }

    private static <T> T get(CaptureResult result, CaptureResult.Key<T> key) {
        try { return result == null ? null : result.get(key); }
        catch (RuntimeException e) { return null; }
    }

    private static final class Values {
        final boolean present;
        final Long timestamp, exposure, duration, skew;
        final Integer iso;
        final Float focal;

        Values(CaptureResult r) {
            present = r != null;
            timestamp = get(r, CaptureResult.SENSOR_TIMESTAMP);
            exposure = get(r, CaptureResult.SENSOR_EXPOSURE_TIME);
            duration = get(r, CaptureResult.SENSOR_FRAME_DURATION);
            skew = get(r, CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW);
            iso = get(r, CaptureResult.SENSOR_SENSITIVITY);
            focal = get(r, CaptureResult.LENS_FOCAL_LENGTH);
        }

        boolean timed() { return timestamp != null && timestamp > 0; }
        boolean midKnown() { return timed() && exposure != null && exposure > 0 && skew != null && skew >= 0; }

        void write(JSONObject row, String prefix) throws JSONException {
            row.put(prefix + "Present", present)
                    .put(prefix + "TimestampNs", value(timestamp))
                    .put(prefix + "ExposureNs", value(exposure))
                    .put(prefix + "Iso", value(iso))
                    .put(prefix + "FrameDurationNs", value(duration))
                    .put(prefix + "RollingSkewNs", value(skew))
                    .put(prefix + "FocalLengthMm", focal != null && Float.isFinite(focal)
                            ? (Object) focal : JSONObject.NULL);
        }
    }

    private static final Values EMPTY = new Values(null);
    private static final class Frame {
        long number = -1;
        Values logical = EMPTY, main = EMPTY, wide = EMPTY;
        String error,active,fromLogical;
        boolean paired() { return main.timed() && wide.timed(); }

        Double start() {
            if (!paired()) return null;
            // Subtract nanoseconds before conversion to avoid losing precision at long uptimes.
            return (wide.timestamp - main.timestamp) / 1000.0;
        }

        Double mid() {
            if (!main.midKnown() || !wide.midKnown()) return null;
            return start() + (wide.exposure - main.exposure) / 2000.0
                    + (wide.skew - main.skew) / 2000.0;
        }
    }

    private static final class Fps {
        long first, last;
        int samples, nonIncreasing;
        void accept(Values v) {
            if (!v.timed()) return;
            if (samples == 0) first = v.timestamp;
            else if (v.timestamp <= last) { nonIncreasing++; return; }
            last = v.timestamp;
            samples++;
        }
        void write(JSONObject out, String prefix) throws JSONException {
            out.put(prefix + "Fps", samples >= 2
                    ? (Object) ((samples - 1) * 1e9 / (last - first)) : JSONObject.NULL);
            out.put(prefix + "TimedFrames", samples);
            out.put(prefix + "NonIncreasing", nonIncreasing);
        }
    }

    private static Object value(Object x) { return x == null ? JSONObject.NULL : x; }

    // Linear interpolation between adjacent ordered samples (inclusive quantile).
    private static Double percentile(List<Double> sorted, double p) {
        if (sorted.isEmpty()) return null;
        double pos = (sorted.size() - 1) * p;
        int lo = (int) pos, hi = (int) Math.ceil(pos);
        return sorted.get(lo) + (pos - lo) * (sorted.get(hi) - sorted.get(lo));
    }

    private static void absolute(JSONObject out, String key, List<Double> data) throws JSONException {
        Collections.sort(data);
        out.put(key + "MedianUs", value(percentile(data, 0.5)))
                .put(key + "P95Us", value(percentile(data, 0.95)))
                .put(key + "MaxUs", value(percentile(data, 1)));
    }

    private static Double distribution(JSONObject out, String key, List<Double> data) throws JSONException {
        Collections.sort(data);
        Double median = percentile(data, 0.5);
        out.put(key + "SignedMedianUs", value(median))
                .put(key + "SignedMinUs", value(percentile(data, 0)))
                .put(key + "SignedMaxUs", value(percentile(data, 1)));
        List<Double> abs = new ArrayList<>(), residuals = new ArrayList<>();
        for (double x : data) {
            abs.add(Math.abs(x));
            residuals.add(Math.abs(x - median));
        }
        absolute(out, key + "Abs", abs);
        absolute(out, key + "ResidualAbs", residuals);
        return median;
    }

    synchronized JSONObject report() {
        JSONObject out = new JSONObject();
        try {
            JSONArray rows = new JSONArray();
            out.put("mainId", mainId).put("wideId", wideId)
                    .put("completed", frames.size()).put("failures", failures)
                    .put("failedFrameNumbers", new JSONArray(failedFrames)).put("frames", rows)
                    .put("timingNote", "差值为超广角减主摄，正值表示超广角更晚。中心行曝光中点估计为起曝时间加半个滚动快门偏移及半个曝光时长。缺少偏移时不估算中点。残差为减去有符号中位数后的差值。");
            List<Double> starts = new ArrayList<>(), mids = new ArrayList<>();
            Fps main = new Fps(), wide = new Fps();
            int absentMain = 0, absentWide = 0;
            for (Frame f : frames) {
                main.accept(f.main);
                wide.accept(f.wide);
                if (!f.main.present) absentMain++;
                if (!f.wide.present) absentWide++;
                if (f.paired()) starts.add(f.start());
                Double mid = f.mid();
                if (mid != null) mids.add(mid);
            }
            out.put("pairs", starts.size()).put("midPairs", mids.size())
                    .put("invalidResults", frames.size() - starts.size())
                    .put("missingMain", absentMain).put("missingWide", absentWide);
            main.write(out, "main");
            wide.write(out, "wide");
            Double medianStart = distribution(out, "start", starts);
            Double medianMid = distribution(out, "mid", mids);
            for (Frame f : frames) {
                Double start = f.start(), mid = f.mid();
                JSONObject row = new JSONObject().put("frameNumber", f.number)
                        .put("paired", f.paired()).put("startUs", value(start)).put("midUs", value(mid))
                        .put("startResidualUs", start == null ? JSONObject.NULL : (Object) (start - medianStart))
                        .put("midResidualUs", mid == null ? JSONObject.NULL : (Object) (mid - medianMid));
                if (f.error != null) row.put("metadataError", f.error);
                row.put("activeId",f.active).put("fromLogical",f.fromLogical);
                f.logical.write(row, "logical");
                f.main.write(row, "main");
                f.wide.write(row, "wide");
                rows.put(row);
            }
        } catch (RuntimeException | JSONException e) {
            try { out.put("reportError", e.getClass().getSimpleName()); }
            catch (JSONException ignored) { /* preserve usable fields */ }
        }
        return out;
    }
}
