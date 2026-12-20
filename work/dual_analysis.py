"""Analyse the final dual-camera batch of a probe JSON file.

Run: python dual_analysis.py phone.json
CSV: phone_dual.csv (UTF-8 with BOM). Empty cells mean insufficient data.
Stream measurements use every PTS. Sensor and luma statistics skip five
warm-up results. Positive synchronization offsets mean the wide lens is later.
"""

import argparse
import csv
import json
import math
import statistics
import sys
from pathlib import Path


SKIP = 5
TOLERANCE = 0.04
LENSES = ("main", "wide")


def number(x):
    return type(x) in (int, float) and math.isfinite(x)


def positive(x):
    return number(x) and x > 0


def median(values):
    valid = [x for x in values if number(x)]
    return statistics.median(valid) if valid else None


def p95(values):
    """Inclusive, linearly interpolated quantile, as in PairStats."""
    ordered = sorted(values)
    if not ordered:
        return None
    index = (len(ordered) - 1) * 0.95
    low = int(index)
    return ordered[low] + (index - low) * (ordered[math.ceil(index)] - ordered[low])


def distribution(values, prefix):
    center = median(values)
    absolute = [abs(x) for x in values]
    return {
        prefix + "_median_us": center,
        prefix + "_p95_us": p95(values),
        prefix + "_abs_median_us": median(absolute),
        prefix + "_abs_p95_us": p95(absolute),
        prefix + "_abs_max_us": max(absolute, default=None),
        prefix + "_jitter_p95_us": p95(abs(x - center) for x in values),
    }


def prefixed(row, prefix, fields):
    row.update({prefix + "_" + k: v for k, v in fields.items()})


def rate(times, scale):
    if len(times) >= 2 and times[-1] > times[0]:
        return (len(times) - 1) * scale / (times[-1] - times[0])
    return None


def stream(trial, lens, target):
    """Use presentation order, not encoder delivery order, for time intervals."""
    s = trial.get(lens) or {}
    video = trial.get("kind") == "video"
    w, h = (("w", "h") if lens == "main" else ("ww", "wh"))
    width, height = trial.get(w), trial.get(h)
    size_ok = (s.get("confirmedSize") is True and positive(width) and positive(height)
               and (s.get("width"), s.get("height")) == (width, height))
    frames = s.get("frames") or []
    raw = (s.get("presentationTimeUs") or []) if video else [
        f.get("timestampNs") for f in frames if isinstance(f, dict)]
    scale = 1_000_000 if video else 1_000_000_000
    stamps = [v for v in raw if number(v)]
    ordered = sorted(set(stamps))
    after = ordered[SKIP:]
    steady_gaps=[b-a for a,b in zip(after,after[1:])]
    pic=s.get("decoded") or {}
    reversals = sum(y < x for x, y in zip(stamps, stamps[1:]))
    gaps = [b - a for a, b in zip(ordered, ordered[1:])]
    span = (ordered[-1] - ordered[0]) / scale if gaps else 0
    fps = rate(ordered, scale)
    valid = (len(ordered) >= 2 and len(ordered) == len(raw)
             and s.get("encodedFrames" if video else "received", len(raw)) == len(raw))
    avg_ok = positive(target) and fps is not None and abs(fps / target - 1) <= TOLERANCE + 1e-12
    cadence_ok = bool(gaps) and positive(target) and all(
        abs(d * target / scale - 1) <= TOLERANCE + 1e-12 for d in gaps)
    passed = video and size_ok and valid and span >= 1 and avg_ok
    return {
        "width": s.get("width"), "height": s.get("height"),
        "size_confirmed": size_ok if video else None,
        "frames": len(raw), "unique": len(ordered), "span_s": span,
        "fps": fps, "max_gap_ms": max(gaps) * 1000 / scale if gaps else None,
        "duplicates": len(stamps) - len(ordered), "reversals": reversals,
        "timestamps_valid": valid, "intervals_4pct": cadence_ok,
        "pass": passed if video else None, "keyframes": s.get("keyframes"),
        "post5_fps": rate(after,scale),
        "post5_max_gap_ms": max(steady_gaps)*1000/scale if steady_gaps else None,
        "encoded_bytes":s.get("encodedBytes"),
        "key_pts_us":pic.get("keyPtsUs"),"key_mean":pic.get("meanY"),
        "key_min":pic.get("minY"),"key_max":pic.get("maxY"),
        "key_std":pic.get("stdY"),"decode_error":pic.get("error"),
        "usable":pic.get("usable") if video else s.get("usable"),
        "usable_frames":s.get("usableFrames"),
        "yuv_grid_mean":median(f.get("fullMeanY") for f in frames[SKIP:]),
        "yuv_grid_std":median(f.get("stdY") for f in frames[SKIP:]),
        "encoder": s.get("encoder"), "mime": s.get("mime"),
        "read_errors": s.get("readErrors"),
        "luma_mean_median": median(f.get("meanY") for f in frames[SKIP:] if isinstance(f, dict)),
        "luma_median": median(f.get("medianY") for f in frames[SKIP:] if isinstance(f, dict)),
    }


def sensor_stats(trial, row):
    stats = trial.get("stats") or {}
    all_frames = stats.get("frames") or []
    frames = all_frames[SKIP:]
    pairs = []
    last = (0, 0)
    for f in frames:
        if not isinstance(f, dict) or f.get("paired") is False:
            continue
        times = tuple(f.get(lens + "TimestampNs") for lens in LENSES)
        if all(positive(t) and t > prev for t, prev in zip(times, last)):
            pairs.append(f)
            last = times
    starts, mids = [], []
    for f in pairs:
        start = (f["wideTimestampNs"] - f["mainTimestampNs"]) / 1000
        starts.append(start)
        me, we = (f.get(lens + "ExposureNs") for lens in LENSES)
        ms, ws = (f.get(lens + "RollingSkewNs") for lens in LENSES)
        if positive(me) and positive(we) and all(number(v) and v >= 0 for v in (ms, ws)):
            mids.append(start + (we - me + ws - ms) / 2000)
        elif number(f.get("midUs")):
            mids.append(f["midUs"])
    row.update(completed=len(all_frames), failures=stats.get("failures"), skipped=min(SKIP, len(all_frames)),
               pairs=len(pairs), rejected=len(frames) - len(pairs), mid_pairs=len(mids))
    row.update(distribution(starts, "start"))
    row.update(distribution(mids, "mid"))
    for lens in LENSES:
        values = [f[lens + "TimestampNs"] for f in pairs]
        exposure = [f.get(lens + "ExposureNs") for f in pairs]
        iso = [f.get(lens + "Iso") for f in pairs]
        skew = [f.get(lens + "RollingSkewNs") for f in pairs]
        prefixed(row, lens, {
            "pair_fps": rate(values, 1e9),
            "exposure_ms": median(x / 1e6 for x in exposure if positive(x)),
            "iso": median(x for x in iso if positive(x)),
            "rolling_skew_ms": median(x / 1e6 for x in skew if number(x) and x >= 0),
        })
        if trial.get("kind") == "yuv":
            observed = {f.get("timestampNs") for f in ((trial.get(lens) or {}).get("frames") or [])
                        if isinstance(f, dict)}
            row[lens + "_yuv_matches"] = sum(t in observed for t in values)
        else:
            row[lens + "_yuv_matches"] = None


def analyse(trial):
    row = {k: trial.get(k) for k in ("batch", "index", "taskId", "name", "kind", "program", "routing", "status",
                                     "w", "h", "ww", "wh", "fps","imageVerified","idVerified","identifiedPairs",
                                     "bothStreams","rateMet","targetMainNs","targetWideNs","targetMainIso","targetWideIso",
                                     "baseNs","baseIso","matchedAfterWarmup","checkedAfterWarmup","exposureWarning")}
    for lens in LENSES:
        prefixed(row, lens, stream(trial, lens, row["fps"]))
    video = trial.get("kind") == "video"
    def stamps(l):
        s=trial.get(l) or {}
        return set(s.get('presentationTimeUs') or []) if video else {f.get("timestampNs") for f in s.get("frames",[])}
    a,b=map(stamps,LENSES)
    row["output_pairs"]=len(a & b)
    row["main_only"]=len(a-b)
    row["wide_only"]=len(b-a)
    ok = (trial.get("status") == "ok" and trial.get("imageVerified") is True
          and trial.get("idVerified") is True and all(row[l + "_pass"] for l in LENSES))
    row["video_pass"] = ok if video else None
    row["video_strict_pass"] = (ok and all(row[l + "_intervals_4pct"] for l in LENSES)) if video else None
    sensor_stats(trial, row)
    row["summary"] = trial.get("summary")
    return row


def fmt(v, digits=2):
    return f"{v:.{digits}f}" if number(v) else "-"


def print_table(rows):
    print("视频及 YUV 输出。两路依次为主摄和超广角，均按完整时间戳核算")
    print(" #  规格                         各路 fps      跨度(s)       最长间隔(ms)  视频/严格    测试")
    for n, r in enumerate(rows, 1):
        size = f"{r['w']}x{r['h']}+{r['ww']}x{r['wh']}@{r['fps']}" if r["w"] else "-"
        def both(field):
            return "/".join(fmt(r[l + "_" + field]) for l in LENSES)
        verdict = {None: "-", True: "Y", False: "N"}
        passed = verdict[r["video_pass"]] + "/" + verdict[r["video_strict_pass"]]
        print(f"{n:2}  {size:<27} {both('fps'):<13} {both('span_s'):<13} {both('max_gap_ms'):<15}"
              f" {passed:<7} {r['name']} [{r['status']}]")
    print(f"物理同步。去掉前 {SKIP} 帧，时间差为超广角减主摄，偏差列为有符号中位数/绝对值 P95，单位微秒")
    print(" #  程序       有效/中点  配对 fps       起曝差             中点差             抖动P95   主摄ms/ISO      超广ms/ISO")
    for n, r in enumerate(rows, 1):
        def pair(keys, digits):
            return "/".join(fmt(r[k], d) for k, d in zip(keys, digits))
        fps = pair(("main_pair_fps", "wide_pair_fps"), (2, 2))
        start = pair(("start_median_us", "start_abs_p95_us"), (1, 1))
        mid = pair(("mid_median_us", "mid_abs_p95_us"), (1, 1))
        main = pair(("main_exposure_ms", "main_iso"), (3, 1))
        wide = pair(("wide_exposure_ms", "wide_iso"), (3, 1))
        counts = f"{r['pairs']}/{r['mid_pairs']}"
        print(f"{n:2}  {str(r['program']):<10} {counts:<10} {fps:<14} {start:<18} {mid:<18} "
              f"{fmt(r['start_jitter_p95_us'], 1):<9} {main:<15} {wide}")


def main():
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    parser = argparse.ArgumentParser(description="分析最后一批双摄实测结果")
    parser.add_argument("json_path", type=Path)
    path = parser.parse_args().json_path
    with path.open(encoding="utf-8-sig") as source:
        report = json.load(source)
    dual = [t for t in report.get("trials", []) if isinstance(t, dict) and t.get("dual")]
    if not dual or "batch" not in dual[-1]:
        parser.error("没有带批次编号的双摄测试")
    batch = dual[-1]["batch"]
    rows = [analyse(t) for t in dual if t.get("batch") == batch]
    destination = path.with_name(path.stem + "_dual.csv")
    with destination.open("w", newline="", encoding="utf-8-sig") as output:
        writer = csv.DictWriter(output, fieldnames=list(rows[0]))
        writer.writeheader()
        writer.writerows(rows)
    print(f"批次 {batch}，{len(rows)} 项，CSV {destination}")
    print_table(rows)


if __name__ == "__main__":
    main()
