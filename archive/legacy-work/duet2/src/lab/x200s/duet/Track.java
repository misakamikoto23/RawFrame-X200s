package lab.x200s.duet;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.view.Surface;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;

/** One camera surface and one video-only MP4. All operations run on the recording worker. */
final class Track {
    private static final int WIDTH = 3840, HEIGHT = 2160, BITRATE = 32_000_000;
    private final int fps;
    private final boolean render;
    private static final String MIME = MediaFormat.MIMETYPE_VIDEO_HEVC;
    // Never rebase this list. Its values are used to correlate the two cameras.
    final ArrayList<Long> pts = new ArrayList<>();

    private final MediaCodec.BufferInfo buffer = new MediaCodec.BufferInfo();
    private final MediaCodec.BufferInfo sample = new MediaCodec.BufferInfo();
    private MediaCodec codec;
    private Surface input;
    private MediaMuxer muxer;
    private int trackIndex = -1;
    private String encoderName;
    private boolean codecStarted, muxerStarted, signalled, ended, finished;
    private long payloadBytes;

    Track(File output, int orientation) throws Exception {
        this(output,orientation,30,false);
    }
    Track(File output, int orientation, int fps, boolean render) throws Exception {
        this.fps=fps;this.render=render;
        try {
            openEncoder();
            // Null output is reserved for the foreground readiness check. Never store preview frames.
            if(output!=null){
                muxer = new MediaMuxer(output.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                muxer.setOrientationHint(orientation);
            }
        } catch (Exception | Error failure) {
            Exception cleanup = releaseResources();
            if (cleanup != null) failure.addSuppressed(cleanup);
            throw failure;
        }
    }

    private void openEncoder() throws Exception {
        Exception last = null;
        MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
        for (MediaCodecInfo info : list.getCodecInfos()) {
            if (!info.isEncoder() || !info.isHardwareAccelerated() || info.isAlias()
                    || !Arrays.asList(info.getSupportedTypes()).contains(MIME)) continue;
            try {
                MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(MIME);
                boolean hasSurface = false;
                for (int color : caps.colorFormats)
                    hasSurface |= color == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface;
                MediaCodecInfo.VideoCapabilities video = caps.getVideoCapabilities();
                if (!hasSurface || video == null || !video.areSizeAndRateSupported(WIDTH, HEIGHT, fps)
                        || !video.getBitrateRange().contains(BITRATE)) continue;
                MediaFormat f = MediaFormat.createVideoFormat(MIME, WIDTH, HEIGHT);
                f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                f.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
                if(render){
                    f.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
                    f.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
                    f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
                }
                f.setInteger(MediaFormat.KEY_BIT_RATE, BITRATE);
                f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
                f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
                encoderName = info.getName();
                codec = MediaCodec.createByCodecName(encoderName);
                codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                input = codec.createInputSurface();
                codec.start();
                codecStarted = true;
                return;
            } catch (Exception e) {
                Exception cleanup = releaseResources();
                if (cleanup != null) e.addSuppressed(cleanup);
                last = e;
            }
        }
        if (last != null) throw new IOException("4K HEVC 硬件编码器启动失败：" + last, last);
        throw new UnsupportedOperationException("无支持 4K30、32 Mbps 的 HEVC 硬件编码器");
    }

    Surface surface() { return input; }
    int count() { return pts.size(); }
    long bytes() { return payloadBytes; }
    String encoder() { return encoderName; }
    boolean eos() { return ended; }

    double fps() {
        int n = pts.size();
        if (n < 2) return 0;
        long span = pts.get(n - 1) - pts.get(0);
        return span > 0 ? (n - 1) * 1_000_000.0 / span : 0;
    }

    void signalEnd() throws Exception {
        if (signalled || ended) return;
        if (finished) throw new IllegalStateException("编码器已关闭");
        codec.signalEndOfInputStream();
        signalled = true;
    }

    /** At most six dequeue operations per turn, so the other track cannot starve. */
    int drain() throws Exception {
        if (finished) throw new IllegalStateException("编码器已关闭");
        int before = count();
        for (int i = 0; i < 6 && !ended; i++) {
            int index = codec.dequeueOutputBuffer(buffer, 0);
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) break;
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) configureMuxer(codec.getOutputFormat());
            if (index < 0) continue;
            try {
                if (buffer.size > 0 && (buffer.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0)
                    write(index);
                if ((buffer.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) ended = true;
            } finally {
                codec.releaseOutputBuffer(index, false);
            }
        }
        return count() - before;
    }

    private void configureMuxer(MediaFormat format) throws IOException {
        if (!MIME.equals(format.getString(MediaFormat.KEY_MIME))
                || format.getInteger(MediaFormat.KEY_WIDTH) != WIDTH
                || format.getInteger(MediaFormat.KEY_HEIGHT) != HEIGHT)
            throw new IOException("编码输出未达到 HEVC 3840×2160");
        if (muxerStarted) throw new IOException("录制期间编码输出格式发生变化");
        ByteBuffer csd = format.getByteBuffer("csd-0");
        if (csd == null || !csd.hasRemaining()) throw new IOException("缺少 HEVC 参数集");
        if(muxer!=null){
            trackIndex = muxer.addTrack(format);
            muxer.start();
        }
        muxerStarted = true;
    }

    private void write(int index) throws IOException {
        if ((buffer.flags & MediaCodec.BUFFER_FLAG_PARTIAL_FRAME) != 0)
            throw new IOException("编码器返回不完整视频帧");
        boolean key = (buffer.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
        if (pts.isEmpty() && !key) return;
        if (!muxerStarted) configureMuxer(codec.getOutputFormat());
        long rawUs = buffer.presentationTimeUs;
        if (!pts.isEmpty() && rawUs <= pts.get(pts.size() - 1))
            throw new IOException("编码帧时间戳重复或倒退：" + rawUs);
        ByteBuffer data = codec.getOutputBuffer(index);
        if (data == null || buffer.offset < 0 || buffer.offset > data.capacity() - buffer.size)
            throw new IOException("无法读取完整编码帧");
        data.limit(buffer.offset + buffer.size);
        data.position(buffer.offset);
        long rebased = pts.isEmpty() ? 0 : Math.subtractExact(rawUs, pts.get(0));
        sample.set(buffer.offset, buffer.size, rebased, key ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
        if(muxer!=null)muxer.writeSampleData(trackIndex, data, sample);
        pts.add(rawUs);
        payloadBytes += buffer.size;
    }

    /** The owner signals both encoders and interleaves drain() until EOS before calling this. */
    void finish() throws Exception {
        if (finished) return;
        finished = true;
        Exception failure = releaseResources();
        if (failure != null) throw failure;
        if (pts.isEmpty()) throw new IOException("未写入可解码的关键帧");
        if (!ended) throw new IOException("编码器未返回 EOS，视频末尾可能缺帧");
    }

    private static Exception retain(Exception first, Exception next) {
        if (first == null) return next;
        if (first != next) first.addSuppressed(next);
        return first;
    }

    private Exception releaseResources() {
        Exception failure = null;
        if (muxer != null) {
            if (muxerStarted) {
                try { muxer.stop(); } catch (Exception e) { failure = e; }
            }
            try { muxer.release(); } catch (Exception e) { failure = retain(failure, e); }
            muxerStarted = false;
            muxer = null;
        }
        if (codec != null) {
            if (codecStarted) {
                try { codec.stop(); } catch (Exception e) { failure = retain(failure, e); }
            }
            try { codec.release(); } catch (Exception e) { failure = retain(failure, e); }
            codecStarted = false;
            codec = null;
        }
        if (input != null) {
            try { input.release(); } catch (Exception e) { failure = retain(failure, e); }
            input = null;
        }
        return failure;
    }
}
