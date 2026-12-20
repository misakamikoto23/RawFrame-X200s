package lab.x200s.probe;

import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.params.DynamicRangeProfiles;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.MediaRecorder;
import android.os.Build;
import android.util.Range;
import android.util.Size;
import android.util.SizeF;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.TreeSet;

import static android.hardware.camera2.CameraCharacteristics.*;

/** Static metadata only. No camera is opened and no image or microphone data is read. */
final class CameraReport {
    private CameraReport() {}

    static JSONObject collect(Context context) throws JSONException {
        JSONArray cameras = new JSONArray();
        JSONObject report = new JSONObject()
                .put("manufacturer", Build.MANUFACTURER)
                .put("model", Build.MODEL)
                .put("android", Build.VERSION.RELEASE)
                .put("sdk", Build.VERSION.SDK_INT)
                .put("staticOnly", true)
                .put("cameraIds", new JSONArray())
                .put("cameras", cameras);
        CameraManager manager = context.getSystemService(CameraManager.class);
        if (manager == null) return report.put("error", "CameraManager unavailable");
        Set<String> ids;
        try {
            ids = new LinkedHashSet<>(Arrays.asList(manager.getCameraIdList()));
        } catch (CameraAccessException | RuntimeException e) {
            return report.put("error", describe(e));
        }
        report.put("cameraIds", new JSONArray(ids));
        Set<String> physical = new TreeSet<>();
        for (String id : ids) cameras.put(inspect(manager, id, true, physical));
        physical.removeAll(ids);
        for (String id : physical) cameras.put(inspect(manager, id, false, null));
        return report;
    }

    private static JSONObject inspect(CameraManager manager, String id, boolean standalone,
                                      Set<String> discovered) throws JSONException {
        JSONObject out = new JSONObject().put("id", id).put("standalone", standalone)
                .put("facing", "unknown").put("level", "UNKNOWN")
                .put("logical", false).put("physicalIds", new JSONArray())
                .put("focalLengths", new JSONArray()).put("apertures", new JSONArray())
                .put("manualSensor", false).put("raw", false).put("hlg10", false)
                .put("rawMax", "—").put("video4k", false);
        // API 28 lists the physical IDs but cannot query non-standalone characteristics.
        if (!standalone && Build.VERSION.SDK_INT < 29) {
            return out.put("error", "Physical-only metadata requires API 29");
        }
        try {
            CameraCharacteristics c = manager.getCameraCharacteristics(id);
            int[] caps = c.get(REQUEST_AVAILABLE_CAPABILITIES);
            boolean logical = has(caps, REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA);
            out.put("facing", facing(c.get(LENS_FACING)))
                    .put("level", level(c.get(INFO_SUPPORTED_HARDWARE_LEVEL)))
                    .put("logical", logical).put("capabilities", ints(caps))
                    .put("manualSensor", has(caps, REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR))
                    .put("manualPost", has(caps, REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING))
                    .put("raw", has(caps, REQUEST_AVAILABLE_CAPABILITIES_RAW))
                    .put("depth", has(caps, REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT))
                    .put("tenBit", has(caps, REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT))
                    .put("ultraHighResolution", has(caps, REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR));
            if (Build.VERSION.SDK_INT >= 28 && logical) {
                try {
                    Set<String> children = new TreeSet<>(c.getPhysicalCameraIds());
                    out.put("physicalIds", new JSONArray(children));
                    if (discovered != null) discovered.addAll(children);
                } catch (RuntimeException e) {
                    out.put("physicalIdsError", describe(e));
                }
            }
            out.put("focalLengths", floats(c.get(LENS_INFO_AVAILABLE_FOCAL_LENGTHS)))
                    .put("apertures", floats(c.get(LENS_INFO_AVAILABLE_APERTURES)));
            try {
                controls(c, out);
            } catch (RuntimeException | JSONException e) {
                out.put("controlsError", describe(e));
            }
            if (Build.VERSION.SDK_INT >= 33) {
                try {
                    Hdr.read(c, out);
                } catch (RuntimeException | JSONException e) {
                    out.put("hdrError", describe(e));
                }
            }
            Summary summary = new Summary();
            try {
                streams(c.get(SCALER_STREAM_CONFIGURATION_MAP), out, "streams", summary);
            } catch (RuntimeException | JSONException e) {
                out.put("streamsError", describe(e));
            }
            if (Build.VERSION.SDK_INT >= 31) {
                try {
                    streams(c.get(SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION),
                            out, "maxResolutionStreams", summary);
                } catch (RuntimeException | JSONException e) {
                    out.put("maxResolutionStreamsError", describe(e));
                }
            }
            out.put("rawMax", summary.raw == null ? "—" : summary.raw.toString())
                    .put("video4k", summary.uhd);
        } catch (CameraAccessException | RuntimeException | JSONException e) {
            out.put("error", describe(e));
        }
        return out;
    }

    private static void controls(CameraCharacteristics c, JSONObject out) throws JSONException {
        int[] af = c.get(CONTROL_AF_AVAILABLE_MODES);
        int[] ois = c.get(LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION);
        int[] eis = c.get(CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES);
        int[] nr = c.get(NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES);
        Float nearest = c.get(LENS_INFO_MINIMUM_FOCUS_DISTANCE);
        out.put("iso", range(c.get(SENSOR_INFO_SENSITIVITY_RANGE)))
                .put("maxAnalogIso", c.get(SENSOR_MAX_ANALOG_SENSITIVITY))
                .put("exposureNs", range(c.get(SENSOR_INFO_EXPOSURE_TIME_RANGE)))
                .put("maxFrameDurationNs", c.get(SENSOR_INFO_MAX_FRAME_DURATION))
                .put("fpsRanges", ranges(c.get(CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)))
                .put("aeModes", ints(c.get(CONTROL_AE_AVAILABLE_MODES)))
                .put("aeLock", c.get(CONTROL_AE_LOCK_AVAILABLE))
                .put("awbModes", ints(c.get(CONTROL_AWB_AVAILABLE_MODES)))
                .put("awbLock", c.get(CONTROL_AWB_LOCK_AVAILABLE))
                .put("afModes", ints(af)).put("continuousVideoAf", has(af, CONTROL_AF_MODE_CONTINUOUS_VIDEO))
                .put("manualFocus", has(af, CONTROL_AF_MODE_OFF) && nearest != null && nearest > 0)
                .put("minimumFocusDistance", nearest)
                .put("focusCalibration", c.get(LENS_INFO_FOCUS_DISTANCE_CALIBRATION))
                .put("oisModes", ints(ois)).put("ois", has(ois, LENS_OPTICAL_STABILIZATION_MODE_ON))
                .put("eisModes", ints(eis)).put("eis", has(eis, CONTROL_VIDEO_STABILIZATION_MODE_ON)
                        || has(eis, CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION))
                .put("noiseReductionModes", ints(nr)).put("noiseReductionOff", has(nr, NOISE_REDUCTION_MODE_OFF))
                .put("toneMapModes", ints(c.get(TONEMAP_AVAILABLE_TONE_MAP_MODES)))
                .put("maxCurvePoints", c.get(TONEMAP_MAX_CURVE_POINTS))
                .put("depthExclusive", c.get(DEPTH_DEPTH_IS_EXCLUSIVE))
                .put("digitalZoomMax", c.get(SCALER_AVAILABLE_MAX_DIGITAL_ZOOM))
                .put("orientation", c.get(SENSOR_ORIENTATION));
        SizeF mm = c.get(SENSOR_INFO_PHYSICAL_SIZE);
        if (mm != null) out.put("sensorMm", floats(new float[]{mm.getWidth(), mm.getHeight()}));
        Size pixels = c.get(SENSOR_INFO_PIXEL_ARRAY_SIZE);
        if (pixels != null) out.put("pixelArray", pixels.toString());
        if (Build.VERSION.SDK_INT >= 30) out.put("zoomRatio", range(c.get(CONTROL_ZOOM_RATIO_RANGE)));
        if (Build.VERSION.SDK_INT >= 31) {
            Size max = c.get(SENSOR_INFO_PIXEL_ARRAY_SIZE_MAXIMUM_RESOLUTION);
            if (max != null) out.put("maxPixelArray", max.toString());
        }
        java.util.List<CaptureResult.Key<?>> keys = c.getAvailableCaptureResultKeys();
        out.put("noiseProfile", keys.contains(CaptureResult.SENSOR_NOISE_PROFILE));
        if (Build.VERSION.SDK_INT >= 29) {
            out.put("activePhysicalIdReadable", keys.contains(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID));
        }
    }

    // Isolate API 33 classes from the verifier on older Android releases.
    private static final class Hdr {
        static void read(CameraCharacteristics c, JSONObject out) throws JSONException {
            DynamicRangeProfiles p = c.get(REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES);
            JSONArray profiles = new JSONArray();
            out.put("dynamicRangeProfiles", profiles);
            if (p == null) return;
            Set<Long> supported = new TreeSet<>(p.getSupportedProfiles());
            out.put("hlg10", supported.contains(DynamicRangeProfiles.HLG10));
            for (long id : supported) {
                String name = id == DynamicRangeProfiles.STANDARD ? "STANDARD"
                        : id == DynamicRangeProfiles.HLG10 ? "HLG10"
                        : id == DynamicRangeProfiles.HDR10 ? "HDR10"
                        : id == DynamicRangeProfiles.HDR10_PLUS ? "HDR10_PLUS"
                        : "PROFILE_" + id;
                profiles.put(new JSONObject().put("id", id).put("name", name)
                        .put("extraLatency", p.isExtraLatencyPresent(id))
                        .put("compatibleProfileIds", new JSONArray(new TreeSet<>(
                                p.getProfileCaptureRequestConstraints(id)))));
            }
        }
    }

    private static final class Summary {
        Size raw;
        boolean uhd;
    }

    private static void streams(StreamConfigurationMap map, JSONObject out, String key,
                                Summary summary) throws JSONException {
        if (map == null) return;
        JSONObject result = new JSONObject();
        out.put(key, result);
        for (int format : map.getOutputFormats()) {
            String name = formatName(format);
            JSONArray rows = new JSONArray();
            result.put(name, rows);
            try {
                addSizes(map, map.getOutputSizes(format), format, false, rows, summary);
                addSizes(map, map.getHighResolutionOutputSizes(format), format, true, rows, summary);
            } catch (RuntimeException e) {
                result.put(name + "Error", describe(e));
            }
        }
        JSONArray recorder = new JSONArray();
        result.put("MediaRecorder", recorder);
        try {
            addSizes(map, map.getOutputSizes(MediaRecorder.class), null, false, recorder, summary);
        } catch (RuntimeException e) {
            result.put("MediaRecorderError", describe(e));
        }
        JSONArray highSpeed = new JSONArray();
        result.put("constrainedHighSpeed", highSpeed);
        try {
            for (Size size : map.getHighSpeedVideoSizes()) {
                highSpeed.put(new JSONObject().put("size", size.toString())
                        .put("fpsRanges", ranges(map.getHighSpeedVideoFpsRangesFor(size))));
            }
        } catch (RuntimeException e) {
            result.put("highSpeedError", describe(e));
        }
    }

    // Null format means the MediaRecorder surface class. Durations are per stream,
    // not guarantees about the encoder or the frame rate of a combined session.
    private static void addSizes(StreamConfigurationMap map, Size[] sizes, Integer format,
                                 boolean slow, JSONArray rows, Summary summary) throws JSONException {
        if (sizes == null) return;
        for (Size size : sizes) {
            if (size == null) continue;
            if (format != null && format == ImageFormat.RAW_SENSOR &&
                    (summary.raw == null || area(size) > area(summary.raw))) summary.raw = size;
            if ((format == null || format == ImageFormat.PRIVATE)
                    && size.getWidth() == 3840 && size.getHeight() == 2160) summary.uhd = true;
            JSONObject row = new JSONObject().put("size", size.toString());
            if (slow) row.put("highResolution", true);
            try {
                long min = format == null ? map.getOutputMinFrameDuration(MediaRecorder.class, size)
                        : map.getOutputMinFrameDuration(format, size);
                row.put("minFrameDurationNs", min);
                long stall = format == null ? map.getOutputStallDuration(MediaRecorder.class, size)
                        : map.getOutputStallDuration(format, size);
                row.put("stallDurationNs", stall);
            } catch (RuntimeException e) {
                row.put("timingError", describe(e));
            }
            rows.put(row);
        }
    }

    private static long area(Size s) { return (long) s.getWidth() * s.getHeight(); }

    private static String formatName(int format) {
        switch (format) {
            case ImageFormat.PRIVATE: return "PRIVATE";
            case ImageFormat.RAW_SENSOR: return "RAW_SENSOR";
            case ImageFormat.RAW10: return "RAW10";
            case ImageFormat.RAW12: return "RAW12";
            case ImageFormat.RAW_PRIVATE: return "RAW_PRIVATE";
            case ImageFormat.YUV_420_888: return "YUV_420_888";
            case ImageFormat.YCBCR_P010: return "YCBCR_P010";
            case ImageFormat.JPEG: return "JPEG";
            case ImageFormat.JPEG_R: return "JPEG_R";
            case ImageFormat.HEIC: return "HEIC";
            case ImageFormat.DEPTH16: return "DEPTH16";
            case ImageFormat.DEPTH_POINT_CLOUD: return "DEPTH_POINT_CLOUD";
            case ImageFormat.DEPTH_JPEG: return "DEPTH_JPEG";
            default: return "FORMAT_" + format;
        }
    }

    private static String facing(Integer value) {
        if (value == null) return "unknown";
        switch (value) {
            case LENS_FACING_BACK: return "back";
            case LENS_FACING_FRONT: return "front";
            case LENS_FACING_EXTERNAL: return "external";
            default: return "unknown";
        }
    }

    private static String level(Integer value) {
        if (value == null) return "UNKNOWN";
        switch (value) {
            case INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY: return "LEGACY";
            case INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED: return "LIMITED";
            case INFO_SUPPORTED_HARDWARE_LEVEL_FULL: return "FULL";
            case INFO_SUPPORTED_HARDWARE_LEVEL_3: return "LEVEL_3";
            case INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL: return "EXTERNAL";
            default: return "UNKNOWN";
        }
    }

    private static boolean has(int[] array, int target) {
        if (array != null) for (int x : array) if (x == target) return true;
        return false;
    }

    private static JSONArray ints(int[] values) {
        JSONArray a = new JSONArray();
        if (values != null) for (int v : values) a.put(v);
        return a;
    }

    private static JSONArray floats(float[] values) throws JSONException {
        JSONArray a = new JSONArray();
        if (values != null) for (float v : values) if (Float.isFinite(v)) a.put((Object) v);
        return a;
    }

    private static JSONArray range(Range<?> value) {
        JSONArray a = new JSONArray();
        if (value != null) a.put(value.getLower()).put(value.getUpper());
        return a;
    }

    private static JSONArray ranges(Range<Integer>[] values) {
        JSONArray a = new JSONArray();
        if (values != null) for (Range<Integer> r : values) a.put(range(r));
        return a;
    }

    private static String describe(Exception e) {
        if (e instanceof CameraAccessException) {
            return "CameraAccessException(" + ((CameraAccessException) e).getReason() + ")";
        }
        return e.getClass().getSimpleName();
    }
}
