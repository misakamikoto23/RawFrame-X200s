package lab.x200s.probe;

import android.media.MediaCodecInfo;
import android.media.MediaCodecInfo.CodecCapabilities;
import android.media.MediaCodecInfo.CodecProfileLevel;
import android.media.MediaCodecInfo.EncoderCapabilities;
import android.media.MediaCodecInfo.VideoCapabilities;
import android.media.MediaCodecList;
import android.os.Build;
import android.util.Range;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Read-only MediaCodec declarations. No encoder is instantiated or benchmarked. */
final class EncoderReport {
    private static final String AVC = "video/avc";
    private static final String HEVC = "video/hevc";
    private static final String AV1 = "video/av01";
    private static final int[] RATES = {24, 25, 30, 50, 60, 120};

    private EncoderReport() {}

    static JSONObject collect() throws JSONException {
        JSONArray encoders = new JSONArray();
        JSONArray errors = new JSONArray();
        JSONObject report = new JSONObject()
                .put("encoders", encoders)
                .put("errors", errors)
                .put("measured", false)
                .put("scope", "MediaCodec 声明值，含软件编码器。Main10 与 4K60 分别统计，"
                        + "不保证组合支持、相机输出或实时性能。硬件属性在 Android 10 以下未知。")
                .put("hevcMain10", false)
                .put("hevc4k60", false);
        MediaCodecInfo[] infos;
        try {
            infos = new MediaCodecList(MediaCodecList.ALL_CODECS).getCodecInfos();
        } catch (RuntimeException | LinkageError e) {
            errors.put("MediaCodecList: " + e);
            return report;
        }
        for (MediaCodecInfo info : infos) {
            String name = "unknown";
            try {
                if (!info.isEncoder()) continue;
                name = info.getName();
                for (String mime : info.getSupportedTypes()) {
                    if (!AVC.equalsIgnoreCase(mime) && !HEVC.equalsIgnoreCase(mime)
                            && !AV1.equalsIgnoreCase(mime)) continue;
                    JSONObject row = new JSONObject().put("name", name).put("mime", mime);
                    encoders.put(row);
                    try {
                        inspect(info, mime, row);
                    } catch (RuntimeException | LinkageError | JSONException e) {
                        row.put("error", e.toString());
                        errors.put(name + " " + mime + ": " + e);
                    }
                    if (HEVC.equalsIgnoreCase(mime)) {
                        if (row.optBoolean("main10")) report.put("hevcMain10", true);
                        JSONObject uhd = row.optJSONObject("3840x2160");
                        if (uhd != null && uhd.optBoolean("60")) report.put("hevc4k60", true);
                    }
                }
            } catch (RuntimeException | LinkageError e) {
                errors.put(name + ": " + e);
            }
        }
        return report;
    }

    private static void inspect(MediaCodecInfo info, String mime, JSONObject row)
            throws JSONException {
        row.put("hardwareAccelerated", JSONObject.NULL)
                .put("softwareOnly", JSONObject.NULL).put("alias", JSONObject.NULL);
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                row.put("hardwareAccelerated", info.isHardwareAccelerated())
                        .put("softwareOnly", info.isSoftwareOnly()).put("alias", info.isAlias())
                        .put("canonicalName", info.getCanonicalName());
            } catch (RuntimeException | LinkageError e) {
                row.put("classificationError", e.toString());
            }
        }
        CodecCapabilities caps = info.getCapabilitiesForType(mime);
        boolean surface = false;
        JSONArray formats = new JSONArray();
        if (caps.colorFormats != null) {
            for (int format : caps.colorFormats) {
                formats.put(format);
                surface |= format == CodecCapabilities.COLOR_FormatSurface;
            }
        }
        row.put("surfaceInput", surface).put("colorFormats", formats);
        JSONArray profiles = new JSONArray();
        boolean main10 = false;
        boolean avcHigh10 = false;
        if (caps.profileLevels != null) {
            for (CodecProfileLevel pl : caps.profileLevels) {
                if (pl == null) continue;
                int p = pl.profile;
                profiles.put(new JSONObject().put("profile", p).put("level", pl.level));
                if (HEVC.equalsIgnoreCase(mime)) {
                    main10 |= p == CodecProfileLevel.HEVCProfileMain10
                            || p == CodecProfileLevel.HEVCProfileMain10HDR10
                            || p == CodecProfileLevel.HEVCProfileMain10HDR10Plus;
                } else if (AV1.equalsIgnoreCase(mime)) {
                    main10 |= p == CodecProfileLevel.AV1ProfileMain10
                            || p == CodecProfileLevel.AV1ProfileMain10HDR10
                            || p == CodecProfileLevel.AV1ProfileMain10HDR10Plus;
                } else {
                    avcHigh10 |= p == CodecProfileLevel.AVCProfileHigh10;
                }
            }
        }
        row.put("profileLevels", profiles);
        if (AVC.equalsIgnoreCase(mime)) row.put("high10", avcHigh10);
        else row.put("main10", main10);
        VideoCapabilities v = caps.getVideoCapabilities();
        if (v == null) {
            row.put("videoCapsMissing", true);
        } else {
            row.put("1920x1080", rates(v, 1920, 1080));
            row.put("3840x2160", rates(v, 3840, 2160));
            row.put("bitrateBps", endpoints(v.getBitrateRange()))
                    .put("widthPx", endpoints(v.getSupportedWidths()))
                    .put("heightPx", endpoints(v.getSupportedHeights()))
                    .put("fps", endpoints(v.getSupportedFrameRates()))
                    .put("widthAlignment", v.getWidthAlignment())
                    .put("heightAlignment", v.getHeightAlignment());
        }
        EncoderCapabilities enc = caps.getEncoderCapabilities();
        if (enc != null) {
            row.put("cbr", enc.isBitrateModeSupported(EncoderCapabilities.BITRATE_MODE_CBR))
                    .put("vbr", enc.isBitrateModeSupported(EncoderCapabilities.BITRATE_MODE_VBR))
                    .put("cq", enc.isBitrateModeSupported(EncoderCapabilities.BITRATE_MODE_CQ));
        }
    }

    private static JSONArray endpoints(Range<?> range) {
        return new JSONArray().put(range.getLower()).put(range.getUpper());
    }

    private static JSONObject rates(VideoCapabilities v, int width, int height)
            throws JSONException {
        JSONObject out = new JSONObject();
        for (int fps : RATES) {
            String key = Integer.toString(fps);
            try {
                out.put(key, v.areSizeAndRateSupported(width, height, fps));
            } catch (RuntimeException | LinkageError e) {
                out.put(key, JSONObject.NULL).put(key + "Error", e.toString());
            }
        }
        try {
            if (v.isSizeSupported(width, height)) {
                out.put("fpsRange", endpoints(v.getSupportedFrameRatesFor(width, height)));
                Range<Double> estimate = v.getAchievableFrameRatesFor(width, height);
                if (estimate != null) out.put("vendorEstimatedFps", endpoints(estimate));
            }
        } catch (RuntimeException | LinkageError e) {
            out.put("rangeError", e.toString());
        }
        return out;
    }
}
