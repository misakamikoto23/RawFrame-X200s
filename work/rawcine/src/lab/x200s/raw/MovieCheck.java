package lab.x200s.raw;

import android.graphics.ImageFormat;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.SystemClock;
import android.system.Os;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import org.json.JSONObject;
import static android.media.MediaFormat.*;

/**
 * Checks a finalized S-Log3 movie on a worker thread. A full sample-table pass
 * and two short decoder runs produce statistics only. Decoded images never
 * leave the decoder, nor are they rendered. The FileDescriptor is borrowed.
 *
 * frames/fps and all *Us fields refer to presentation time in the MP4.
 * sampleTableValid checks structure, valid also checks the two decodes.
 * Frame drops are tracked separately by gapCount and nonIncreasing.
 */
final class MovieCheck {
    private MovieCheck() {}

    static JSONObject verify(File file, int width, int height) throws Exception {
        try (FileInputStream stream = new FileInputStream(file)) {
            return verify(stream.getFD(), width, height);
        }
    }

    static JSONObject verify(FileDescriptor fd, int width, int height) throws Exception {
        if (fd == null || !fd.valid()) throw new IOException("读取 MP4 的文件描述符无效");
        long start = SystemClock.elapsedRealtime();
        long bytes = Os.fstat(fd).st_size;
        if (bytes < 32) throw new IOException("MP4 文件为空");
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(fd);
            int track = -1;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                if (MIMETYPE_VIDEO_HEVC.equals(ex.getTrackFormat(i).getString(KEY_MIME))) {
                    track = i;
                    break;
                }
            }
            if (track < 0) throw new IOException("未找到 HEVC 视频轨");
            MediaFormat f = ex.getTrackFormat(track);
            int w = f.getInteger(KEY_WIDTH), h = f.getInteger(KEY_HEIGHT);
            int rotation = f.getInteger(KEY_ROTATION, 0);
            long duration = f.getLong(KEY_DURATION, 0);
            double nominal = f.getNumber(KEY_FRAME_RATE, 0).doubleValue();
            if (!(nominal >= 1 && nominal <= 120)) nominal = 30;
            // 18p, 24p and 30p are exposed. The extractor may report measured
            // average fps; preserve the nearest requested cadence for gaps.
            int target = nominal < 21 ? 18 : nominal < 27 ? 24 : 30;
            JSONObject result = new JSONObject()
                .put("bytes", bytes).put("over4GiB", bytes > 4294967295L)
                .put("width", w).put("height", h).put("rotation", rotation)
                .put("durationUs", duration).put("nominalFps", nominal)
                .put("range", f.getInteger(KEY_COLOR_RANGE, 0))
                .put("standard", f.getInteger(KEY_COLOR_STANDARD, 0))
                .put("transfer", f.getInteger(KEY_COLOR_TRANSFER, 0))
                .put("profile", f.getInteger(KEY_PROFILE, 0))
                .put("mime", f.getString(KEY_MIME)).put("tracks", ex.getTrackCount());
            ByteBuffer csd = f.getByteBuffer("csd-0");
            if (csd != null) {
                try {
                    LogEncoder.Sps s = new LogEncoder.Sps(csd.duplicate());
                    result.put("spsProfileIdc", s.profile)
                        .put("spsChromaFormatIdc", s.chromaFormat)
                        .put("spsLumaBits", s.luma).put("spsChromaBits", s.chroma)
                        .put("spsTransfer", s.transfer).put("spsMatrix", s.matrix)
                        .put("spsFullRange", s.fullRange).put("spsPrimaries", s.primaries);
                } catch (IllegalArgumentException ignored) {
                    result.put("spsUnavailable", true);
                }
            }
            ex.selectTrack(track);
            int count = 0, sync = 0, backwards = 0, gaps = 0;
            long first = -1, last = -1, maxGap = 0, lastSync = -1, payload = 0;
            boolean firstIsSync = false;
            while (ex.getSampleTrackIndex() == track) {
                if (Thread.currentThread().isInterrupted())
                    throw new InterruptedException("回读 MP4 已中断");
                long pts = ex.getSampleTime();
                long size = ex.getSampleSize();
                boolean key = (ex.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0;
                if (pts < 0 || size <= 0) throw new IOException("MP4 时间或采样大小无效");
                if (count == 0) {
                    first = pts;
                    firstIsSync = key;
                } else {
                    long gap = pts - last;
                    if (gap <= 0) backwards++;
                    if (gap > 1500000L / target) gaps++;
                    maxGap = Math.max(maxGap, gap);
                }
                if (key) { sync++; lastSync = pts; }
                count++;
                payload += size;
                last = pts;
                if (!ex.advance()) break;
            }
            long span = last - first;
            double rate = span > 0 ? (count - 1) * 1e6 / span : 0;
            boolean table = w == width && h == height && count > 1 && firstIsSync
                && span > 0 && duration > 0 && duration + 1000 >= span
                && backwards == 0 && payload > 0 && sync > 0;
            result.put("sampleTableValid", table).put("frames", count).put("fps", rate)
                .put("firstUs", first).put("lastUs", last).put("spanUs", span)
                .put("maxGapUs", maxGap).put("gapCount", gaps).put("nonIncreasing", backwards)
                .put("syncFrames", sync).put("firstSync", firstIsSync).put("lastSyncUs", lastSync)
                .put("payloadBytes", payload).put("scanMs", SystemClock.elapsedRealtime() - start);
            boolean head = firstIsSync && decode(ex, track, first, first, result, "head");
            boolean tail = lastSync >= 0 && decode(ex, track, lastSync, last, result, "tail");
            return result.put("decodedFirst", head).put("decodedLast", tail)
                .put("valid", table && head && tail)
                .put("checkMs", SystemClock.elapsedRealtime() - start);
        } finally {
            ex.release();
        }
    }

    private static boolean decode(MediaExtractor ex, int track, long keyUs, long untilUs,
                                  JSONObject result, String slot) throws Exception {
        // A byte-buffer decoder is sufficient on the tested chipset. A private
        // offscreen surface handles devices requiring an opaque output sink.
        for (int attempt = 0; attempt < 2; attempt++) {
            MediaCodec codec = null;
            ImageReader sink = null;
            boolean started = false;
            try {
                ex.seekTo(keyUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                MediaFormat f = ex.getTrackFormat(track);
                if (attempt == 1) {
                    sink = ImageReader.newInstance(f.getInteger(KEY_WIDTH),
                        f.getInteger(KEY_HEIGHT), ImageFormat.PRIVATE, 2);
                }
                codec = MediaCodec.createDecoderByType(MIMETYPE_VIDEO_HEVC);
                codec.configure(f, sink == null ? null : sink.getSurface(), null, 0);
                codec.start();
                started = true;
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                boolean eosIn = false, ended = false;
                int fed = 0, output = 0;
                long deadline = SystemClock.elapsedRealtime() + 5000;
                while (SystemClock.elapsedRealtime() < deadline) {
                    if (Thread.currentThread().isInterrupted())
                        throw new InterruptedException("MP4 解码核验已中断");
                    if (!eosIn) {
                        int i = codec.dequeueInputBuffer(2000);
                        if (i >= 0) {
                            long pts = ended ? -1 : ex.getSampleTime();
                            if (pts >= 0 && pts <= untilUs) {
                                ByteBuffer in = codec.getInputBuffer(i);
                                if (in == null || in.capacity() < ex.getSampleSize())
                                    throw new IOException("解码器输入缓冲区过小");
                                in.clear();
                                int n = ex.readSampleData(in, 0);
                                if (n <= 0) throw new IOException("读取视频样本失败");
                                codec.queueInputBuffer(i, 0, n, pts, 0);
                                fed++;
                                ended = pts == untilUs || !ex.advance();
                            } else {
                                codec.queueInputBuffer(i, 0, 0, untilUs + 1,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                eosIn = true;
                            }
                        }
                    }
                    int i = codec.dequeueOutputBuffer(info, eosIn ? 8000 : 1000);
                    if (i < 0) continue;
                    boolean end = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    boolean frame = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        && (info.size > 0 || (sink != null && !end));
                    codec.releaseOutputBuffer(i, false);
                    if (frame) {
                        output++;
                        if (Math.abs(info.presentationTimeUs - untilUs) <= 1) {
                            result.put(slot + "Decoder", codec.getName())
                                .put(slot + "DecodedUs", info.presentationTimeUs)
                                .put(slot + "Packets", fed).put(slot + "DecodedFrames", output)
                                .put(slot + "Opaque", sink != null);
                            return true;
                        }
                    }
                    if (end) break;
                }
                result.put(slot + "Attempt" + attempt, "未解出目标帧");
            } catch (IOException | RuntimeException e) {
                result.put(slot + "Attempt" + attempt, e.toString());
            } finally {
                if (started) try { codec.stop(); } catch (RuntimeException ignored) {}
                if (codec != null) try { codec.release(); } catch (RuntimeException ignored) {}
                if (sink != null) sink.close();
            }
        }
        return false;
    }
}
