package lab.x200s.probe;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.view.Surface;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;

/** Single auxiliary stream. Only timestamps and scalar luma statistics survive the callback. */
final class PairYuv implements AutoCloseable {
    private final ImageReader reader;
    private final Surface surface;
    private final int width, height;
    private final int[] histogram = new int[256];
    private final ArrayList<Sample> frames = new ArrayList<>();
    private boolean closed;
    private int failures;
    private String lastError;

    private static final class Sample {
        final long stamp;
        final double mean, median, fullMean, std;
        final int min, max;
        Sample(long stamp, double mean, double median, int min, int max, double fullMean, double std) {
            this.stamp = stamp;
            this.mean = mean;
            this.median = median;
            this.min = min;
            this.max = max;
            this.fullMean = fullMean;
            this.std = std;
        }
    }

    PairYuv(int w, int h, Handler handler) {
        width = w;
        height = h;
        reader = ImageReader.newInstance(w, h, ImageFormat.YUV_420_888, 2);
        try {
            surface = reader.getSurface();
            reader.setOnImageAvailableListener(this::receive, handler);
        } catch (RuntimeException e) {
            reader.close();
            throw e;
        }
    }

    Surface surface() { return surface; }

    synchronized int count() { return frames.size(); }

    private synchronized void receive(ImageReader source) {
        if (closed) return;
        // acquireNextImage keeps both streams' frame sequences intact for timestamp matching.
        try (Image image = source.acquireNextImage()) {
            if (image == null) return;
            Rect crop = image.getCropRect();
            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer y = plane.getBuffer();
            int origin = y.position(), row = plane.getRowStride(), pixel = plane.getPixelStride();
            int left = crop.left + crop.width() / 3, right = crop.right - crop.width() / 3;
            int top = crop.top + crop.height() / 3, bottom = crop.bottom - crop.height() / 3;
            int dx = Math.max(1, (right - left + 63) / 64);
            int dy = Math.max(1, (bottom - top + 63) / 64);
            int sum = 0, samples = 0;
            Arrays.fill(histogram, 0);
            for (int j = top + dy / 2; j < bottom; j += dy) {
                int offset = origin + j * row;
                for (int i = left + dx / 2; i < right; i += dx) {
                    int luma = y.get(offset + i * pixel) & 255;
                    histogram[luma]++;
                    sum += luma;
                    samples++;
                }
            }
            if (samples == 0) throw new IllegalStateException("Empty luma crop");
            double median = (atRank((samples - 1) / 2) + atRank(samples / 2)) * 0.5;
            // Cover the full visible crop with at most 64 x 48 samples, without copying pixels.
            int stepX = Math.max(1, (crop.width() + 63) / 64);
            int stepY = Math.max(1, (crop.height() + 47) / 48);
            int min = 255, max = 0, count = 0, fullSum = 0;
            long squares = 0;
            for (int j = crop.top + stepY / 2; j < crop.bottom; j += stepY) {
                int offset = origin + j * row;
                for (int i = crop.left + stepX / 2; i < crop.right; i += stepX) {
                    int v = y.get(offset + i * pixel) & 255;
                    min = Math.min(min, v);
                    max = Math.max(max, v);
                    fullSum += v;
                    squares += v * v;
                    count++;
                }
            }
            if (count == 0) throw new IllegalStateException("Empty full-frame grid");
            double fullMean = (double) fullSum / count;
            double std = Math.sqrt(Math.max(0.0, (double) squares / count - fullMean * fullMean));
            frames.add(new Sample(image.getTimestamp(), (double) sum / samples, median,
                    min, max, fullMean, std));
        } catch (RuntimeException e) {
            failures++;
            lastError = e.getClass().getSimpleName();
        }
    }

    private int atRank(int rank) {
        for (int v = 0; v < histogram.length; v++) {
            rank -= histogram[v];
            if (rank < 0) return v;
        }
        throw new IllegalStateException("Invalid luma histogram");
    }

    JSONObject report() {
        Sample[] snapshot;
        int errors;
        String error;
        synchronized (this) {
            snapshot = frames.toArray(new Sample[frames.size()]);
            errors = failures;
            error = lastError;
        }
        try {
            JSONArray array = new JSONArray();
            boolean ordered = true;
            int usableFrames = 0;
            long previous = 0;
            for (int i = 0; i < snapshot.length; i++) {
                Sample s = snapshot[i];
                if (i > 0 && s.stamp <= previous) ordered = false;
                previous = s.stamp;
                if (s.max - s.min >= 8 && s.std >= 1.0) usableFrames++;
                array.put(new JSONObject().put("timestampNs", s.stamp)
                        .put("meanY", s.mean).put("medianY", s.median)
                        .put("minY", s.min).put("maxY", s.max)
                        .put("fullMeanY", s.fullMean).put("stdY", s.std));
            }
            int n = snapshot.length;
            double fps = n >= 2 && ordered
                    ? (n - 1) * 1e9 / (snapshot[n - 1].stamp - snapshot[0].stamp) : 0.0;
            JSONObject out = new JSONObject().put("frames", array).put("received", n)
                    .put("usableFrames", usableFrames).put("usable", usableFrames > n / 2)
                    .put("measuredFps", fps).put("timestampsIncreasing", ordered)
                    .put("width", width).put("height", height).put("readErrors", errors);
            if (error != null) out.put("lastError", error);
            return out;
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        try { reader.setOnImageAvailableListener(null, null); }
        finally { reader.close(); }
    }
}
