package lab.x200s.raw;

import static lab.x200s.raw.HandheldMotion.Hint;

/** Timing evidence, storage bounds, sensor gaps and rotation-rate hysteresis without Android. */
public final class CaptureGuideTest {
    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static long feed(HandheldMotion motion, long now, float rate, int n) {
        for (int i = 0; i < n; i++) {
            now += 10_000_000L;
            motion.add(now, 0, rate, 0);
        }
        return now;
    }

    private static void gyro() {
        HandheldMotion motion = new HandheldMotion();
        long now = 100_000_000L;
        require(motion.at(now) == Hint.WAITING, "empty sensor");
        now = feed(motion, now, 0, 10);
        require(motion.at(now) == Hint.WAITING, "need several samples over time");
        now = feed(motion, now, 0, 55);
        require(motion.at(now) == Hint.STILL, "stationary");
        now = feed(motion, now, .006f, 50);
        require(motion.at(now) == Hint.STILL, "low hysteresis");
        now = feed(motion, now, .04f, 70);
        require(motion.at(now) == Hint.STEADY, "natural hold");
        motion.add(now - 1, 20, 20, 20);
        motion.add(now, 20, 20, 20);
        motion.add(now + 1, 0, Float.NaN, 0);
        motion.add(now + 1, 0, 0, Float.POSITIVE_INFINITY);
        require(motion.at(now) == Hint.STEADY, "invalid samples");
        now = feed(motion, now, .18f, 50);
        require(motion.at(now) == Hint.SHAKY, "shake");
        now = feed(motion, now, .08f, 75);
        require(motion.at(now) == Hint.SHAKY, "upper hysteresis");
        now = feed(motion, now, .04f, 75);
        require(motion.at(now) == Hint.STEADY, "steady after shake");
        now += 1_000_000_000L;
        require(motion.at(now) == Hint.WAITING, "no stale reading");
        now = feed(motion, now, 0, 1);
        require(motion.at(now) == Hint.WAITING, "restart after gap");
    }

    public static void main(String[] args) {
        gyro();
        long required = CaptureBudget.shift(26_000_000, 64) + CaptureBudget.RESERVE;
        require(required > Integer.MAX_VALUE && required > CaptureBudget.shift(26_000_000, 48),
                "large stack overflow");
        require(CaptureBudget.space(required, required).startsWith("余 "), "exact available bytes");
        require(CaptureBudget.space(required, required - 1).contains("不足"), "insufficient space");
        require(CaptureBudget.space(required, -1).contains("未知"), "unavailable storage");
        require(CaptureBudget.duration(16, 0, 0, 0, 0).contains("待测"), "unknown intervals");
        require(CaptureBudget.duration(16, 0, Long.MAX_VALUE, 0, 0).contains("待测"), "invalid duration");
        require(CaptureBudget.duration(16, 3101, 1, 1, 0).equals("上次采集 3.2 s"), "actual over declaration");
        require(CaptureBudget.duration(16, 0, 50_000_000, 0, 0).equals("理论采集 0.8 s"), "stationary stack");
        require(CaptureBudget.duration(48, 0, 50_000_000, 100_000_000, 2).equals("理论采集 8.8 s"),
                "bracket exposure and minimum period");
        require(CaptureBudget.duration(0, 0, 1, 0, 0).contains("停止"), "continuous shutter");
        String key = CaptureBudget.timingKey("0", "raw", -48, 2, 0);
        require(!key.equals(CaptureBudget.timingKey("0", "raw", -48, 1, 0)), "bracket isolation");
        require(!key.equals(CaptureBudget.timingKey("0/3", "raw", -48, 2, 0)), "lens isolation");
        require(!key.equals(CaptureBudget.timingKey("0", "raw", -48, 2, 2)), "speed isolation");
        require(!key.equals(CaptureBudget.timingKey("0", "raw10", -48, 2, 0)), "format isolation");
        System.out.println("Capture guide: storage, estimates, gyro stability and signal loss passed");
    }
}
