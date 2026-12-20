"""检查导入的双摄素材。运行 python check_take.py Take_… [--ffprobe 可执行文件路径]。

仅需 Python 3.8+ 和 ffprobe。解码两条视频读取实际帧 PTS，重建同目录的 pairs.csv。
返回码 0 表示文件及元数据一致，1 表示检查不通过，2 表示无法读取或执行。
同步差以超广角减主摄为正方向。差值源自设备元数据，不能替代光学同步测量。
"""

import argparse
import csv
import json
import math
import statistics
import subprocess
import sys
from collections import Counter, defaultdict
from fractions import Fraction
from pathlib import Path


TRACKS = {"main": ("主摄", 2), "ultra": ("超广角", 4)}
FIELDS = ("frame_index", "mp4_pts_us", "source_pts_us", "frame_number", "physical_id",
          "sensor_timestamp_ns", "exposure_ns", "iso", "rolling_shutter_skew_ns")
PAIR_FIELDS = ("frame_number", "status", "source_delta_us", "start_delta_us", "center_delta_us")
DETAILS = ("frame_index", "source_pts_us", "mp4_pts_us", "decoded_pts_us", "pts_error_us",
           "sensor_timestamp_ns", "exposure_ns", "iso", "rolling_shutter_skew_ns", "gap_us")
NOMINAL_US = 1_000_000 / 30


def integer(x):
    try:
        return int(x)
    except (TypeError, ValueError):
        return None


def fmt(x, digits=3):
    return "—" if x is None else f"{x:.{digits}f}"


def find_log(obj):
    """Locate FrameLog.save() metadata even when nested in a take manifest."""
    if isinstance(obj, dict):
        if "mainMatched" in obj and "ultraMatched" in obj:
            return obj
        for child in obj.values():
            log = find_log(child)
            if log is not None:
                return log
    return None


def probe(path, executable):
    cmd = [executable, "-v", "error", "-select_streams", "v:0", "-count_frames",
           "-show_frames", "-show_entries",
           "stream=codec_name,width,height,time_base,nb_frames,nb_read_frames:frame=pts",
           "-of", "json", str(path)]
    proc = subprocess.run(cmd, capture_output=True, stdin=subprocess.DEVNULL)
    errors = proc.stderr.decode("utf-8", "replace").strip()
    if proc.returncode:
        raise ValueError(f"{path.name} 读取失败，{errors[:500]}")
    data = json.loads(proc.stdout)
    if not data.get("streams"):
        raise ValueError(f"{path.name} 缺少视频轨道")
    stream = data["streams"][0]
    tick_us = float(Fraction(stream["time_base"]) * 1_000_000)
    if tick_us <= 0:
        raise ValueError(f"{path.name} 视频时基无效")
    ticks = (integer(f.get("pts")) for f in data.get("frames", []))
    pts = [None if t is None else t * tick_us for t in ticks]
    return stream, pts, min(1000.0, tick_us + 1.0), errors


def read_rows(path):
    with path.open(encoding="utf-8-sig", newline="") as src:
        reader = csv.DictReader(src)
        missing = set(FIELDS) - set(reader.fieldnames or ())
        if missing:
            raise ValueError(f"{path.name} 缺少列 {', '.join(sorted(missing))}")
        return [{k: integer(row.get(k)) for k in FIELDS} for row in reader]


def android_mux_timeline(rows, pts, time_base):
    """Replay the Android MPEG4Writer stts clock, only for a complete, unique timeline.

    https://android.googlesource.com/platform/frameworks/av/+/refs/heads/main/media/libstagefright/MPEG4Writer.cpp#4154
    The muxer can reuse the previous duration when the correction is under 100 µs.
    This is a duration rule, not an absolute bound on the muxed PTS error.
    """
    base = Fraction(time_base)
    if base.numerator != 1 or len(rows) != len(pts) or len(pts) < 2:
        return None
    scale = base.denominator
    original = [r["mp4_pts_us"] for r in rows]
    if original[0] != 0 or any(x is None for x in original + pts):
        return None
    if any(i != r["frame_index"] for i, r in enumerate(rows)):
        return None
    separation = min(min(t - s for s, t in zip(seq, seq[1:])) for seq in (original, pts))
    if separation <= 0:
        return None
    # Never accept a different frame, even if an unusual clock drifts over a long take.
    if max(abs(a - b) for a, b in zip(pts, original)) >= min(separation, NOMINAL_US) / 8:
        return None
    timeline = [0.0]
    previous, duration, ticks = 0, 0, 0
    for point in original[1:]:
        current = (point * scale + 500_000) // 1_000_000
        step = current - previous
        correction = (duration - step) * 1_000_000 + scale // 2
        # C++ integer division truncates towards zero, including on negative inputs.
        adjust = (1 if correction >= 0 else -1) * (abs(correction) // scale)
        if duration and step != duration and abs(adjust) < 100:
            point += adjust
            step = duration
        ticks += step
        timeline.append(ticks * 1_000_000 / scale)
        duration = step
        previous = (point * scale + 500_000) // 1_000_000
    # Only switch to this model when *every* actual PTS agrees on the exact tick.
    if any(abs(a - b) > 1e-4 for a, b in zip(timeline, pts)):
        return None
    return timeline


def repeated(values):
    return sum(n - 1 for x, n in Counter(values).items() if x is not None)


def inspect_track(root, key, log, executable, issues, manifest):
    label, camera = TRACKS[key]
    stream, pts, tolerance, decode_error = probe(root / (key + ".mp4"), executable)
    rows = read_rows(root / (key + ".csv"))
    n = len(pts)
    mux_timeline = android_mux_timeline(rows, pts, stream["time_base"])

    def warn(message):
        issues.append(f"{label}  {message}")

    codec = stream.get("codec_name")
    size = (stream.get("width"), stream.get("height"))
    if codec != "hevc" or size != (3840, 2160):
        warn("期望 HEVC 3840×2160")
    if decode_error:
        warn("ffprobe 解码报错 " + decode_error[:300])
    if n == 0 or len(rows) != n:
        warn(f"解码 {n} 帧，CSV {len(rows)} 行")
    for field in ("nb_frames", "nb_read_frames"):
        if integer(stream.get(field)) not in (None, n):
            warn(f"{field} 与解码帧数不符")
    if log.get(key + "Frames", n) != n:
        warn("take.json 帧数与视频不符")
    device_check = manifest.get(key) or {}
    if any(device_check.get(k, n) != n for k in ("written", "frames")):
        warn("手机端记录的写入或抽取帧数与解码帧数不符")
    if device_check.get("valid") is False:
        warn("手机端视频轨道检查未通过")
    if device_check.get("texture") is False:
        warn("手机端抽帧未确认纹理，需查看画面是否空白或场景对比度低")
    if any(t is None for t in pts):
        warn(f"缺少 {pts.count(None)} 个视频帧 PTS")
    gaps = [b - a for a, b in zip(pts, pts[1:]) if a is not None and b is not None]
    fps = ((n - 1) * 1e6 / (pts[-1] - pts[0])
           if n > 1 and len(gaps) == n - 1 and pts[-1] > pts[0] else None)
    long_gaps = [g for g in gaps if g > 1.5 * NOMINAL_US]
    dropped = sum(math.floor(g / NOMINAL_US + 0.5) - 1 for g in long_gaps)
    if any(g <= 0 for g in gaps):
        warn(f"解码 PTS 重复 {repeated(pts)} 次，倒退 {sum(g < 0 for g in gaps)} 次")
    if fps is None or abs(fps - 30) > 1.2:
        warn("无法核实 30 fps 或平均帧率偏离目标超过 4%")
    if long_gaps:
        warn(f"间隔超过 50 ms 共 {len(long_gaps)} 次，按 30 fps 估算缺 {dropped} 帧")

    source = [r["source_pts_us"] for r in rows]
    valid_source = [v for v in source if v is not None]
    if len(source) != len(valid_source):
        warn(f"缺少 {source.count(None)} 个源 PTS")
    source_counts = Counter(source)
    sensor_counts = Counter(r["sensor_timestamp_ns"] for r in rows)
    reversals = sum(b < a for a, b in zip(valid_source, valid_source[1:]))
    if reversals or repeated(source):
        warn(f"源 PTS 重复 {repeated(source)} 次，倒退 {reversals} 次")
    if source and log.get(key + "FirstPtsUs", source[0]) != source[0]:
        warn("take.json 首个源 PTS 与 CSV 不符")
    indices = Counter(r["frame_index"] for r in rows)
    numbers = Counter(r["frame_number"] for r in rows)
    duplicates = repeated(numbers.elements())
    if duplicates:
        warn(f"重复的相机帧号共 {duplicates} 次，已排除歧义配对")
    if any(i != r["frame_index"] for i, r in enumerate(rows)):
        warn(f"CSV 索引缺失、重复或乱序，重复 {repeated(indices.elements())} 次")
    offset = integer(log.get(key + "OffsetNs"))
    gate = integer(log.get("matchToleranceNs")) or 2000
    if offset is None and log.get(key + "Matched", 0):
        warn("缺少源时间到传感器时间的偏移量，无法复核匹配误差")
    errors, invalid = [], Counter()
    for r in rows:
        i, f = r["frame_index"], r["frame_number"]
        stamp, raw, local = r["sensor_timestamp_ns"], r["source_pts_us"], r["mp4_pts_us"]
        in_file = i is not None and 0 <= i < n and indices[i] == 1
        actual = pts[i] if in_file else None
        gap = actual - pts[i - 1] if actual is not None and i and pts[i - 1] is not None else None
        diff = actual - local if actual is not None and local is not None else None
        if diff is not None:
            errors.append(abs(diff))
        r.update(decoded_pts_us=actual, pts_error_us=diff, gap_us=gap)
        if not in_file or diff is None or (mux_timeline is None and abs(diff) > tolerance):
            reason = "mp4_pts_mismatch"
        elif source[0] is None or raw is None or raw - source[0] != local or source_counts[raw] != 1:
            reason = "source_pts_mismatch"
        elif f is None or f < 0 or stamp is None or stamp <= 0:
            reason = "unmatched"
        elif numbers[f] > 1:
            reason = "duplicate_frame_number"
        elif sensor_counts[stamp] > 1:
            reason = "duplicate_sensor_timestamp"
        elif r["physical_id"] != camera:
            reason = "physical_id_mismatch"
        elif offset is not None and abs(stamp - 1000 * raw - offset) > gate:
            reason = "sensor_pts_mismatch"
        else:
            reason = ""
        r["reason"] = reason
        if reason:
            invalid[reason] += 1
    matched = len(rows) - sum(invalid.values())
    if invalid:
        warn("排除 " + ", ".join(f"{reason}={count}" for reason, count in invalid.items()))
    if log.get(key + "Matched", matched) != matched:
        warn(f"take.json 报告匹配 {log[key + 'Matched']} 帧，复核通过 {matched} 帧")
    if repeated(r["sensor_timestamp_ns"] for r in rows):
        warn("CSV 中存在重复传感器时间戳")
    valid = [r for r in rows if not r["reason"]]
    frame_ids = [r["frame_number"] for r in valid]
    if any(b <= a for a, b in zip(frame_ids, frame_ids[1:])):
        warn("相机帧号出现倒退，需核实物理元数据配对")
    for field, unit, k in (("exposure_ns", "ms", 1e6), ("iso", "ISO", 1)):
        values = [r[field] / k for r in valid if (r[field] or 0) > 0]
        if len(values) != matched:
            warn(f"{field} 缺失或无效 {matched - len(values)} 帧")
        if values:
            metric = "曝光时间" if field == "exposure_ns" else "感光度"
            print(f"{label} {metric}  中位 {statistics.median(values):g}，范围 {min(values):g}–{max(values):g} {unit}")
    ratio = matched / n if n else 0
    worst = max(errors, default=None)
    print(f"{label} {codec} {size[0]}×{size[1]}，解码 {n} 帧，CSV 有效匹配 {matched}/{n} ({ratio:.2%})")
    print(f"  {fmt(fps)} fps，最长间隔 {fmt(max(gaps) / 1000 if gaps else None)} ms，"
          f"估算缺 {dropped} 帧，原始封装偏差最大 {fmt(worst)} µs")
    if mux_timeline is not None:
        print(f"  时基 {stream['time_base']}，Android 封装时序逐帧核对 {n}/{n}，残差 0 个时钟刻度")
    else:
        print(f"  时基 {stream['time_base']}，直接核对 PTS，容差 {tolerance:.3f} µs")
    return rows


def pair_rows(tracks):
    """Outer join by unique camera request number, never by track index."""
    groups = defaultdict(dict)
    excluded = []
    for key, rows in tracks.items():
        for r in rows:
            if r["reason"]:
                excluded.append((r["frame_number"], key + "_" + r["reason"], {key: r}))
            else:
                groups[r["frame_number"]][key] = r
    ordered = [(n, "paired" if len(g) == 2 else next(iter(g)) + "_only", g)
               for n, g in sorted(groups.items())]
    for number, status, group in ordered + excluded:
        out = {"frame_number": number, "status": status}
        for key, r in group.items():
            for col in DETAILS:
                value = r[col]
                out[key + "_" + col] = round(value, 6) if isinstance(value, float) else value
        if status == "paired":
            a, b = group["main"], group["ultra"]
            out["source_delta_us"] = b["source_pts_us"] - a["source_pts_us"]
            dt = b["sensor_timestamp_ns"] - a["sensor_timestamp_ns"]
            out["start_delta_us"] = dt / 1000
            if all((r["exposure_ns"] or 0) > 0 and r["rolling_shutter_skew_ns"] is not None
                   and r["rolling_shutter_skew_ns"] >= 0 for r in (a, b)):
                out["center_delta_us"] = (2 * dt + b["exposure_ns"] - a["exposure_ns"]
                                          + b["rolling_shutter_skew_ns"] - a["rolling_shutter_skew_ns"]) / 2000
        yield out


def describe(label, values):
    if not values:
        print(f"{label}  无有效数据")
        return
    absolute = sorted(abs(x) for x in values)
    p = 0.95 * (len(values) - 1)
    a, b = absolute[int(p)], absolute[math.ceil(p)]
    p95 = a + (p - int(p)) * (b - a)
    print(f"{label}  {len(values)} 对，中位 {statistics.median(values):.3f} µs，"
          f"绝对差 P95 {p95:.3f} µs，最大 {absolute[-1]:.3f} µs")


def check(root, executable):
    missing = [name for name in ("main.mp4", "ultra.mp4", "main.csv", "ultra.csv", "take.json")
               if not (root / name).is_file()]
    if missing:
        raise ValueError("缺少文件 " + ", ".join(missing))
    manifest = json.loads((root / "take.json").read_text(encoding="utf-8-sig"))
    if not isinstance(manifest, dict):
        raise ValueError("take.json 顶层应为对象")
    log = find_log(manifest) or {}
    issues = []
    if manifest.get("usable") is False or manifest.get("state", "complete") != "complete":
        issues.append("手机端记录未通过检查，" + str(manifest.get("problem", manifest.get("state"))))
    if log.get("failures") or log.get("metadataErrors"):
        issues.append(f"手机端拍摄请求失败 {log.get('failures', 0)} 次，元数据错误 {log.get('metadataErrors', 0)} 次")
    if not log:
        issues.append("take.json 中没有可复核的逐帧统计")
    tracks = {k: inspect_track(root, k, log, executable, issues, manifest) for k in TRACKS}
    target = root / "pairs.csv"
    cols = list(PAIR_FIELDS) + [k + "_" + field for k in TRACKS for field in DETAILS]
    source, start, center = [], [], []
    counts = Counter()
    with target.open("w", encoding="utf-8-sig", newline="") as dst:
        writer = csv.DictWriter(dst, fieldnames=cols)
        writer.writeheader()
        for row in pair_rows(tracks):
            writer.writerow(row)
            counts[row["status"]] += 1
            if row["status"] == "paired":
                source.append(row["source_delta_us"])
                start.append(row["start_delta_us"])
                if "center_delta_us" in row:
                    center.append(row["center_delta_us"])
    if not source:
        issues.append("未找到两路均有效且帧号相同的记录")
    if log.get("pairedWritten", len(source)) != len(source):
        issues.append("配对数与 take.json 不符")
    if len(center) < len(source):
        issues.append(f"缺少计算中心行时差的曝光或滚动快门数据 {len(source) - len(center)} 对")
    if counts["main_only"] or counts["ultra_only"]:
        issues.append(f"未成对的相机帧号，主摄 {counts['main_only']} 个，超广角 {counts['ultra_only']} 个")
    if any(abs(x) > 2 for x in source):
        issues.append(f"源 PTS 相差超过 2 µs 的配对共 {sum(abs(x) > 2 for x in source)} 对，请核对时基及拍摄偏差")
    print(f"同帧号配对 {len(source)} 对，源 PTS 完全一致 {source.count(0)} 对。正值表示超广角较晚。")
    describe("源 PTS 差", source)
    describe("报告的起曝差", start)
    describe("估算的中心行曝光中点差", center)
    print("时间戳相等不能证明光学同步。估算掉帧数仅基于 30 fps 的时间间隔。")
    for issue in issues:
        print("注意  " + issue)
    print(("存在需核查的项目" if issues else "文件与逐帧记录一致") + f"。结果见 {target}")
    return int(bool(issues))


def main():
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    parser = argparse.ArgumentParser(description="核验双摄素材，生成或覆盖该素材目录的 pairs.csv")
    parser.add_argument("take", type=Path, help="已导入电脑的 Take_… 目录")
    parser.add_argument("--ffprobe", default="ffprobe", help="ffprobe 可执行文件路径")
    args = parser.parse_args()
    try:
        return check(args.take.resolve(), args.ffprobe)
    except (OSError, ValueError, ZeroDivisionError, KeyError, csv.Error, subprocess.SubprocessError) as e:
        parser.exit(2, f"核验中断  {e}\n")


if __name__ == "__main__":
    sys.exit(main())
