package lab.x200s.raw;

import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.params.BlackLevelPattern;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;

/** A replay description contains numeric metadata and file names, never image buffers. */
final class FusionInputs {
    private final JSONArray rows = new JSONArray();
    private final CameraCharacteristics camera;
    private final JSONObject report;
    private PortableColor firstColor;
    private long previous;

    FusionInputs(CameraCharacteristics camera, JSONObject report) throws Exception {
        this.camera = camera;
        this.report = report;
        report.put("fusionInputs", rows);
    }

    void add(CaptureResult result, String name, long bytes, long stamp, int index) throws Exception {
        if (result == null || stamp <= previous || index != rows.length() ||
                !Long.valueOf(stamp).equals(result.get(CaptureResult.SENSOR_TIMESTAMP)))
            throw new IOException("融合帧序或时间戳不匹配");
        Long time = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
        Integer iso = result.get(CaptureResult.SENSOR_SENSITIVITY);
        if (time == null || time <= 0 || iso == null || iso <= 0) throw new IOException("缺少曝光或 ISO");
        Integer white = result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL);
        if (white == null) white = camera.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL);
        float[] black = result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL);
        if (black == null) {
            BlackLevelPattern pattern = camera.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN);
            if (pattern == null) throw new IOException("缺少 RAW 黑电平");
            int[] fixed = new int[4];
            pattern.copyTo(fixed, 0);
            black = new float[]{fixed[0], fixed[1], fixed[2], fixed[3]};
        }
        PackedBayer.checkLevels(report.getInt("rawStorageBits"), white == null ? 0 : white, black);
        PortableColor color = firstColor;
        if (index == 0 || report.has("shiftTarget")) {
            try {
                color = new PortableColor();
                color.read(camera, report.getInt("cfa"), result);
                checkGains(color);
            } catch (IOException | RuntimeException failure) {
                if (firstColor == null) throw failure;
                color = firstColor;
                report.put("shiftColorFallbacks", report.optInt("shiftColorFallbacks") + 1);
            }
        }
        if (index == 0) firstColor = color;
        rows.put(row(name, bytes, stamp, time, iso, black, white, color));
        previous = stamp;
    }

    private static void checkGains(PortableColor color) throws IOException {
        for (float gain : color.gains)
            if (!(gain > 0 && gain <= 64)) throw new IOException("原片白平衡数值无效");
    }

    private static JSONObject row(String name, long bytes, long stamp, long time, int iso,
                                  float[] black, int white, PortableColor color) throws Exception {
        return new JSONObject().put("file", name).put("bytes", bytes).put("timestampNs", stamp)
                .put("exposureNs", time).put("iso", iso).put("black", new JSONArray(black))
                .put("white", white).put("gains", new JSONArray(color.gains))
                .put("ccm", new JSONArray(color.matrix)).put("wbSource", color.wbSource)
                .put("ccmSource", color.ccmSource);
    }

    static float[] numbers(JSONArray data, int count) throws Exception {
        if (data.length() != count) throw new IOException("校准参数长度错误");
        float[] values = new float[count];
        for (int i = 0; i < count; i++) {
            values[i] = (float) data.getDouble(i);
            if (!Float.isFinite(values[i])) throw new IOException("校准参数无效");
        }
        return values;
    }

    static PortableColor color(JSONObject input) throws Exception {
        PortableColor color = new PortableColor();
        System.arraycopy(numbers(input.getJSONArray("gains"), 4), 0, color.gains, 0, 4);
        System.arraycopy(numbers(input.getJSONArray("ccm"), 9), 0, color.matrix, 0, 9);
        color.wbSource = input.getString("wbSource");
        color.ccmSource = input.getString("ccmSource");
        return color;
    }

    static String shiftName(int index) {
        return String.format(Locale.US, "RAW_%02d.dng", index);
    }

    static void verifySources(Path dir, JSONObject report, int count) throws Exception {
        if (!report.has("fusionInputs")) {
            // Old groups are recoverable only if their DNGs also carry the missing calibration.
            legacy(dir.toFile(), report, count);
            return;
        }
        JSONArray rows = report.getJSONArray("fusionInputs");
        if (rows.length() != count) throw new IOException("原片与校准参数数量不符");
        for (int i = 0; i < count; i++) {
            JSONObject input = rows.getJSONObject(i);
            sourcePath(dir, i, input.getString("file"), input.getLong("bytes"));
        }
    }

    private static Path sourcePath(Path dir, int index, String name, long bytes) throws IOException {
        String base = String.format(Locale.US, "RAW_%06d", index);
        if (!name.equals(base + ".dng") && !name.equals(base + ".raw"))
            throw new IOException("原片名称或帧序不匹配");
        Path path = dir.resolve(name);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || bytes <= 0 || Files.size(path) != bytes)
            throw new IOException("原片缺失或长度变化：" + name);
        return path;
    }

    static FileChannel source(File dir, int index, String name, long bytes) throws IOException {
        Path path = sourcePath(dir.toPath(), index, name, bytes);
        return FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
    }

    /** v1.18.0 did not persist the Camera2 transform. Replay only fully paired, identifiable DNGs.
     * The DNG forward-matrix fallback is explicitly labelled, not a bit-equivalence claim. */
    static JSONArray legacy(File dir, JSONObject report, int count) throws Exception {
        Path timeline = dir.toPath().resolve("frames.csv");
        if (!Files.isRegularFile(timeline, LinkOption.NOFOLLOW_LINKS) || Files.size(timeline) > 1024 * 1024)
            throw new IOException("旧组缺少可核对的逐帧记录");
        JSONArray inputs = new JSONArray();
        int cfa = report.getInt("cfa");
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                Files.newInputStream(timeline, LinkOption.NOFOLLOW_LINKS), StandardCharsets.UTF_8))) {
            String header = reader.readLine();
            if (header == null || !header.startsWith("index,file,image_timestamp_ns,metadata_timestamp_ns,metadata_available,iso,exposure_ns,"))
                throw new IOException("无法识别旧组时间表");
            for (int i = 0; i < count; i++) {
                String line = reader.readLine();
                String[] fields = line == null ? new String[0] : line.split(",", 8);
                if (fields.length != 8 || Integer.parseInt(fields[0]) != i ||
                        !fields[1].equals(String.format(Locale.US, "RAW_%06d.dng", i)) ||
                        !fields[2].equals(fields[3]) || !"true".equals(fields[4]))
                    throw new IOException("旧组需要完整 DNG 和逐帧时间戳配对");
                long size = new File(dir, fields[1]).length();
                try (FileChannel file = source(dir, i, fields[1], size)) {
                    BayerDng dng = new BayerDng(file, report.getInt("width"), report.getInt("height"), cfa);
                    PortableColor color = new PortableColor();
                    float[] neutral = dng.rationals(50728, 3, false);
                    for (float v : neutral) if (!(v > 0)) throw new IOException("旧组 DNG 中性点无效");
                    for (int j = 0; j < 4; j++)
                        color.gains[j] = neutral[1] / neutral[j == cfa ? 0 : j == (cfa ^ 3) ? 2 : 1];
                    checkGains(color);
                    color.wbSource = "DNG AsShotNeutral";
                    color.fromForward(dng.rationals(50964, 9, true));
                    color.ccmSource = "DNG ForwardMatrix1 (approximate)";
                    inputs.put(row(fields[1], size, Long.parseLong(fields[2]), Long.parseLong(fields[6]),
                            Integer.parseInt(fields[5]), dng.rationals(50714, 4, false), dng.integer(50717), color));
                }
            }
            if (reader.readLine() != null) throw new IOException("时间表与原片数量不符");
        }
        return inputs;
    }
}
