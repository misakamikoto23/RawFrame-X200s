package lab.x200s.duet;

import android.graphics.Bitmap;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;

/** Post-mux inspection. Decodes only a single small sync-frame thumbnail, never saves it. */
final class TakeCheck {
    private TakeCheck() {}

    static JSONObject inspect(File file) {
        JSONObject out = new JSONObject();
        JSONArray errors = new JSONArray(), warnings = new JSONArray();
        try {
            out.put("valid", false).put("texture", false).put("frames", 0)
                    .put("firstUs", -1L).put("lastUs", -1L).put("maxGapUs", 0L)
                    .put("width", 0).put("height", 0).put("rotation", 0).put("mime", "")
                    .put("errors", errors).put("warnings", warnings);
            // The local Android MP4 muxer writes the ISO BMFF file type box first.
            try (RandomAccessFile header = new RandomAccessFile(file, "r")) {
                header.seek(4);
                if (header.readInt() != 0x66747970) throw new IOException("未找到 MP4 文件类型标识");
            }

            long targetUs;
            MediaExtractor ex = new MediaExtractor();
            try {
                ex.setDataSource(file.getAbsolutePath());
                int track = -1;
                for (int i = 0; i < ex.getTrackCount(); i++) {
                    String mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                    if (mime != null && mime.startsWith("video/")) {
                        track = i;
                        if (MediaFormat.MIMETYPE_VIDEO_HEVC.equals(mime)) break;
                    }
                }
                if (track < 0) throw new IOException("缺少视频轨道");
                MediaFormat format = ex.getTrackFormat(track);
                String mime = format.getString(MediaFormat.KEY_MIME);
                int w = format.getInteger(MediaFormat.KEY_WIDTH, 0);
                int h = format.getInteger(MediaFormat.KEY_HEIGHT, 0);
                out.put("width", w).put("height", h).put("mime", mime)
                        .put("rotation", format.getInteger(MediaFormat.KEY_ROTATION, 0));
                if (!MediaFormat.MIMETYPE_VIDEO_HEVC.equals(mime)) errors.put("编码不是 HEVC");
                int longer = Math.max(w, h);
                if (Math.min(w, h) != 2160 || (longer != 3840 && longer != 4096))
                    errors.put("视频分辨率未达到预期的 4K 规格");
                double fps = format.getNumber(MediaFormat.KEY_FRAME_RATE, 0).doubleValue();
                if (!Double.isFinite(fps) || fps <= 0) fps = 30.0;
                Timing pts = new Timing(Math.max(1L, Math.round(1500000.0 / fps)));
                int sync = 0, empty = 0;
                ex.selectTrack(track);
                while (ex.getSampleTrackIndex() == track) {
                    long timeUs = ex.getSampleTime();
                    if (ex.getSampleSize() <= 0) empty++;
                    if ((ex.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0) sync++;
                    pts.add(timeUs);
                    if (!ex.advance()) break;
                }
                pts.finish();
                out.put("frames", pts.frames).put("firstUs", pts.first).put("lastUs", pts.last)
                        .put("syncFrames", sync).put("emptySamples", empty)
                        .put("maxGapUs", pts.maxGap).put("gapThresholdUs", pts.threshold)
                        .put("gapCount", pts.gaps).put("nonIncreasingPts", pts.bad)
                        .put("measuredFps", pts.last > pts.first
                                ? (pts.frames - 1) * 1e6 / (pts.last - pts.first) : 0.0);
                if (pts.frames == 0) throw new IOException("视频轨道为空");
                if (pts.first < 0 || pts.bad != 0 || (pts.frames > 1 && pts.last <= pts.first))
                    errors.put("视频时间戳异常");
                if (empty != 0) errors.put("存在空的视频样本");
                if (pts.gaps > 0) warnings.put("帧间隔超过标称周期的 1.5 倍");
                long middle = pts.first + (pts.last - pts.first) / 2;
                ex.seekTo(middle, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
                targetUs = ex.getSampleTime();
                boolean key = sync > 0 && ex.getSampleTrackIndex() == track
                        && targetUs >= pts.first && targetUs <= pts.last
                        && (ex.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0;
                out.put("seekUs", targetUs).put("seekSync", key);
                if (!key) throw new IOException("无法定位中段附近的关键帧");
            } finally {
                ex.release();
            }
            out.put("valid", errors.length() == 0);
            // Low texture may be a dark or featureless scene. Do not invalidate a sound container.
            try (MediaMetadataRetriever retriever = new MediaMetadataRetriever()) {
                retriever.setDataSource(file.getAbsolutePath());
                Bitmap thumb = retriever.getScaledFrameAtTime(targetUs,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 192, 192);
                if (thumb == null) throw new IOException("无法解码关键帧缩略图");
                try {
                    if (!measure(thumb, out)) warnings.put("抽检画面对比度过低，可能是空白帧或低纹理场景");
                } finally {
                    thumb.recycle();
                }
            } catch (Exception e) {
                String problem = describe(e);
                out.put("textureError", problem);
                warnings.put(problem);
            }
        } catch (Exception e) {
            errors.put(describe(e));
        }
        if (errors.length() > 0) {
            try { out.put("valid", false).put("error", errors.optString(0)); }
            catch (JSONException ignored) { /* literal boolean and string only */ }
        }
        return out;
    }

    // A small sorted window handles HEVC B frames delivered in decode order.
    private static final class Timing {
        private final long[] pending = new long[32];
        private int size;
        final long threshold;
        long first = -1, last = -1, maxGap;
        int frames, gaps, bad;

        Timing(long threshold) { this.threshold = threshold; }

        void add(long t) {
            int i = size++;
            while (i > 0 && pending[i - 1] > t) {
                pending[i] = pending[i - 1];
                i--;
            }
            pending[i] = t;
            if (size == pending.length) emit();
        }

        private void emit() {
            long t = pending[0];
            System.arraycopy(pending, 1, pending, 0, --size);
            if (frames++ == 0) first = t;
            else {
                long gap = t - last;
                if (gap <= 0) bad++;
                if (gap > threshold) gaps++;
                maxGap = Math.max(maxGap, gap);
            }
            last = t;
        }

        void finish() { while (size > 0) emit(); }
    }

    private static boolean measure(Bitmap b, JSONObject out) throws JSONException {
        int w = b.getWidth(), h = b.getHeight(), min = 255, max = 0;
        int[] row = new int[w];
        long sum = 0, squares = 0;
        for (int j = 0; j < h; j++) {
            b.getPixels(row, 0, w, 0, j, w, 1);
            for (int c : row) {
                int y = (54 * ((c >>> 16) & 255) + 183 * ((c >>> 8) & 255)
                        + 19 * (c & 255) + 128) >> 8;
                sum += y;
                squares += y * y;
                min = Math.min(min, y);
                max = Math.max(max, y);
            }
        }
        double n = (double) w * h, mean = sum / n;
        double std = Math.sqrt(Math.max(0, squares / n - mean * mean));
        boolean textured = max - min >= 8 && std >= 1.0;
        out.put("minY", min).put("maxY", max).put("meanY", mean)
                .put("stdY", std).put("texture", textured);
        return textured;
    }

    private static String describe(Exception e) {
        return e.getClass().getSimpleName() + (e.getMessage() == null ? "" : " " + e.getMessage());
    }
}
