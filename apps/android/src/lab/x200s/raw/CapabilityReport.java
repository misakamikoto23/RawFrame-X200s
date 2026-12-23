package lab.x200s.raw;

import android.app.ActivityManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.hardware.camera2.CameraCharacteristics;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Process;
import android.provider.MediaStore;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static android.hardware.camera2.CameraCharacteristics.*;
import static android.provider.MediaStore.MediaColumns.*;
import static lab.x200s.raw.DeviceCatalog.*;

/** A declaration is not a measurement. UI and export share the exact same mode decisions. */
final class CapabilityReport {
    private static final String[] CFA = {"RGGB", "GRBG", "GBRG", "BGGR"};
    private static final String DIRECTORY = Environment.DIRECTORY_DOWNLOADS + "/RawFrame/Diagnostics/";

    static final class Mode {
        final String key, title, reason;
        final boolean candidate;

        Mode(String key, String title, boolean candidate, String reason) {
            this.key = key;
            this.title = title;
            this.candidate = candidate;
            this.reason = reason;
        }
    }

    static final class Card {
        final String cameraId, physicalId, name, unavailable;
        final String facing, cfa;
        final boolean bayer;
        final Lens lens;
        final List<Mode> modes = new ArrayList<>();

        Card(String id, String physical, String reason) {
            cameraId = id;
            physicalId = physical;
            name = "镜头 " + (physical == null ? id : id + "/" + physical);
            unavailable = reason;
            lens = null;
            facing = cfa = null;
            bayer = false;
        }

        Card(Lens l, boolean logical) {
            cameraId = l.id;
            physicalId = l.physical;
            lens = l;
            name = (logical ? "逻辑相机  ·  " : "镜头  ·  ") + l.name;
            Integer direction = read(l.info, LENS_FACING);
            facing = facingName(direction);
            unavailable = facing == null ? "镜头朝向未知，无法生成完整的镜头记录" : null;
            Integer pattern = read(l.info, SENSOR_INFO_COLOR_FILTER_ARRANGEMENT);
            cfa = pattern != null && pattern >= 0 && pattern < CFA.length ? CFA[pattern] : null;
            bayer = l.hasRaw() && cfa != null;
            boolean jpeg = l.outputs.stream().anyMatch(o -> !o.raw());
            modes.add(new Mode("jpeg", "JPEG", jpeg, jpeg ? "公开 JPEG 尺寸" : "未公开 JPEG 输出"));
            String rawReason = !l.hasRaw() ? "未公开可读 RAW" :
                    cfa == null ? "未声明标准 Bayer 排列" : l.outputs.get(0).label() + " · " + cfa;
            modes.add(new Mode("bayer", "Bayer RAW", bayer, rawReason));
            boolean hdr = l.outputs.stream().anyMatch(l::canHdr);
            modes.add(new Mode("hdr3", "三张 HDR", hdr, hdr ? "固定 ISO · ±1 EV" : l.hdrReason()));
            for (int count : ShiftBracket.MODES) {
                boolean shift = l.outputs.stream().anyMatch(o -> l.canShift(o, count));
                boolean bracket = count == ShiftBracket.HDR;
                String reason;
                if (shift) reason = bracket ? "三档曝光，每档 16 张" : "静物手持，需验证连拍节奏";
                else if (!bayer) reason = rawReason;
                else if (bracket && !l.manual) reason = "未开放手动曝光";
                else reason = "尺寸、位深、校准或进程内存不符合要求";
                modes.add(new Mode("shift" + count, (bracket ? "HDR 超分 " : "超分 ") + count, shift, reason));
            }
            modes.add(new Mode("sdr", "SDR 录像", !l.video.isEmpty(),
                    l.video.isEmpty() ? "未匹配录像尺寸与编码器" : l.video.get(0).label()));
            modes.add(new Mode("log", "RAW → Log", !l.logSources.isEmpty(),
                    l.logSources.isEmpty() ? l.logReason() : l.logSources.size() + " 种输入 · 8 位编码"));
            modes.add(new Mode("hlg10", "HLG10", !l.hlg.isEmpty(),
                    !l.hlg.isEmpty() ? l.hlg.get(0).label() : Build.VERSION.SDK_INT < 33 ?
                            "需要 Android 13 或更高版本" : "未匹配 HLG10 编码与 SDR 取景组合"));
        }

        private static String facingName(Integer facing) {
            if (facing == null) return null;
            switch (facing) {
                case LENS_FACING_BACK: return "back";
                case LENS_FACING_FRONT: return "front";
                case LENS_FACING_EXTERNAL: return "external";
                default: return null;
            }
        }
    }

    // OEM/USB camera IDs may be arbitrary strings. Only short numeric IDs leave the device;
    // aliases are deterministic within this report and never derived from a hardware identifier.
    private static String publicId(String value, Map<String, String> aliases) {
        if (value.matches("[0-9]{1,4}")) return value;
        return aliases.computeIfAbsent(value, ignored -> "lens-" + (aliases.size() + 1));
    }

    static JSONObject create(Context context, DeviceCatalog catalog) throws Exception {
        ActivityManager memory = context.getSystemService(ActivityManager.class);
        JSONObject device = new JSONObject()
                .put("manufacturer", Build.MANUFACTURER).put("model", Build.MODEL)
                .put("osVersion", Build.VERSION.RELEASE).put("osBuild", Build.ID)
                .put("apiLevel", Build.VERSION.SDK_INT).put("is64BitProcess", Process.is64Bit())
                .put("isLowRamDevice", memory != null && memory.isLowRamDevice())
                .put("maxHeapMiB", Runtime.getRuntime().maxMemory() >> 20);
        String version = context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName;
        JSONObject report = new JSONObject()
                .put("schemaVersion", "1.0.0").put("generatedAt", Instant.now().toString())
                .put("platform", "android").put("appVersion", version)
                .put("coreVersion", FusionJob.CORE_VERSION)
                .put("evidenceLevel", "declared-only").put("device", device);
        JSONArray lenses = new JSONArray();
        JSONArray unavailable = new JSONArray();
        Map<String, String> aliases = new LinkedHashMap<>();
        for (Card card : catalog.cards) {
            JSONObject item = new JSONObject().put("cameraId", publicId(card.cameraId, aliases));
            if (card.physicalId != null) item.put("physicalId", publicId(card.physicalId, aliases));
            if (card.unavailable != null) {
                unavailable.put(item.put("reason", card.unavailable));
                continue;
            }
            CameraCharacteristics info = card.lens.info;
            float[] focal = read(info, LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            if (focal != null && focal.length > 0 && Float.isFinite(focal[0]) && focal[0] > 0)
                item.put("focalLengthMm", (double) focal[0]);
            Integer angle = read(info, SENSOR_ORIENTATION);
            if (angle != null && angle >= 0 && angle < 360 && angle % 90 == 0)
                item.put("sensorOrientationDeg", angle);
            JSONObject modes = new JSONObject();
            for (Mode mode : card.modes) {
                modes.put(mode.key, new JSONObject()
                        .put("status", mode.candidate ? "PARTIAL" : "UNSUPPORTED").put("reason", mode.reason));
            }
            lenses.put(item.put("facing", card.facing).put("bayerRawAvailable", card.bayer)
                    .put("cfaPattern", card.cfa == null ? JSONObject.NULL : card.cfa)
                    .put("manualSensorExposure", card.lens.manual)
                    .put("whiteLevel", read(info, SENSOR_INFO_WHITE_LEVEL))
                    .put("dynamicWhiteLevel", dynamicWhite(info))
                    .put("rawFormats", formats(card.lens)).put("modes", modes));
        }
        if (unavailable.length() > 0) report.put("unavailableLenses", unavailable);
        return report.put("lenses", lenses);
    }

    private static JSONArray formats(Lens lens) throws JSONException {
        JSONArray values = new JSONArray();
        for (Output output : lens.outputs) {
            if (!output.raw()) continue;
            PortableRate rate = output.rate;
            values.put(new JSONObject().put("format", output.name())
                    .put("width", output.size.getWidth()).put("height", output.size.getHeight())
                    .put("storageBits", rate.storageBits).put("highResOnly", rate.highOnly)
                    .put("minFrameDurationNs", rate.minNs > 0 ? rate.minNs : JSONObject.NULL)
                    .put("stallDurationNs", rate.stallNs >= 0 ? rate.stallNs : JSONObject.NULL));
        }
        return values;
    }

    static String save(Context app, DeviceCatalog catalog) throws Exception {
        byte[] bytes = create(app, catalog).toString(2).getBytes(StandardCharsets.UTF_8);
        String name = "RawFrame-capability-" + System.currentTimeMillis() + ".json";
        ContentResolver resolver = app.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(DISPLAY_NAME, name);
        values.put(RELATIVE_PATH, DIRECTORY);
        values.put(MIME_TYPE, "application/json");
        values.put(IS_PENDING, 1);
        Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("无法创建报告");
        boolean published = false;
        try {
            try (OutputStream out = resolver.openOutputStream(uri, "w")) {
                if (out == null) throw new IOException("无法写入报告");
                out.write(bytes);
            }
            values.clear();
            values.put(IS_PENDING, 0);
            if (resolver.update(uri, values, null, null) != 1) throw new IOException("无法发布报告");
            published = true;
            return DIRECTORY + name;
        } finally {
            if (!published) resolver.delete(uri, null, null);
        }
    }

    private CapabilityReport() {}
}
