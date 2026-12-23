package lab.x200s.probe;

import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.SystemClock;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.util.concurrent.TimeoutException;

/** Decode one in-memory keyframe, returning only sparse luminance statistics. */
final class PairDecoder {
    private PairDecoder() {}

    static JSONObject inspect(MediaFormat format, byte[] data, long ptsUs) {
        MediaCodec decoder = null;
        boolean started = false;
        try {
            if (format == null || data == null || data.length == 0)
                throw new IllegalArgumentException("缺少关键帧或输出格式");
            String mime = format.getString(MediaFormat.KEY_MIME);
            MediaFormat input = MediaFormat.createVideoFormat(mime,
                    format.getInteger(MediaFormat.KEY_WIDTH), format.getInteger(MediaFormat.KEY_HEIGHT));
            for (int i = 0; i <= 2; i++) {
                String key = "csd-" + i;
                if (!format.containsKey(key)) continue;
                ByteBuffer csd = format.getByteBuffer(key);
                if (csd != null) input.setByteBuffer(key, csd.duplicate());
            }
            input.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            input.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, data.length);
            decoder = MediaCodec.createDecoderByType(mime);
            decoder.configure(input, null, null, 0);
            decoder.start();
            started = true;
            long end = SystemClock.elapsedRealtime() + 1000;
            int in;
            do {
                if (Thread.currentThread().isInterrupted() || SystemClock.elapsedRealtime() >= end)
                    throw new TimeoutException("等待解码输入超时");
                in = decoder.dequeueInputBuffer(10_000);
            } while (in < 0);
            ByteBuffer bytes = decoder.getInputBuffer(in);
            if (bytes == null || bytes.capacity() < data.length)
                throw new IllegalStateException("关键帧超过解码缓冲区");
            bytes.clear();
            bytes.put(data);
            decoder.queueInputBuffer(in, 0, data.length, ptsUs,
                    MediaCodec.BUFFER_FLAG_KEY_FRAME | MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (SystemClock.elapsedRealtime() < end && !Thread.currentThread().isInterrupted()) {
                int index = decoder.dequeueOutputBuffer(info, 10_000);
                if (index < 0) continue;
                try {
                    if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        try (Image image = decoder.getOutputImage(index)) {
                            if (image == null) throw new IllegalStateException("解码器无法读取输出图像");
                            return sample(image);
                        }
                    }
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0)
                        throw new IllegalStateException("未解码出有效图像");
                } finally {
                    decoder.releaseOutputBuffer(index, false);
                }
            }
            throw new TimeoutException("解码关键帧超时或取消");
        } catch (Exception | LinkageError e) {
            JSONObject error = new JSONObject();
            try { error.put("usable", false).put("error", e.toString()); }
            catch (JSONException ignored) {}
            return error;
        } finally {
            if (decoder != null) {
                if (started) try { decoder.stop(); } catch (RuntimeException ignored) {}
                try { decoder.release(); } catch (RuntimeException ignored) {}
            }
        }
    }

    private static JSONObject sample(Image image) throws JSONException {
        Rect crop = image.getCropRect();
        Image.Plane y = image.getPlanes()[0];
        ByteBuffer data = y.getBuffer();
        int base = data.position(), stride = y.getRowStride(), step = y.getPixelStride();
        int dx = Math.max(1, crop.width() / 160), dy = Math.max(1, crop.height() / 120);
        long sum = 0, sumSq = 0;
        int min = 255, max = 0, n = 0;
        int[] histogram = new int[256];
        int at235 = 0, at250 = 0;
        for (int row = crop.top + dy / 2; row < crop.bottom; row += dy) {
            int offset = base + row * stride;
            for (int col = crop.left + dx / 2; col < crop.right; col += dx) {
                int value = data.get(offset + col * step) & 255;
                min = Math.min(min, value);
                max = Math.max(max, value);
                sum += value;
                sumSq += value * value;
                histogram[value]++;
                if (value >= 235) at235++;
                if (value >= 250) at250++;
                n++;
            }
        }
        if (n == 0) throw new IllegalStateException("解码图像无有效采样点");
        double mean = (double) sum / n;
        double std = Math.sqrt(Math.max(0, (double) sumSq / n - mean * mean));
        boolean usable = max - min >= 8 && std >= 1.0;
        return new JSONObject().put("width", crop.width()).put("height", crop.height())
                .put("meanY", mean).put("stdY", std).put("minY", min).put("maxY", max)
                .put("p50Y", percentile(histogram, n, 500))
                .put("p90Y", percentile(histogram, n, 900))
                .put("p99Y", percentile(histogram, n, 990))
                .put("p999Y", percentile(histogram, n, 999))
                .put("at235Fraction", (double) at235 / n).put("at250Fraction", (double) at250 / n)
                .put("samples", n).put("suspectedBlank", !usable).put("usable", usable);
    }

    private static int percentile(int[] counts, int samples, int perThousand) {
        long rank = ((long) samples * perThousand + 999) / 1000;
        for (int value = 0; value < counts.length; ++value) {
            rank -= counts[value];
            if (rank <= 0) return value;
        }
        return 255;
    }
}
