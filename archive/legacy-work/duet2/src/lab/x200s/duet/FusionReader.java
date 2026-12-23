package lab.x200s.duet;

import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.view.Surface;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.concurrent.TimeoutException;

/** One Track MP4 -> one caller-owned OES texture. Construct, advance and close on the GL thread. */
final class FusionReader implements AutoCloseable {
    long ptsUs = -1;
    final float[] matrix = new float[16];
    final int width, height;

    private final String name;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    // Track disables B frames and writes strictly increasing presentation timestamps.
    private final ArrayDeque<Long> pending = new ArrayDeque<>();
    private final Object signal = new Object();
    private MediaExtractor extractor;
    private MediaCodec decoder;
    private SurfaceTexture texture;
    private Surface surface;
    private HandlerThread callbacks;
    private boolean started, inputEos, outputEos;
    private volatile boolean closed;
    private int available, rendered;
    private long lastQueued = -1;

    FusionReader(File file, int oesTextureId) throws Exception {
        name = file.getName();
        if (oesTextureId == 0) throw new IllegalArgumentException("OES 纹理未创建");
        try {
            extractor = new MediaExtractor();
            extractor.setDataSource(file.getAbsolutePath());
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); ++i) {
                MediaFormat candidate = extractor.getTrackFormat(i);
                if (MediaFormat.MIMETYPE_VIDEO_HEVC.equals(candidate.getString(MediaFormat.KEY_MIME))) {
                    extractor.selectTrack(i);
                    format = candidate;
                    break;
                }
            }
            if (format == null) throw new IOException("没有 HEVC 视频轨道");
            width = format.getInteger(MediaFormat.KEY_WIDTH);
            height = format.getInteger(MediaFormat.KEY_HEIGHT);
            if (width <= 0 || height <= 0) throw new IOException("无效的视频尺寸");
            format.setInteger(MediaFormat.KEY_ROTATION, 0);
            format.setInteger(MediaFormat.KEY_ALLOW_FRAME_DROP, 0);

            callbacks = new HandlerThread("Duet-FrameAvailable-" + oesTextureId);
            callbacks.start();
            texture = new SurfaceTexture(oesTextureId);
            texture.setDefaultBufferSize(width, height);
            texture.setOnFrameAvailableListener(ignored -> {
                synchronized (signal) {
                    if (!closed) {
                        available++;
                        signal.notifyAll();
                    }
                }
            }, new Handler(callbacks.getLooper()));
            surface = new Surface(texture);
            decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC);
            decoder.configure(format, surface, null, 0);
            decoder.start();
            started = true;
        } catch (Exception e) {
            close();
            throw new IOException(name + " 初始化 HEVC 解码失败：" + e, e);
        } catch (Error e) {
            close();
            throw e;
        }
    }

    /** On true the texture, transform and ptsUs all refer to the same decoded frame. */
    boolean next() throws Exception {
        if (closed) throw new IllegalStateException(name + " 解码器已关闭");
        if (outputEos) return false;
        try {
            long timeout = SystemClock.elapsedRealtime() + 6000;
            while (SystemClock.elapsedRealtime() < timeout) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                for (int i = 0; i < 4 && !inputEos; i++) {
                    int index = decoder.dequeueInputBuffer(0);
                    if (index < 0) break;
                    feed(index);
                }
                int index = decoder.dequeueOutputBuffer(info, 10_000);
                if (index < 0) continue;
                boolean last = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                boolean picture = info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0;
                long outputPts = info.presentationTimeUs;
                if (picture && (pending.isEmpty() || outputPts <= ptsUs
                        || Math.abs(pending.peekFirst() - outputPts) > 1)) {
                    decoder.releaseOutputBuffer(index, false);
                    throw new IOException("解码丢帧或时间戳错序，预期 " + pending.peekFirst()
                            + " μs，收到 " + outputPts + " μs");
                }
                // Never queue another rendered picture until updateTexImage has consumed this one.
                decoder.releaseOutputBuffer(index, picture);
                if (picture) {
                    latch();
                    pending.removeFirst();
                    ptsUs = outputPts;
                    rendered++;
                }
                if (last) {
                    if (!pending.isEmpty() || !inputEos || rendered == 0)
                        throw new IOException("解码提前结束，尚余 " + pending.size() + " 帧");
                    outputEos = true;
                }
                if (picture || last) return picture;
            }
            throw new TimeoutException("6 秒内无有效解码帧，待输出 " + pending.size() + " 帧");
        } catch (InterruptedException e) {
            close();
            Thread.currentThread().interrupt();
            throw e;
        } catch (Exception e) {
            close();
            throw new IOException(name + " 第 " + (rendered + 1) + " 帧：" + e, e);
        }
    }

    private void feed(int index) throws IOException {
        long time = extractor.getSampleTime();
        if (time < 0) {
            decoder.queueInputBuffer(index, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            inputEos = true;
            return;
        }
        if (time <= lastQueued) throw new IOException("MP4 时间戳未递增：" + time);
        ByteBuffer data = decoder.getInputBuffer(index);
        if (data == null) throw new IOException("无可用解码输入缓冲区");
        data.clear();
        long expected = extractor.getSampleSize();
        if (expected <= 0 || expected > data.remaining())
            throw new IOException("MP4 样本大小异常：" + expected + "，容量 " + data.remaining());
        int size = extractor.readSampleData(data, 0);
        if (size != expected) throw new IOException("MP4 样本读取不完整");
        int flags = (extractor.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
        decoder.queueInputBuffer(index, 0, size, time, flags);
        pending.addLast(time);
        lastQueued = time;
        extractor.advance();
    }

    private void latch() throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 2500;
        synchronized (signal) {
            while (available == 0 && !closed) {
                long remaining = deadline - SystemClock.elapsedRealtime();
                if (remaining <= 0) throw new TimeoutException("等待 SurfaceTexture 帧通知超时");
                signal.wait(remaining);
            }
            if (closed) throw new IOException("解码器已关闭");
            if (available != 1) throw new IOException("纹理缓存积累了 " + available + " 帧");
            available = 0;
        }
        texture.updateTexImage();
        texture.getTransformMatrix(matrix);
    }

    @Override public void close() {
        synchronized (signal) {
            if (closed) return;
            closed = true;
            signal.notifyAll();
        }
        if (texture != null) {
            try { texture.setOnFrameAvailableListener(null); } catch (RuntimeException ignored) {}
        }
        if (decoder != null) {
            if (started) try { decoder.stop(); } catch (RuntimeException ignored) {}
            try { decoder.release(); } catch (RuntimeException ignored) {}
            decoder = null;
        }
        if (extractor != null) {
            try { extractor.release(); } catch (RuntimeException ignored) {}
            extractor = null;
        }
        if (surface != null) {
            try { surface.release(); } catch (RuntimeException ignored) {}
            surface = null;
        }
        if (texture != null) {
            try { texture.release(); } catch (RuntimeException ignored) {}
            texture = null;
        }
        if (callbacks != null) {
            callbacks.quitSafely();
            if (Thread.currentThread() != callbacks) {
                try { callbacks.join(500); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            callbacks = null;
        }
        pending.clear();
    }
}
