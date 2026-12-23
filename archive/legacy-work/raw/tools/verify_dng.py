"""Offline spot-check for uncompressed Bayer DNG / CinemaDNG, Python 3.9+.

python verify_dng.py TAKE --size 4096x3072
python verify_dng.py FRAME.dng TAKE.zip --limit 3 --json
python verify_dng.py TAKE --size 4096x3072 --sequence

Checks structure, exposure and sampled raw codes. Sequence checks cover stored
names and nominal timecode, not sensor cadence. No pixels are rendered or saved.
"""
import argparse
import io
import json
import math
from pathlib import Path
import re
import struct
import sys
import zipfile


def check(ok, message):
    if not ok:
        raise ValueError(message)


def inspect_dng(f, size=None, cinema=False):
    length = f.seek(0, 2)

    def read(offset, count):
        check(0 <= offset <= offset + count <= length, "文件截断或偏移越界")
        f.seek(offset)
        data = f.read(count)
        check(len(data) == count, "数据不足")
        return data

    order = {b"II": "<", b"MM": ">"}.get(read(0, 2))
    check(order and read(2, 2) == struct.pack(order + "H", 42), "缺少经典 TIFF 文件头")

    def unpack(fmt, buf):
        return struct.unpack(order + fmt, buf)

    def values(tags, tag, default=()):
        if tag not in tags:
            return default
        kind, n, field = tags[tag]
        fmt = {1: "B", 2: "B", 3: "H", 4: "I", 5: "II", 7: "B", 9: "i", 10: "ii", 13: "I"}.get(kind)
        check(fmt and 0 < n <= 65536, f"标签 {tag} 类型或长度异常")
        total = struct.calcsize(order + fmt) * n
        data = field[:total] if total <= 4 else read(unpack("I", field)[0], total)
        numbers = unpack(str(n * len(fmt)) + fmt[0], data)
        if len(fmt) == 2:
            check(all(numbers[1::2]), f"标签 {tag} 分母为零")
            return tuple(a / b for a, b in zip(numbers[::2], numbers[1::2]))
        return numbers

    def one(tags, tag, default=0):
        return values(tags, tag, (default,))[0]

    def ifd(pos):
        n, = unpack("H", read(pos, 2))
        check(0 < n <= 4096, "IFD 长度异常")
        block = read(pos + 2, 12 * n + 4)
        entries = struct.iter_unpack(order + "HHI4s", block[:-4])
        return {t: (k, c, b) for t, k, c, b in entries}, unpack("I", block[-4:])[0]

    pending = [unpack("I", read(4, 4))[0]]
    images = []
    seen = set()
    while pending:
        pos = pending.pop()
        if not pos or pos in seen:
            continue
        check(len(seen) < 32, "IFD 数量异常")
        seen.add(pos)
        tags, nxt = ifd(pos)
        images.append(tags)
        children = values(tags, 330)
        check(len(children) <= 32, "子 IFD 数量异常")
        pending.extend([nxt, *children])
    check(images and len(values(images[0], 50706)) == 4, "缺少 DNGVersion")
    raw = next((t for t in images if one(t, 262) == 32803), None)
    check(raw, "缺少 CFA 原始图像")
    w, h = one(raw, 256), one(raw, 257)
    check(2 <= w <= 65536 and 2 <= h <= 65536, "尺寸无效")
    check(not size or size == f"{w}x{h}", f"实际尺寸 {w}x{h}，要求 {size}")
    check(one(raw, 258) == 16 and one(raw, 259, 1) == 1 and one(raw, 277, 1) == 1,
          "仅支持每像素一个未压缩 16 位样本")
    cfa = values(raw, 33422)
    check(values(raw, 33421) == (2, 2) and cfa in (
        (0, 1, 1, 2), (1, 0, 2, 1), (1, 2, 0, 1), (2, 1, 1, 0)), "Bayer 排列无效")
    white, black = one(raw, 50717, 65535), values(raw, 50714, (0,))
    check(0 <= min(black) <= max(black) < white <= 65535, "黑白电平异常")
    meta = {**images[0], **raw}
    exif = one(meta, 34665)
    if exif:
        meta.update(ifd(exif)[0])
    exposure = one(meta, 33434)
    iso = one(meta, 34867) or one(meta, 34855)
    check(exposure > 0 and iso > 0, "缺少有效的曝光时间或 ISO")

    extra = {}
    if cinema:
        root = images[0]
        check(root.get(51044, ())[:2] == (10, 1), "FrameRate 必须为单个 SRATIONAL")
        fps = one(root, 51044)
        check(fps in (24, 25, 30), f"不支持的标称帧率 {fps}")
        check(root.get(51043, ())[:2] == (1, 8), "TimeCodes 必须为 8 字节 BYTE")
        tc = values(root, 51043)
        check(not tc[0] & 0x40, "仅支持非丢帧时码")
        # SMPTE non-drop timecode, FF SS MM HH followed by four user bytes.
        parts = []
        for byte, mask, limit in zip(tc, (63, 127, 127, 63), (fps, 60, 60, 24)):
            tens, units = divmod(byte & mask, 16)
            n = tens * 10 + units
            check(units < 10 and n < limit, "TimeCodes BCD 或取值异常")
            parts.append(f"{n:02d}")
        check(root.get(51081, (0,))[0] == 2, "ReelName 必须为 ASCII")
        reel = bytes(values(root, 51081)).decode("ascii")
        check(reel.endswith("\0") and reel[:-1].strip() and reel[:-1].isprintable(),
              "ReelName 必须有名称及结尾 NUL")
        extra = dict(fps=int(fps), timecode=":".join(reversed(parts)), reel=reel[:-1])

    offsets, counts = values(raw, 273), values(raw, 279)
    rows = one(raw, 278, h)
    check(rows > 0 and len(offsets) == len(counts) == math.ceil(h / rows), "条带数量异常")
    end = 8
    for off, i in sorted((o, i) for i, o in enumerate(offsets)):
        check(counts[i] == min(rows, h - i * rows) * w * 2, f"条带 {i} 长度错误")
        check(off >= end and off + counts[i] <= length, f"条带 {i} 重叠或截断")
        end = off + counts[i]

    # Sample a grid of complete 2x2 Bayer cells, including both image edges.
    def grid(n):
        return sorted({2 * (i * (n // 2 - 1) // 31) for i in range(32)})

    codes = []
    for y0 in grid(h):
        for y in (y0, y0 + 1):
            row = read(offsets[y // rows] + y % rows * w * 2, w * 2)
            for x in grid(w):
                codes.extend(struct.unpack_from(order + "HH", row, x * 2))
    return dict(width=w, height=h, bytes=length, raw_bytes=sum(counts),
                cfa="".join("RGB"[i] for i in cfa), iso=iso,
                exposure_ms=round(exposure * 1000, 6), black=black, white=white,
                sampled=len(codes), sample_min=min(codes), sample_max=max(codes),
                distinct=len(set(codes)), above_white=sum(x > white for x in codes), **extra)


def check_sequence(name, info, state):
    path = Path(name)
    index, fps, reel = state.get(path.parent, (0, info["fps"], info["reel"]))
    check((fps, reel) == (info["fps"], info["reel"]), "同目录帧率或卷名发生变化")
    m = re.search(r"(?:^|[^0-9])([0-9]{6})$", path.stem) or re.match(r"([0-9]{6})(?![0-9])", path.stem)
    check(m and int(m[1]) == index, f"预期文件序号 {index:06d}")
    seconds, frame = divmod(index, fps)
    minutes, second = divmod(seconds, 60)
    hour, minute = divmod(minutes, 60)
    expected = f"{hour % 24:02d}:{minute:02d}:{second:02d}:{frame:02d}"
    check(info["timecode"] == expected, f"预期时码 {expected}，实际 {info['timecode']}")
    state[path.parent] = index + 1, fps, reel


def frames(path):
    files = sorted(p for p in path.rglob("*") if p.suffix.lower() in (".dng", ".zip")
                   and p.is_file()) if path.is_dir() else [path]
    for p in files:
        if p.suffix.lower() == ".zip":
            with zipfile.ZipFile(p) as z:
                for entry in sorted(z.infolist(), key=lambda item: item.filename):
                    if entry.filename.lower().endswith(".dng"):
                        check(entry.file_size <= 256 * 1024 * 1024, "ZIP 单帧超过 256 MiB")
                        with io.BytesIO(z.read(entry)) as stream:
                            yield f"{p}/{entry.filename}", stream
        else:
            with p.open("rb") as stream:
                yield str(p), stream


def main():
    parser = argparse.ArgumentParser(description="离线核验 Android Bayer DNG 帧，无第三方依赖")
    parser.add_argument("paths", type=Path, nargs="+", help="DNG 文件、目录或 ZIP")
    parser.add_argument("--size", help="要求的尺寸，如 4096x3072")
    parser.add_argument("--limit", type=int, default=0, help="每个输入最多检查多少帧，默认全部")
    parser.add_argument("--json", action="store_true", help="每帧输出一行 JSON")
    parser.add_argument("--cinema", action="store_true", help="核验 CinemaDNG 标称帧率、时码和卷名")
    parser.add_argument("--sequence", action="store_true",
                        help="含 --cinema，按目录核验从 000000 和 00:00:00:00 开始的序号和时码")
    args = parser.parse_args()
    if args.limit < 0:
        parser.error("--limit 不能为负数")
    failed = False
    state = {}
    for path in args.paths:
        name = str(path)
        try:
            count = 0
            for name, f in frames(path):
                info = inspect_dng(f, args.size, args.cinema or args.sequence)
                if args.sequence:
                    check_sequence(name, info, state)
                if args.json:
                    print(json.dumps(dict(file=name, **info)))
                else:
                    print(name, "{width}x{height} {cfa} ISO {iso} {exposure_ms} ms "
                          "black={black} white={white} samples={sampled} "
                          "range={sample_min}..{sample_max} unique={distinct} "
                          "above_white={above_white}".format(**info),
                          "{fps} fps {timecode} reel={reel}".format(**info) if "fps" in info else "")
                count += 1
                if count == args.limit:
                    break
            check(count, "未找到 DNG")
        except (ValueError, OSError, RuntimeError, struct.error, zipfile.BadZipFile) as err:
            print(f"FAIL {name} — {err}", file=sys.stderr)
            failed = True
    return int(failed)


if __name__ == "__main__":
    sys.exit(main())
