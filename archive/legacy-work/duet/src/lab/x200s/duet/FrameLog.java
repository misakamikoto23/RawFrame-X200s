package lab.x200s.duet;

import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.RggbChannelVector;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** In-memory metadata for one take. No image access, disk writes or PTS matching on callbacks. */
final class FrameLog extends CameraCaptureSession.CaptureCallback {
    private static final String[] IDS = {"2", "4"};
    private static final String HEADER = "frame_index,mp4_pts_us,source_pts_us,frame_number,physical_id,"
            + "sensor_timestamp_ns,exposure_ns,iso,frame_duration_ns,rolling_shutter_skew_ns,"
            + "focal_length_mm,aperture,focus_distance,ae_mode,ae_state,awb_mode,af_state,"
            + "gain_r,gain_ge,gain_go,gain_b,logical_timestamp_ns,match_error_us";
    // Tolerance for conversion of sensor nanoseconds to encoded integer microseconds.
    private static final long TOL_NS = 2000L;
    private final List<Frame> frames = new ArrayList<>();
    private final long initialClockNs = clockDelta();
    private int failed, paired, errors;
    volatile boolean sequenceComplete;
    @Override public void onCaptureSequenceCompleted(CameraCaptureSession session,int sequence,long lastNumber){
        sequenceComplete=true;
    }
    @Override public void onCaptureSequenceAborted(CameraCaptureSession session,int sequence){
        sequenceComplete=true;
    }

    FrameLog() {}

    private static <T> T get(CaptureResult r, CaptureResult.Key<T> key) {
        try { return r == null ? null : r.get(key); }
        catch (RuntimeException ignored) { return null; }
    }

    private static final class Reading {
        final Long stamp, exposure, duration, skew;
        final Integer iso, ae, aeState, awb, afState;
        final Float focal, aperture, focus;
        final RggbChannelVector gains;

        Reading(CaptureResult r) {
            stamp = get(r, CaptureResult.SENSOR_TIMESTAMP);
            exposure = get(r, CaptureResult.SENSOR_EXPOSURE_TIME);
            duration = get(r, CaptureResult.SENSOR_FRAME_DURATION);
            skew = get(r, CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW);
            iso = get(r, CaptureResult.SENSOR_SENSITIVITY);
            focal = get(r, CaptureResult.LENS_FOCAL_LENGTH);
            aperture = get(r, CaptureResult.LENS_APERTURE);
            focus = get(r, CaptureResult.LENS_FOCUS_DISTANCE);
            ae = get(r, CaptureResult.CONTROL_AE_MODE);
            aeState = get(r, CaptureResult.CONTROL_AE_STATE);
            awb = get(r, CaptureResult.CONTROL_AWB_MODE);
            afState = get(r, CaptureResult.CONTROL_AF_STATE);
            gains = get(r, CaptureResult.COLOR_CORRECTION_GAINS);
        }

        boolean timed() { return stamp != null && stamp > 0; }

        String display() {
            if (exposure == null && iso == null) return "—";
            String ms = exposure == null ? "—" : (exposure % 1000000 == 0
                    ? Long.toString(exposure / 1000000)
                    : String.format(Locale.US, "%.2f", exposure / 1e6));
            return ms + " ms · ISO " + (iso == null ? "—" : iso);
        }
    }

    private static final Reading EMPTY = new Reading(null);

    private static final class Frame {
        final long number;
        final Long logicalNs;
        final Reading[] lens;
        Frame(TotalCaptureResult r) {
            number = r.getFrameNumber();
            logicalNs = get(r, CaptureResult.SENSOR_TIMESTAMP);
            Map<String, TotalCaptureResult> physical = r.getPhysicalCameraTotalResults();
            lens = new Reading[2];
            for (int i = 0; i < 2; i++) {
                TotalCaptureResult child = physical == null ? null : physical.get(IDS[i]);
                lens[i] = child == null ? EMPTY : new Reading(child);
            }
        }
    }

    @Override public synchronized void onCaptureCompleted(CameraCaptureSession session,
            CaptureRequest request, TotalCaptureResult result) {
        try {
            Frame f = new Frame(result);
            frames.add(f);
            if (f.lens[0].timed() && f.lens[1].timed()) paired++;
        } catch (RuntimeException e) {
            errors++;
        }
    }

    @Override public synchronized void onCaptureFailed(CameraCaptureSession session,
            CaptureRequest request, CaptureFailure failure) {
        failed++;
    }

    synchronized int pairs() { return paired; }

    synchronized String live() {
        if (frames.isEmpty()) return "等待双摄回读";
        Reading[] lens = frames.get(frames.size() - 1).lens;
        return "主 " + lens[0].display() + "     超广 " + lens[1].display();
    }

    // BOOTTIME minus MONOTONIC. Bracket the read and keep the narrowest sample.
    private static long clockDelta() {
        long best = Long.MAX_VALUE, offset = 0;
        for (int i = 0; i < 7; ++i) {
            long a = System.nanoTime();
            long b = SystemClock.elapsedRealtimeNanos();
            long c = System.nanoTime();
            if (c - a < best) {
                best = c - a;
                offset = b - a - best / 2;
            }
        }
        return offset;
    }

    /** Keep the original MP4 write order, even if the encoder reordered presentation times. */
    private static final class Track {
        final List<Long> pts;
        final int lens;
        final TreeMap<Long, Frame> byTime = new TreeMap<>();
        final TreeMap<Long, Integer> uniquePts = new TreeMap<>();
        final int resultCount;
        final Frame[] matches;
        int matched;
        long maxError, offset;
        String method = "unmatched";

        Track(int index, List<Frame> source, List<Long> points) {
            lens = index;
            pts = new ArrayList<>(points);
            matches = new Frame[pts.size()];
            int timed = 0;
            for (Frame f : source) {
                Reading s = f.lens[lens];
                if (!s.timed()) continue;
                timed++;
                // Duplicated timestamps have no unique frame correspondence.
                byTime.put(s.stamp, byTime.containsKey(s.stamp) ? null : f);
            }
            resultCount = timed;
            for (int i = 0; i < pts.size(); i++) {
                long t = pts.get(i) * 1000L;
                uniquePts.put(t, uniquePts.containsKey(t) ? null : i);
            }
        }

        private static <V> V unique(TreeMap<Long, V> map, long target, long tolerance) {
            Map.Entry<Long, V> lo = map.ceilingEntry(target - tolerance);
            if (lo == null || lo.getKey() > target + tolerance) return null;
            Long next = map.higherKey(lo.getKey());
            return next != null && next <= target + tolerance ? null : lo.getValue();
        }

        // Count only reciprocal, one-to-one matches. A wider gate is used solely
        // to estimate a constant clock offset, never for final CSV associations.
        private int scan(long delta, long gate, List<Long> observations, boolean commit) {
            int n = 0;
            for (Map.Entry<Long, Integer> entry : uniquePts.entrySet()) {
                Integer i = entry.getValue();
                if (i == null) continue;
                long ptsNs = entry.getKey();
                Frame f = unique(byTime, ptsNs + delta, gate);
                if (f == null) continue;
                long stamp = f.lens[lens].stamp;
                if (!i.equals(unique(uniquePts, stamp - delta, gate))) continue;
                n++;
                if (observations != null) observations.add(stamp - ptsNs);
                if (commit) {
                    matches[i] = f;
                    maxError = Math.max(maxError, Math.abs(stamp - ptsNs - delta));
                }
            }
            return n;
        }

        private void accept(long delta, String name) {
            offset = delta;
            matched = scan(delta, TOL_NS, null, true);
            if (matched > 0) method = name;
        }

        private Long refine(long center, long gate) {
            List<Long> deltas = new ArrayList<>();
            if (scan(center, gate, deltas, false) < 3) return null;
            Collections.sort(deltas);
            return deltas.get(deltas.size() / 2);
        }

        void align(long clockA, long clockB) {
            if (pts.isEmpty() || byTime.isEmpty()) return;
            int direct = scan(0, TOL_NS, null, false);
            if (direct > 0 && direct >= pts.size() * .8) {
                accept(0, "sensor");
                return;
            }
            int required = Math.max(3, (int) Math.ceil(.85 * pts.size()));
            Set<Long> candidates = new HashSet<>();
            for (long clock : new long[]{clockA, clockB}) {
                Long refined = refine(clock, 1000000L);
                if (refined != null && scan(refined, TOL_NS, null, false) >= required)
                    candidates.add(refined);
            }
            // A direct subset is stronger evidence than a free sequence fit.
            if (direct > 0) {
                if (candidates.isEmpty()) accept(0, "sensor-partial");
                else method = "ambiguous-clocks";
                return;
            }
            if (candidates.size() == 1) {
                accept(candidates.iterator().next(), "boottime-minus-monotonic");
                return;
            }
            if (candidates.size() > 1) { method = "ambiguous-clocks"; return; }
            sequenceFit(required);
        }

        // Last resort for other HAL timebases. Probe the entire take, not just
        // frame zero. Repeating, near-constant cadences can produce multiple
        // plausible shifts. Leave the track blank in that case.
        private void sequenceFit(int required) {
            int n = uniquePts.size();
            if (n < 8 || byTime.size() < required) return;
            Long[] times = uniquePts.keySet().toArray(new Long[0]);
            int probes = Math.min(13, n);
            Set<Long> offsets = new HashSet<>();
            // Test each possible sensor anchor for the first or middle PTS.
            for (long anchor : new long[]{times[0], times[n / 2]}) {
                for (long stamp : byTime.keySet()) {
                    long guess = stamp - anchor;
                    int hits = 0;
                    for (int i = 0; i < probes; i++) {
                        long p = times[(int) ((long) i * (n - 1) / (probes - 1))];
                        if (unique(byTime, p + guess, 2 * TOL_NS) != null) hits++;
                        if (i + 1 - hits > probes / 3) break;
                    }
                    if (hits >= probes - probes / 3) offsets.add(guess);
                    if (offsets.size() > 32) { method = "ambiguous-sequence"; return; }
                }
            }
            Set<Long> plausible = new HashSet<>();
            for (long guess : offsets) {
                Long d = refine(guess, 2 * TOL_NS);
                if (d == null || scan(d, TOL_NS, null, false) < required) continue;
                plausible.add(d);
            }
            if (plausible.size() == 1) accept(plausible.iterator().next(), "validated-sequence");
            else if (plausible.size() > 1) method = "ambiguous-sequence";
        }

        void describe(JSONObject out, String key) throws Exception {
            out.put(key + "Matched", matched).put(key + "Frames", pts.size())
                    .put(key + "Unmatched", pts.size() - matched)
                    .put(key + "TimedResults", resultCount)
                    .put(key + "Method", method)
                    .put(key + "OffsetNs", matched == 0 ? JSONObject.NULL : (Object) offset)
                    .put(key + "OffsetUs", matched == 0 ? JSONObject.NULL : (Object) (offset / 1000.0))
                    .put(key + "MaxErrorUs", matched == 0 ? JSONObject.NULL : (Object) (maxError / 1000.0))
                    .put(key + "FirstPtsUs", pts.isEmpty() ? JSONObject.NULL : pts.get(0));
        }
    }

    private static BufferedWriter writer(File dir, String name) throws IOException {
        return new BufferedWriter(new OutputStreamWriter(
                new FileOutputStream(new File(dir, name)), StandardCharsets.UTF_8));
    }

    private static void row(BufferedWriter out, Track track, Integer i, Frame f) throws IOException {
        Long pts = i == null ? null : track.pts.get(i);
        Reading s = f == null ? EMPTY : f.lens[track.lens];
        RggbChannelVector g = s.gains;
        Object[] values = {
                i, pts == null ? null : pts - track.pts.get(0), pts,
                f == null ? null : f.number, IDS[track.lens],
                s.stamp, s.exposure, s.iso, s.duration, s.skew, s.focal, s.aperture, s.focus,
                s.ae, s.aeState, s.awb, s.afState,
                g == null ? null : g.getRed(), g == null ? null : g.getGreenEven(),
                g == null ? null : g.getGreenOdd(), g == null ? null : g.getBlue(),
                f == null ? null : f.logicalNs,
                pts == null || !s.timed() ? null : (s.stamp - pts * 1000L - track.offset) / 1000.0
        };
        for (int col = 0; col < values.length; col++) {
            if (col > 0) out.write(',');
            Object x = values[col];
            if (x != null && (!(x instanceof Float) || Float.isFinite((Float) x))) out.write(x.toString());
        }
        out.newLine();
    }

    JSONObject save(File dir, List<Long> mainPts, List<Long> ultraPts) throws Exception {
        final List<Frame> snapshot;
        final int pairCount, failureCount, errorCount;
        synchronized (this) {
            snapshot = new ArrayList<>(frames);
            pairCount = paired;
            failureCount = failed;
            errorCount = errors;
        }
        long finalClockNs = clockDelta();
        JSONObject out = new JSONObject().put("completed", snapshot.size())
                .put("failures", failureCount).put("metadataErrors", errorCount)
                .put("pairs", pairCount).put("matchToleranceNs", TOL_NS)
                .put("initialClockDeltaNs", initialClockNs).put("finalClockDeltaNs", finalClockNs)
                .put("offsetDefinition", "sensor_timestamp_ns = source_pts_us * 1000 + offset_ns + residual_ns");
        if (dir!=null&&!dir.isDirectory() && !dir.mkdirs()) throw new IOException("无法创建逐帧数据目录");
        Track a = new Track(0, snapshot, mainPts);
        Track b = new Track(1, snapshot, ultraPts);
        for (Track t : new Track[]{a, b}) {
            String key = t.lens == 0 ? "main" : "ultra";
            t.align(initialClockNs, finalClockNs);
            t.describe(out, key);
            int exp=0;
            for(Frame f:t.matches)if(f!=null){
                Reading m=f.lens[t.lens];
                if(m.exposure!=null&&m.iso!=null&&m.exposure>0&&m.iso>0)exp++;
            }
            out.put(key+"Exposures",exp);
            if(dir==null)continue;
            try (BufferedWriter w = writer(dir, key + ".csv")) {
                w.write(HEADER);
                w.newLine();
                for (int i = 0; i < t.matches.length; i++) row(w, t, i, t.matches[i]);
            }
        }
        Set<Frame> matched = new HashSet<>(Arrays.asList(a.matches));
        matched.retainAll(new HashSet<>(Arrays.asList(b.matches)));
        matched.remove(null);
        out.put("pairedWritten", matched.size());
        if(dir==null)return out;
        try (BufferedWriter w = writer(dir, "camera_results.csv")) {
            w.write(HEADER);
            w.newLine();
            for (Frame f : snapshot) {
                row(w, a, null, f);
                row(w, b, null, f);
            }
        }
        return out;
    }
}
