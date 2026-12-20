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
import java.util.Map;

/** One callback per exposure stage. Physical fields are never filled from the logical result. */
final class EvLog extends CameraCaptureSession.CaptureCallback {
    private final ArrayList<JSONObject> rows = new ArrayList<>();
    private int failures, errors;
    private volatile boolean aborted;
    volatile boolean done;

    EvLog() {}

    synchronized int count() { return rows.size(); }

    synchronized JSONObject report() {
        try {
            return new JSONObject().put("frames", new JSONArray(rows)).put("completed", rows.size())
                    .put("failures", failures).put("metadataErrors", errors)
                    .put("done", done).put("aborted", aborted);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override public synchronized void onCaptureCompleted(CameraCaptureSession session,
            CaptureRequest request, TotalCaptureResult result) {
        try {
            Object tag = request.getTag();
            JSONObject row = new JSONObject().put("tag", tag == null ? JSONObject.NULL : tag.toString())
                    .put("frameNumber", result.getFrameNumber());
            Map<String, ? extends CaptureResult> physical = null;
            try {
                if (Build.VERSION.SDK_INT >= 31) physical = result.getPhysicalCameraTotalResults();
                else if (Build.VERSION.SDK_INT >= 28) physical = result.getPhysicalCameraResults();
            } catch (RuntimeException e) { errors++; }
            read(row, "main", physical == null ? null : physical.get("2"));
            read(row, "wide", physical == null ? null : physical.get("4"));
            read(row, "logical", result);
            rows.add(row);
        } catch (JSONException | RuntimeException e) {
            errors++;
        }
    }

    private void read(JSONObject row, String p, CaptureResult result) throws JSONException {
        row.put(p + "Present", result != null);
        put(row, p + "TimestampNs", result, CaptureResult.SENSOR_TIMESTAMP);
        put(row, p + "ExposureNs", result, CaptureResult.SENSOR_EXPOSURE_TIME);
        put(row, p + "Iso", result, CaptureResult.SENSOR_SENSITIVITY);
        put(row, p + "Boost", result, CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST);
        put(row, p + "FocalLengthMm", result, CaptureResult.LENS_FOCAL_LENGTH);
        put(row, p + "Compensation", result, CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION);
        put(row, p + "AeMode", result, CaptureResult.CONTROL_AE_MODE);
        put(row, p + "AeState", result, CaptureResult.CONTROL_AE_STATE);
        put(row, p + "RollingSkewNs", result, CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW);
    }

    private <T> void put(JSONObject row, String name, CaptureResult result, CaptureResult.Key<T> key)
            throws JSONException {
        Object v = null;
        if (result != null) {
            try { v = result.get(key); }
            catch (RuntimeException e) { errors++; }
        }
        if (v instanceof Float && !Float.isFinite((Float) v)) v = null;
        row.put(name, v == null ? JSONObject.NULL : v);
    }

    @Override public synchronized void onCaptureFailed(CameraCaptureSession session,
            CaptureRequest request, CaptureFailure failure) {
        failures++;
    }

    @Override public void onCaptureSequenceCompleted(CameraCaptureSession session,
            int sequenceId, long frameNumber) {
        done = true;
    }

    @Override public void onCaptureSequenceAborted(CameraCaptureSession session, int sequenceId) {
        aborted = true;
        done = true;
    }
}
