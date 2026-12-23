package lab.x200s.raw;

import android.content.Context;
import android.net.Uri;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.function.Consumer;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** The capture manifest is the durable handoff. No camera or Activity survives in the queue. */
final class FusionJob {
    static final String CORE_VERSION = "1.0.0";
    final Context app;
    final String id;
    final File dir;
    final JSONObject report;
    final boolean portable;
    final int width, height, orientation, target, cfa, stops;
    final long wall;
    private final String manifest;
    private final FusionService.Work work;
    private final Consumer<String> progress;

    private static boolean eligible(JSONObject j) {
        if (!"android".equals(j.optString("platform", "android")) ||
                !"1.0.0".equals(j.optString("schemaVersion", "1.0.0"))) return false;
        int saved = j.optInt("saved");
        if (j.optString("id").startsWith("SHIFT_")) {
            JSONArray rows = j.optJSONArray("frames");
            if (!ShiftBracket.valid(saved) || saved != j.optInt("target") || rows == null || rows.length() != saved)
                return false;
            return (saved == ShiftBracket.HDR) == j.optBoolean("hdrRequested");
        }
        if (j.has("nonBayerArrangement")) return false;
        String format = j.optString("format");
        if (!"RAW_SENSOR".equals(format) && !"RAW10".equals(format) && !"RAW12".equals(format)) return false;
        String mode = j.optString("mode");
        int target = j.optInt("shiftTarget");
        if ("HDR3".equals(mode)) return saved == 3 && target == 0;
        return ShiftBracket.valid(target) && saved == target &&
                (target == ShiftBracket.HDR ? "HDR_SHIFT" : "SHIFT").equals(mode);
    }

    static JSONObject readReport(Path path) throws Exception {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw new IOException("缺少拍摄清单");
        long size = Files.size(path);
        if (size <= 0 || size > 1024 * 1024) throw new IOException("拍摄清单大小异常");
        byte[] bytes = new byte[(int) size];
        try (DataInputStream stream = new DataInputStream(Files.newInputStream(path, NOFOLLOW_LINKS))) {
            stream.readFully(bytes);
            if (stream.read() >= 0) throw new IOException("拍摄清单已变更，请刷新");
        }
        return new JSONObject(new String(bytes, StandardCharsets.UTF_8));
    }

    private static boolean published(JSONObject report) {
        return "published".equals(report.optString("fusionState")) ||
                "published".equals(report.optString("stage")) || !report.optString("galleryUri").isEmpty();
    }

    /** Check availability on the history I/O thread. The worker validates the actual files again. */
    static String retryAction(Path dir, JSONObject j) throws Exception {
        String id = dir.getFileName().toString();
        if (!id.equals(j.optString("id")) || published(j) || !eligible(j) || FusionService.active(id)) return "";
        boolean portable = RawHistory.PORTABLE_DIR.matcher(id).matches();
        if (portable ? !RawHistory.marked(dir) : !RawHistory.SHIFT.matcher(id).matches()) return "";
        Path output = dir.resolve(id + "_Linear.dng");
        if (Files.exists(output, NOFOLLOW_LINKS)) {
            int scale = j.getInt("saved") == 3 ? 1 : 2;
            int baseline = j.getInt("saved") == ShiftBracket.HDR ? j.getInt("bracketStops") + 2 : 3;
            if (!HistoryDng.matchesLinear(output, scale * j.getInt(portable ? "width" : "rawWidth"),
                    scale * j.getInt(portable ? "height" : "rawHeight"),
                    j.getInt(portable ? "exifOrientation" : "orientationExif"), baseline, j.getInt("saved")))
                throw new IOException("同名的合成 DNG 与清单不符，未覆盖");
            return "补存 JPEG";
        }
        if (j.has("linearDng")) throw new IOException("合成 DNG 已移走，不重复生成");
        int saved = j.getInt("saved");
        if (portable) {
            FusionInputs.verifySources(dir, j, saved);
            return j.has("fusionInputs") ? "重新合成" : "重新合成 · 旧组使用 DNG 近似色彩";
        }
        JSONArray frames = j.getJSONArray("frames");
        for (int i = 0; i < saved; i++) {
            if (frames.getJSONObject(i).optJSONArray("levels") == null)
                throw new IOException("旧组缺少逐帧校准参数");
            if (!HistoryDng.original(dir.resolve(FusionInputs.shiftName(i)), id))
                throw new IOException("专用原片缺失或已变更");
        }
        return "重新合成";
    }

    static String stateLabel(JSONObject report) {
        String id = report.optString("id");
        String active = FusionService.status(id);
        if (!active.isEmpty()) return active;
        switch (report.optString("fusionState")) {
            case "queued":
            case "running": return "后台任务已中断，可重试";
            case "paused": return "等待重试 · " + report.optString("fusionIssue");
            case "failed": return "合成失败 · " + report.optString("fusionIssue");
            case "dng_saved":
                String reason = report.optString("fusionIssue");
                return "合成 DNG 已保存，JPEG 待补存" + (reason.isEmpty() ? "" : " · " + reason);
            case "published": return "合成 DNG 和 JPEG 已保存";
            default: return "";
        }
    }

    FusionJob(Context app, FusionService.Work work, Consumer<String> progress) throws Exception {
        this.app = app;
        this.work = work;
        this.progress = progress;
        id = work.id;
        portable = RawHistory.PORTABLE_DIR.matcher(id).matches();
        if (!portable && !RawHistory.SHIFT.matcher(id).matches()) throw new IOException("拍摄组名称异常");
        dir = new File(Take.root(app), id);
        if (!Files.isDirectory(dir.getParentFile().toPath(), NOFOLLOW_LINKS) ||
                !Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS) || portable && !RawHistory.marked(dir.toPath()))
            throw new IOException("拍摄目录不存在或无标记");
        manifest = portable ? "capture.json" : "shift.json";
        Path path = dir.toPath().resolve(manifest);
        report = readReport(path);
        if (!id.equals(report.getString("id")) || !eligible(report)) throw new IOException("原片或逐帧参数不完整");
        width = report.getInt(portable ? "width" : "rawWidth");
        height = report.getInt(portable ? "height" : "rawHeight");
        orientation = report.getInt(portable ? "exifOrientation" : "orientationExif");
        cfa = report.getInt("cfa");
        target = report.getInt("saved");
        stops = target == ShiftBracket.HDR ? report.getInt("bracketStops") : 1;
        wall = report.optLong("createdAtMs", path.toFile().lastModified());
        if (!report.has("createdAtMs")) report.put("createdAtMs", wall);
        boolean validOrientation = orientation == 1 || orientation == 3 || orientation == 6 || orientation == 8;
        if (!validOrientation || cfa < 0 || cfa > 3 || stops < 1 || stops > 3 ||
                width < 32 || height < 32 || width > 32767 || height > 32767 ||
                ((width | height) & 1) != 0 || (long) width * height > 26_000_000 ||
                !portable && (width != CinemaDng.W || height != CinemaDng.H) ||
                target != 3 && !PortableShift.fits(width, height, target, android.os.Process.is64Bit()))
            throw new IOException("参数、尺寸或进程内存不符合要求");
    }

    void progress(String text) { progress.accept(text); }

    boolean cancelled() { return work.cancelled(); }

    void check() throws IOException {
        work.check(app, dir);
    }

    private void checkpoint(String state, String issue) throws Exception {
        report.put("fusionState", state).put("fusionIssue", issue);
        if (portable) {
            report.put("schemaVersion", "1.0.0").put("coreVersion", CORE_VERSION).put("platform", "android");
            // Capture completion describes the originals, not the subsequent job.
            if ("capturing".equals(report.optString("stage"))) report.put("stage", "finished");
        } else {
            report.put("stage", "published".equals(state) ? "published" :
                    report.has("linearDng") ? "dng_saved" : "captured");
        }
        MovieTake.json(dir, manifest, report);
    }

    void checkpointDng() throws Exception {
        if (portable) report.put(target == 3 ? "hdrComplete" : "shiftComplete", true);
        checkpoint("dng_saved", "");
    }

    void publish(byte[] nv21, int w, int h) throws Exception {
        check();
        Uri uri = FusionGallery.find(this, w, h);
        if (uri == null) uri = FusionGallery.publish(this, nv21, w, h);
        report.put("galleryUri", uri.toString()).put("jpegWidth", w).put("jpegHeight", h);
    }

    private String resumeOutput(File linear) throws Exception {
        int scale = target == 3 ? 1 : 2;
        int w = width * scale, h = height * scale;
        if (!HistoryDng.matchesLinear(linear.toPath(), w, h, orientation, stops + 2, target))
            throw new IOException("同名文件与合成 DNG 参数不符，未覆盖");
        report.put("linearDng", linear.getName()).put("linearDngBytes", linear.length())
                .put("outputWidth", w).put("outputHeight", h);
        checkpointDng();
        int step = scale == 1 ? PortableHdrMerge.Preview.sampleStep(w, h) : 1;
        int jpegWidth = (w / step) & ~1, jpegHeight = (h / step) & ~1;
        Uri existing = FusionGallery.find(this, jpegWidth, jpegHeight);
        if (existing != null) {
            report.put("galleryUri", existing.toString()).put("jpegWidth", jpegWidth).put("jpegHeight", jpegHeight);
            return "已核对现有成片";
        }
        progress("从合成 DNG 补存 JPEG");
        Runtime runtime = Runtime.getRuntime();
        long spare = runtime.maxMemory() - runtime.totalMemory() + runtime.freeMemory();
        PortableHdrMerge.Preview preview = scale == 2 ?
                PortableHdrMerge.Preview.shift(width, height, stops + 2, spare) :
                new PortableHdrMerge.Preview(width, height);
        if (preview == null) throw new IOException("内存不足，请稍后补存 JPEG");
        if (!portable) preview.dedicatedTone(stops + 2, target == ShiftBracket.HDR);
        try (FileChannel in = FileChannel.open(linear.toPath(), StandardOpenOption.READ, NOFOLLOW_LINKS)) {
            in.position(ShiftDng.HEADER);
            ByteBuffer block = ByteBuffer.allocate(6 * w * 16).order(ByteOrder.LITTLE_ENDIAN);
            short[] pixels = new short[3 * w * 16];
            for (int y = 0; y < h; y += 16) {
                check();
                int rows = Math.min(16, h - y);
                block.clear().limit(6 * w * rows);
                while (block.hasRemaining()) if (in.read(block) <= 0) throw new IOException("DNG 读取中断");
                block.flip();
                block.asShortBuffer().get(pixels, 0, 3 * w * rows);
                preview.add(y, rows, pixels);
            }
        }
        if (preview.failure != null || scale == 2 && !preview.complete()) throw new IOException("JPEG 条带不完整");
        check();
        Uri uri = FusionGallery.publish(this, preview.nv21, preview.width, preview.height);
        report.put("galleryUri", uri.toString()).put("jpegWidth", preview.width).put("jpegHeight", preview.height);
        return "已补存相册 JPEG";
    }

    String run() throws Exception {
        if (published(report)) return "该组已完成，不重复发布";
        File linear = new File(dir, id + "_Linear.dng");
        long started = SystemClock.elapsedRealtime();
        try {
            report.put("fusionAttempt", report.optInt("fusionAttempt") + 1);
            report.put("fusionQueueMs", started - work.submittedMs);
            report.remove("fusionElapsedMs");
            checkpoint("running", "");
            check();
            String result;
            if (Files.exists(linear.toPath(), NOFOLLOW_LINKS)) {
                result = resumeOutput(linear);
            } else {
                if (report.has("linearDng") || report.has("galleryUri"))
                    throw new IOException("原成片已移走，不自动替代或重复发布");
                long required = (target == 3 ? 6L : 24L) * width * height + ShiftDng.HEADER + (256L << 20);
                if (dir.getUsableSpace() < required) throw new FusionService.Paused("可用空间不足");
                progress("读取 " + target + " 张原片");
                if (portable) {
                    try (PortableHdr input = new PortableHdr(this)) {
                        result = target == 3 ? input.finish(report) : new PortableShift(input, stops).finish(report);
                    }
                } else {
                    ShiftFusion.run(this);
                    int accepted = report.optInt("registeredIncludingRef");
                    if (accepted == 1) result = "仅参考帧，未获得多帧细节 · 原片已保留";
                    else if (target == ShiftBracket.HDR && !report.optBoolean("threeExposuresRegistered"))
                        result = "三档配准不全 · 已保存可用结果，点「成片」查看";
                    else result = accepted + "/" + target + " 张通过配准 · 已保存合成 DNG 与相册 JPEG";
                }
            }
            if (portable && report.optBoolean("legacyDngCalibration") && !report.optString("issue").isEmpty())
                report.put("legacyIssue", report.remove("issue"));
            report.remove("shiftPreviewError");
            report.remove("hdrPreviewError");
            recordDuration(started);
            checkpoint("published", "");
            FusionGallery.forget(this);
            return result;
        } catch (Exception | LinkageError | OutOfMemoryError failure) {
            boolean paused = failure instanceof FusionService.Paused || failure instanceof OutOfMemoryError || cancelled();
            String message = failure instanceof OutOfMemoryError ? "可用内存不足" : PortableCamera.why(failure);
            boolean saved = report.has("linearDng") && Files.isRegularFile(linear.toPath(), NOFOLLOW_LINKS);
            if (saved && portable) report.put(target == 3 ? "hdrPreviewError" : "shiftPreviewError", message);
            String state = saved ? "dng_saved" : paused ? "paused" : "failed";
            recordDuration(started);
            checkpoint(state, message);
            String advice = failure instanceof PortableShiftAlign.Rejected
                    ? ((PortableShiftAlign.Rejected) failure).advice : message;
            return (saved ? "DNG 已保留 · " : "原片已保留 · ") + advice;
        } finally {
            if (!portable) ShiftShot.updateSummary(app, dir, report);
        }
    }

    private void recordDuration(long started) throws Exception {
        long now = SystemClock.elapsedRealtime();
        report.put("fusionElapsedMs", now - started);
        if (!portable && work.captureEndedMs > 0)
            report.put("elapsedAfterCaptureMs", now - work.captureEndedMs);
    }
}
