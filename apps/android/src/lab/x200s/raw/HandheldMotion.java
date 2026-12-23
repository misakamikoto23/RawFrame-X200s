package lab.x200s.raw;

/** UI-only rotation estimate in rad/s. It cannot measure translation, OIS, or registration coverage. */
final class HandheldMotion {
    enum Hint {
        UNAVAILABLE("无陀螺仪 · 请持稳", 0xffc9cbd0),
        WAITING("请持稳", 0xffc9cbd0),
        STILL("接近静止 · 自然握持", 0xffffce69),
        STEADY("保持平稳", 0xff87edaa),
        SHAKY("晃动偏大 · 稳住手机", 0xffff826e);

        final String text;
        final int color;

        Hint(String text, int color) {
            this.text = text;
            this.color = color;
        }
    }

    private static final long GAP_NS = 400_000_000L;
    private long start;
    private double meanSquare;
    private int samples;
    private volatile Hint latest = Hint.WAITING;
    private volatile long last;

    // One writer on the existing camera handler. No sensor-event allocations or UI callbacks.
    void add(long ns, float x, float y, float z) {
        if (ns <= last || !Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) return;
        double square = (double)x * x + (double)y * y + (double)z * z;
        long elapsed = ns - last;
        if (samples == 0 || elapsed > GAP_NS) {
            start = ns;
            samples = 0;
            meanSquare = square;
            latest = Hint.WAITING;
        }
        double weight = elapsed / (elapsed + 120_000_000.0);
        meanSquare += weight * (square - meanSquare);
        samples++;
        if (samples >= 4 && ns - start >= 150_000_000L) {
            double high = latest == Hint.SHAKY ? .07 : .10;
            double low = latest == Hint.STILL ? .009 : .005;
            if (meanSquare >= high * high) latest = Hint.SHAKY;
            else if (meanSquare < low * low && ns - start >= 500_000_000L) latest = Hint.STILL;
            else latest = Hint.STEADY;
        }
        last = ns;
    }

    Hint at(long nowNs) {
        long age = nowNs - last;
        return age < 0 || age > GAP_NS ? Hint.WAITING : latest;
    }
}
