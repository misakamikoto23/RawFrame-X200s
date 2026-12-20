package lab.x200s.probe;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Bundle;
import android.view.Surface;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;

/** One hardware Surface encoder. All methods are called on the same worker thread. */
final class PairEncoder implements AutoCloseable {
    private final int width, height, requestedFps;
    private final String mime;
    private final MediaCodec.BufferInfo buffer = new MediaCodec.BufferInfo();
    private final List<Long> pts = new ArrayList<>();
    private String encoder;
    private MediaCodec codec;
    private Surface input;
    private MediaFormat format;
    private int keyframes, bitrate;
    private boolean started;
    private byte[] lastKey;
    private long lastKeyPts;
    private long byteCount;

    PairEncoder(int w, int h, int fps, String mime) throws IOException {
        if (w < 1 || h < 1 || fps < 1 || (!MediaFormat.MIMETYPE_VIDEO_AVC.equals(mime)
                && !MediaFormat.MIMETYPE_VIDEO_HEVC.equals(mime)))
            throw new IllegalArgumentException("编码参数无效");
        width = w;
        height = h;
        requestedFps = fps;
        this.mime = mime;
        Exception last = null;
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            try {
                if (!info.isEncoder() || !hardwareCandidate(info)
                        || !Arrays.asList(info.getSupportedTypes()).contains(mime)) continue;
                MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(mime);
                boolean surfaceInput = false;
                for (int color : caps.colorFormats)
                    surfaceInput |= color == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface;
                MediaCodecInfo.VideoCapabilities video = caps.getVideoCapabilities();
                if (!surfaceInput || video == null || !video.areSizeAndRateSupported(w, h, fps)) continue;
                bitrate = video.getBitrateRange().clamp((int) Math.min(48_000_000,
                        Math.max(1_000_000, (double) w * h * fps * .11)));
                MediaFormat config = MediaFormat.createVideoFormat(mime, w, h);
                config.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                config.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
                config.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
                config.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
                encoder = info.getName();
                codec = MediaCodec.createByCodecName(encoder);
                codec.configure(config, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                input = codec.createInputSurface();
                codec.start();
                started = true;
                return;
            } catch (IOException | RuntimeException e) {
                last = e;
            } finally {
                if (!started) close();
            }
        }
        if (last != null) throw new IOException("硬件编码器启动失败 " + mime + "：" + last, last);
        throw new UnsupportedOperationException("无匹配的硬件 Surface 编码器 " + mime + " " + w + "×" + h + "@" + fps);
    }

    private static boolean hardwareCandidate(MediaCodecInfo info) {
        if (Build.VERSION.SDK_INT >= 29) return info.isHardwareAccelerated() && !info.isAlias();
        // Before Android 10 there is no authoritative acceleration flag.
        String name = info.getName().toLowerCase(Locale.ROOT);
        return (name.startsWith("omx.") || name.startsWith("c2."))
                && !name.startsWith("omx.google.") && !name.startsWith("c2.android.")
                && !name.startsWith("c2.google.") && !name.contains(".sw.")
                && !name.startsWith("omx.sec.sw.") && !name.contains("software");
    }

    Surface surface() { return input; }
    int count() { return pts.size(); }

    void requestKey() {
        if (!started) throw new IllegalStateException("编码器已关闭");
        Bundle parameters = new Bundle();
        parameters.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
        codec.setParameters(parameters);
    }

    long[] timestamps() {
        long[] copy = new long[pts.size()];
        for (int i = 0; i < copy.length; ++i) copy[i] = pts.get(i);
        return copy;
    }

    /** Bounded, non-blocking polling keeps the other camera's encoder from starving. */
    int drain() {
        if (!started) throw new IllegalStateException("编码器已关闭");
        int before = pts.size();
        for (int i = 0; i < 6; ++i) {
            int index = codec.dequeueOutputBuffer(buffer, 0);
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) break;
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) format = codec.getOutputFormat();
            if (index < 0) continue;
            try {
                if (buffer.size > 0 && (buffer.flags & (MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                        | MediaCodec.BUFFER_FLAG_PARTIAL_FRAME)) == 0) {
                    if (format == null) format = codec.getOutputFormat();
                    pts.add(buffer.presentationTimeUs);
                    byteCount+=buffer.size;
                    if ((buffer.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) {
                        keyframes++;
                        if (lastKey != null) Arrays.fill(lastKey, (byte) 0);
                        lastKey = null;
                        ByteBuffer src=codec.getOutputBuffer(index);
                        if(src!=null && src.remaining()>0 && src.remaining()<8_000_000){
                            lastKey=new byte[src.remaining()];
                            src.get(lastKey);
                            lastKeyPts=buffer.presentationTimeUs;
                        }
                    }
                }
                if ((buffer.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
            } finally {
                codec.releaseOutputBuffer(index, false);
            }
        }
        return pts.size() - before;
    }

    JSONObject inspect() throws JSONException {
        return takeShot().inspect();
    }

    Shot takeShot() {
        Shot shot = new Shot(format, lastKey, lastKeyPts);
        lastKey = null;
        lastKeyPts = 0;
        return shot;
    }

    /** Takes ownership of one keyframe without retaining its encoder or Surface. */
    static final class Shot {
        private final MediaFormat format;
        private final long ptsUs;
        private byte[] key;

        private Shot(MediaFormat format, byte[] key, long ptsUs) {
            this.format = format;
            this.key = key;
            this.ptsUs = ptsUs;
        }

        JSONObject inspect() throws JSONException {
            try {
                if (key == null || format == null)
                    return new JSONObject().put("usable", false).put("error", "缺少关键帧或输出格式");
                return PairDecoder.inspect(format, key, ptsUs)
                        .put("keySizeBytes", key.length).put("keyPtsUs", ptsUs);
            } finally {
                if (key != null) Arrays.fill(key, (byte) 0);
                key = null;
            }
        }
    }

    JSONObject report() throws JSONException {
        TreeSet<Long> sorted = new TreeSet<>(pts);
        long span = sorted.size() < 2 ? 0 : sorted.last() - sorted.first();
        double fps = span > 0 ? (sorted.size() - 1) * 1e6 / span : 0;
        long maxGap = 0;
        Long prev = null;
        for (long value : sorted) {
            if (prev != null) maxGap = Math.max(maxGap, value - prev);
            prev = value;
        }
        int reversals = 0;
        for (int i = 1; i < pts.size(); i++) if (pts.get(i) < pts.get(i - 1)) reversals++;
        boolean confirmed = format != null && format.containsKey(MediaFormat.KEY_WIDTH)
                && format.containsKey(MediaFormat.KEY_HEIGHT)
                && format.getInteger(MediaFormat.KEY_WIDTH) == width
                && format.getInteger(MediaFormat.KEY_HEIGHT) == height;
        JSONArray warnings = new JSONArray();
        if (!confirmed) warnings.put("未确认编码输出尺寸");
        if (keyframes == 0) warnings.put("未观察到关键帧");
        if (span <= 0) warnings.put("时间戳不足，无法估算帧率");
        else if (Math.abs(fps - requestedFps) > requestedFps * .04) warnings.put("实测帧率偏离目标超过 4%");
        if (maxGap > 1.65e6 / requestedFps) warnings.put("编码帧间隔出现跳变");
        if (pts.size() != sorted.size()) warnings.put("时间戳重复");
        if (reversals > 0) warnings.put("输出顺序与显示顺序不同，帧率按排序去重的 PTS 计算");
        if (Build.VERSION.SDK_INT < 29) warnings.put("硬件加速仅按编码器名称推断");
        return new JSONObject().put("encodedFrames", count()).put("measuredFps", fps)
                .put("encodedBytes",byteCount)
                .put("presentationTimeUs", new JSONArray(pts)).put("encoder", encoder)
                .put("mime", mime).put("width", width).put("height", height)
                .put("requestedFps", requestedFps).put("requestedBitrateBps", bitrate)
                .put("confirmedSize", confirmed).put("keyframes", keyframes)
                .put("format", format == null ? JSONObject.NULL : format.toString())
                .put("maxGapUs", maxGap).put("spanUs", span).put("ptsReversals", reversals)
                .put("duplicatePts", pts.size() - sorted.size()).put("warnings", warnings);
    }

    @Override public void close() {
        if (codec != null) {
            if (started) try { codec.stop(); } catch (RuntimeException ignored) {}
            try { codec.release(); } catch (RuntimeException ignored) {}
            codec = null;
        }
        started = false;
        if (input != null) {
            try { input.release(); } catch (RuntimeException ignored) {}
            input = null;
        }
    }
}
