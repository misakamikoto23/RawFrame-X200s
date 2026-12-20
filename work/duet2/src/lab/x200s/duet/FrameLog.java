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
            + "gain_r,gain_ge,gain_go,gain_b,logical_timestamp_ns,match_error_us,"
            + "ae_compensation_steps,request_tag";
    // Tolerance for conversion of sensor nanoseconds to encoded integer microseconds.
    private static final long TOL_NS = 2000L;
    private static final long WINDOW_NS = 55000000L;
    private final int wideSteps;
    private final long manualNs;
    private final int manualIso;
    Oem oem;
    private final boolean alternating;
    private final Reading[] latest = {EMPTY, EMPTY};
    private final PairCounter livePairs = new PairCounter();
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

    FrameLog() { this(0); }
    FrameLog(int wideSteps) { this(wideSteps, 0L, 0); }
    FrameLog(int wideSteps, long manualNs, int manualIso) {
        this.wideSteps = wideSteps;
        this.manualNs = manualNs;
        this.manualIso = manualIso;
        alternating = wideSteps != 0 || manualNs > 0;
    }

    private static <T> T get(CaptureResult r, CaptureResult.Key<T> key) {
        try { return r == null ? null : r.get(key); }
        catch (RuntimeException ignored) { return null; }
    }

    private static final class Reading {
        final Long stamp, exposure, duration, skew;
        final Integer iso, ae, aeState, awb, afState, compensation;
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
            compensation = get(r, CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION);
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
        final String tag;
        final int target;
        Frame(CaptureRequest request, TotalCaptureResult r, boolean alternating) {
            Object value = request.getTag();
            tag = value == null ? null : value.toString();
            target = !alternating ? -1 : "A".equals(tag) ? 0 : "B".equals(tag) ? 1 : -2;
            number = r.getFrameNumber();
            logicalNs = get(r, CaptureResult.SENSOR_TIMESTAMP);
            Map<String, TotalCaptureResult> physical = r.getPhysicalCameraTotalResults();
            lens = new Reading[2];
            for (int i = 0; i < 2; i++) {
                TotalCaptureResult child = physical == null ? null : physical.get(IDS[i]);
                lens[i] = child == null ? EMPTY : new Reading(child);
            }
        }
        boolean requested(int i) { return target == -1 || target == i; }
    }

    /** Only an A followed by a later B within the window forms a pair. No B reuse. */
    private static final class PairCounter {
        long pending, sum, min = Long.MAX_VALUE, max;
        int count;
        void add(int target, long stamp) {
            if (target == 0) { pending = stamp; return; }
            long delay = stamp - pending;
            if (target == 1 && pending > 0 && delay > 0 && delay <= WINDOW_NS) {
                count++;
                sum += delay;
                min = Math.min(min, delay);
                max = Math.max(max, delay);
            }
            pending = 0;
        }
    }

    @Override public synchronized void onCaptureCompleted(CameraCaptureSession session,
            CaptureRequest request, TotalCaptureResult result) {
        try {
            if(oem!=null&&(frames.size()==10||frames.size()==11))oem.sample(result);
            Frame f = new Frame(request, result, alternating);
            frames.add(f);
            for (int i = 0; i < 2; i++) {
                if (f.requested(i)) latest[i] = f.lens[i];
            }
            if (alternating) {
                if (f.target >= 0 && f.lens[f.target].timed())
                    livePairs.add(f.target, f.lens[f.target].stamp);
                else livePairs.pending = 0;
            } else if (f.lens[0].timed() && f.lens[1].timed()) paired++;
        } catch (RuntimeException e) {
            errors++;
        }
    }

    @Override public synchronized void onCaptureFailed(CameraCaptureSession session,
            CaptureRequest request, CaptureFailure failure) {
        failed++;
    }

    synchronized int pairs() { return alternating ? livePairs.count : paired; }

    synchronized String live() {
        if (frames.isEmpty()) return "等待双摄回读";
        return "主 " + latest[0].display() + "     超广 " + latest[1].display();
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
                if (!f.requested(lens) || !s.timed()) continue;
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
                pts == null || !s.timed() ? null : (s.stamp - pts * 1000L - track.offset) / 1000.0,
                s.compensation, f == null || f.tag == null ? null : f.tag
        };
        for (int col = 0; col < values.length; col++) {
            if (col > 0) out.write(',');
            Object x = values[col];
            if (x instanceof String && col == values.length - 1)
                out.write("\"" + x.toString().replace("\"", "\"\"") + "\"");
            else if (x != null && (!(x instanceof Float) || Float.isFinite((Float) x))) out.write(x.toString());
        }
        out.newLine();
    }

    JSONObject save(File dir, List<Long> mainPts, List<Long> ultraPts) throws Exception {
        final List<Frame> snapshot;
        final int pairCount, failureCount, errorCount;
        synchronized (this) {
            snapshot = new ArrayList<>(frames);
            pairCount = pairs();
            failureCount = failed;
            errorCount = errors;
        }
        long finalClockNs = clockDelta();
        JSONObject out = new JSONObject().put("completed", snapshot.size())
                .put("failures", failureCount).put("metadataErrors", errorCount)
                .put("alternating", alternating).put("fpsPerTrack", alternating ? 15 : 30)
                .put("evStep", 0.1).put("mainRequestedSteps", 0)
                .put("ultraRequestedSteps", manualNs > 0 ? JSONObject.NULL : (Object) wideSteps)
                .put("ultraManualNs", manualNs)
                .put("ultraManualIso", manualNs > 0 ? manualIso : 0)
                .put("pairMethod", alternating ? "A-then-B-sensor-time" : "same-request")
                .put("pairWindowNs", alternating ? WINDOW_NS : 0)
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
            int exp=0, read=0, ev=0, searching=0, auto=0, off=0, manualMatches=0;
            long minNs = Long.MAX_VALUE, maxNs = 0;
            int minIso = Integer.MAX_VALUE, maxIso = 0;
            boolean manual = t.lens == 1 && manualNs > 0;
            long toleranceNs = Math.max(15000L, manualNs / 50L);
            int requested = t.lens == 0 ? 0 : wideSteps;
            for(Frame f:t.matches)if(f!=null){
                Reading m=f.lens[t.lens];
                if(m.exposure!=null&&m.iso!=null&&m.exposure>0&&m.iso>0)exp++;
                if (m.exposure != null && m.exposure > 0) {
                    minNs = Math.min(minNs, m.exposure);
                    maxNs = Math.max(maxNs, m.exposure);
                }
                if (m.iso != null && m.iso > 0) {
                    minIso = Math.min(minIso, m.iso);
                    maxIso = Math.max(maxIso, m.iso);
                }
                if (m.ae != null && m.ae == CaptureResult.CONTROL_AE_MODE_ON) auto++;
                if (m.ae != null && m.ae == CaptureResult.CONTROL_AE_MODE_OFF) {
                    off++;
                    if (manual && m.iso != null && m.iso == manualIso && m.exposure != null
                            && m.exposure > 0 && Math.abs(m.exposure - manualNs) <= toleranceNs)
                        manualMatches++;
                }
                if (m.compensation != null) {
                    read++;
                    if (m.compensation == requested) ev++;
                }
                if (m.aeState != null && m.aeState == CaptureResult.CONTROL_AE_STATE_SEARCHING) searching++;
            }
            out.put(key+"Exposures",exp).put(key+"EvMatches",manual ? JSONObject.NULL : (Object) ev)
                    .put(key+"AeAuto",auto).put(key+"AeOff",off)
                    .put(key+"MinExposureNs",maxNs == 0 ? JSONObject.NULL : (Object) minNs)
                    .put(key+"MaxExposureNs",maxNs == 0 ? JSONObject.NULL : (Object) maxNs)
                    .put(key+"MinIso",maxIso == 0 ? JSONObject.NULL : (Object) minIso)
                    .put(key+"MaxIso",maxIso == 0 ? JSONObject.NULL : (Object) maxIso)
                    .put(key+"EvReadings",read).put(key+"EvMismatches",manual ? JSONObject.NULL : (Object) (read-ev))
                    .put(key+"EvMissing",t.matched-read).put(key+"AeSearching",searching);
            if (manual) out.put("ultraManualMatches",manualMatches)
                    .put("ultraManualToleranceNs",toleranceNs);
            if(dir==null)continue;
            try (BufferedWriter w = writer(dir, key + ".csv")) {
                w.write(HEADER);
                w.newLine();
                for (int i = 0; i < t.matches.length; i++) row(w, t, i, t.matches[i]);
            }
        }
        int written;
        if (alternating) {
            // The two physical results come from different requests. Pair on sensor time
            // before either MP4 file's private time origin is subtracted.
            TreeMap<Long, Integer> events = new TreeMap<>();
            for (Track t : new Track[]{a, b}) for (Frame f : t.matches) {
                if (f != null) {
                    long stamp = f.lens[t.lens].stamp;
                    events.put(stamp, events.containsKey(stamp) ? -2 : t.lens);
                }
            }
            PairCounter pairs = new PairCounter();
            for (Map.Entry<Long, Integer> e : events.entrySet()) pairs.add(e.getValue(), e.getKey());
            written = pairs.count;
            if (written > 0) out.put("pairMinDelayUs", pairs.min / 1000.0)
                    .put("pairMeanDelayUs", pairs.sum / (1000.0 * written))
                    .put("pairMaxDelayUs", pairs.max / 1000.0);
            int unknown = 0, missing = 0;
            for (Frame f : snapshot) {
                if (f.target < 0) unknown++;
                else if (!f.lens[f.target].timed()) missing++;
            }
            out.put("unknownTags", unknown).put("missingTargetTimestamp", missing);
        } else {
            Set<Frame> matched = new HashSet<>(Arrays.asList(a.matches));
            matched.retainAll(new HashSet<>(Arrays.asList(b.matches)));
            matched.remove(null);
            written = matched.size();
        }
        out.put("pairedWritten", written).put("mainUnpaired", a.matched - written)
                .put("ultraUnpaired", b.matched - written);
        if(dir==null)return out;
        try (BufferedWriter w = writer(dir, "camera_results.csv")) {
            w.write(HEADER);
            w.newLine();
            for (Frame f : snapshot) {
                if (f.requested(0) || f.lens[0] != EMPTY) row(w, a, null, f);
                if (f.requested(1) || f.lens[1] != EMPTY) row(w, b, null, f);
            }
        }
        return out;
    }
}
