package lab.x200s.raw;

import java.util.Locale;

/** Estimates are labeled by evidence. No predicted value authorizes a capture or promises write speed. */
final class CaptureBudget {
    static final long RESERVE = 256L << 20;
    private static final long FRAME_OVERHEAD = 4L << 20;
    private static final long GIB = 1L << 30;

    private CaptureBudget() {}

    static long rawFrame(long pixels) {
        return 2 * pixels + FRAME_OVERHEAD;
    }

    static long shift(long pixels, int count) {
        // Original DNGs, possible unpacked planes, RGB16 composite, preview allowance.
        return (4L * count + 24) * pixels + count * FRAME_OVERHEAD + ShiftDng.HEADER + 8L * pixels;
    }

    static long hdr(long pixels) {
        return 24L * pixels;
    }

    static String bytes(long bytes) {
        if (bytes < GIB / 10) return ((bytes + (1L << 20) - 1) >> 20) + " MiB";
        return String.format(Locale.US, "%.2f GiB", Math.ceil(bytes * 100.0 / GIB) / 100);
    }

    static String space(long required, long free) {
        if (free < 0) return "余量未知";
        if (free < required) return "空间不足 · 差 " + bytes(required - free);
        if (free < GIB / 10) return "余 " + (free >> 20) + " MiB";
        return String.format(Locale.US, "余 %.2f GiB", Math.floor(free * 100.0 / GIB) / 100);
    }

    static String duration(int count, long previousMs, long intervalNs, long shutterNs, int stops) {
        if (count == 0) return "持续至停止";
        if (previousMs > 0) return "上次采集 " + seconds(previousMs / 1000.0);
        if (intervalNs <= 0 || intervalNs == Long.MAX_VALUE) return "采集时间待测";
        double frame = Math.max(0, shutterNs);
        double total = Math.max(intervalNs, frame) * count;
        if (stops > 0 && count % 3 == 0) {
            int factor = 1 << stops;
            total = (Math.max(intervalNs, frame) + Math.max(intervalNs, frame / factor)
                    + Math.max(intervalNs, frame * factor)) * (count / 3);
        }
        return "理论采集 " + seconds(total / 1e9);
    }

    static String seconds(double value) {
        return String.format(Locale.US, "%.1f s", Math.ceil(value * 10) / 10);
    }

    static String timingKey(String lens, String output, int mode, int stops, int speed) {
        return "shotMs:" + lens + ":" + output + ":" + mode + ":" + (mode == -48 ? stops : 0) + ":" + speed;
    }
}
