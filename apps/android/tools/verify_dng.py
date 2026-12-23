"""Offline verifier for RawFrame Bayer DNG / CinemaDNG, Python 3.9+.

python verify_dng.py TAKE --size 4096x3072
python verify_dng.py FRAME.dng TAKE.zip --limit 3 --json
python verify_dng.py TAKE --size 4096x3072 --sequence
python verify_dng.py TILE.dng --cinema --decode
python verify_dng.py PACKED.dng TILE.dng --compare SAME_FRAME_ORIGINAL.dng --json

Default checks read TIFF, EXIF, sample uncompressed data, and check each SOF3
header without decompressing its entropy stream. --decode and --compare use
rawpy/LibRaw to unpack every sensor value. Neither renders nor saves pixels.
Sequence checks cover stored names and nominal timecode, not sensor cadence.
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


def check_sof3(read, start, length, width, height):
    """Inspect one self-contained 10-bit lossless JPEG tile or strip."""
    check(length >= 40 and read(start + length - 2, 2) == b"\xff\xd9", "JPEG 缺少 EOI")
    data = read(start, min(length - 2, 4096))
    check(data[:2] == b"\xff\xd8", "JPEG 缺少 SOI")
    i, components, tables = 2, (), set()
    while i + 4 <= len(data):
        mark, size = struct.unpack_from(">HH", data, i)
        check(2 <= size <= len(data)-i-2, "JPEG 段长错误或头部超过 4 KiB")
        block = data[i+4:i+2+size]
        i += 2 + size
        if mark == 0xffc3:
            check(not components and len(block) == 12, "SOF3 必须为双分量无损 JPEG")
            bits, h, w, n = struct.unpack_from(">BHHB", block)
            check((bits, h, w*2, n) == (10, height, width, 2), "SOF3 位深或尺寸错误")
            components = (block[6], block[9])
            check(components[0] != components[1] and block[7:9] == block[10:12] == b"\x11\x00",
                  "SOF3 分量或采样因子错误")
        elif mark == 0xffc4:
            while block:
                check(len(block) >= 17 and block[0] < 4, "SOF3 的 DC 码表格式错误")
                count = sum(block[1:17])
                check(0 < count <= 11 and 17+count <= len(block), "DC 码表长度异常")
                slots = 1
                for n in block[1:17]:
                    slots = slots * 2 - n
                    check(slots > 0, "DC 码表存在重叠或使用保留位串")
                symbols = block[17:17+count]
                check(len(set(symbols)) == count and max(symbols) <= 10, "DC 差分符号错误")
                tables.add(block[0])
                block = block[17+count:]
        elif mark == 0xffda:
            check(len(block) == 8 and block[0] == 2 and components == (block[1], block[3]),
                  "SOS 的分量顺序异常")
            check(all((t & 15) == 0 and (t >> 4) in tables for t in (block[2], block[4])),
                  "SOS 引用了未定义的码表")
            check(1 <= block[5] <= 7 and block[6:] == b"\0\0", "JPEG 预测器或点变换异常，无法确认无损")
            check(length - i - 2 >= (width * height + 7) // 8, "JPEG 差分数据长度不足")
            return block[5]
        else:
            check(0xffe0 <= mark <= 0xffef or mark in (0xfffe, 0xffdd), "JPEG 含未支持的标记")
    raise ValueError("SOF3 缺少扫描头")


def libraw_samples(f, width, height):
    """Copy sensor codes only. No demosaicing, white balance or color processing."""
    try:
        import rawpy
    except ImportError as exc:
        raise ValueError("完整解码需要 rawpy，请用 python -m pip install rawpy 安装") from exc
    check(width * height <= 64000000 and f.seek(0, 2) <= 256 * 1024 * 1024,
          "完整解码限 6400 万像素、256 MiB 以内的 DNG")
    f.seek(0)
    try:
        with rawpy.imread(f) as image:
            pixels = image.raw_image
            check(pixels.shape == (height, width) and pixels.dtype.name == 'uint16',
                  "LibRaw 没有返回原始尺寸的单通道 Bayer 数据")
            return pixels.copy()
    except Exception as exc:
        raise ValueError(f"LibRaw 解码失败 {exc}") from exc


def load_reference(path):
    with path.open('rb') as fd:
        info = inspect_dng(fd)
        pixels = libraw_samples(fd, info["width"], info["height"])
        return info, pixels


def inspect_dng(f, size=None, cinema=False, decode=False, reference=None):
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
    bits, compression = one(raw, 258), one(raw, 259, 1)
    check((bits, compression) in ((16, 1), (10, 1), (10, 7)) and one(raw, 277, 1) == 1,
          "仅支持未压缩 16/10 位和 SOF3 无损 10 位 Bayer DNG")
    check(one(raw, 266, 1) == one(raw, 339, 1) == one(raw, 284, 1) == 1,
          "只支持从高位开始、单平面、无符号样本")
    cfa = values(raw, 33422)
    check(values(raw, 33421) == (2, 2) and cfa in (
        (0, 1, 1, 2), (1, 0, 2, 1), (1, 2, 0, 1), (2, 1, 1, 0)), "Bayer 排列无效")
    white, black = one(raw, 50717, (1 << bits) - 1), values(raw, 50714, (0,))
    check(0 <= min(black) <= max(black) < white < (1 << bits), "黑白电平异常")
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

    tiled = any(t in raw for t in (322, 323, 324, 325))
    if tiled:
        check(not any(t in raw for t in (273, 278, 279)), "瓦片和条带标签混用")
        check(one(raw, 322) == w, "仅支持与原始图像等宽的瓦片")
        offsets, counts, rows = values(raw, 324), values(raw, 325), one(raw, 323)
    else:
        offsets, counts, rows = values(raw, 273), values(raw, 279), one(raw, 278, h)
    check(all(type(v) is int for v in (rows, w, h, *offsets, *counts)), "条带或瓦片标记必须为整数")
    check(rows > 0 and len(offsets) == len(counts) == math.ceil(h / rows), "条带或瓦片数量异常")
    extra.update(bits=bits, compression=compression, layout='tiles' if tiled else 'strips',
                 segments=len(offsets))
    rowbytes = (w * bits + 7) // 8
    end = 8
    for off, i in sorted((o, i) for i, o in enumerate(offsets)):
        lines = rows if tiled else min(rows, h - i * rows)
        check(0 < counts[i] and off >= end and off + counts[i] <= length, f"数据块 {i} 重叠或截断")
        if compression == 7:
            extra["predictor"] = check_sof3(read, off, counts[i], w, lines)
        else:
            check(counts[i] == lines * rowbytes, f"数据块 {i} 长度错误")
        end = off + counts[i]
    if compression == 7 and not tiled and len(offsets) > 1:
        extra["warning"] = "多条带 SOF3 存在 LibRaw 兼容性风险，请对照原始帧逐像素核验"

    # Sample a grid of complete 2x2 Bayer cells, including both image edges.
    def grid(n):
        return sorted({2 * (i * (n // 2 - 1) // 31) for i in range(32)})

    result = dict(width=w, height=h, bytes=length, raw_bytes=sum(counts),
                  cfa="".join("RGB"[i] for i in cfa), iso=iso,
                  exposure_ms=round(exposure * 1000, 6), black=black, white=white, **extra)
    codes = []
    if decode or reference is not None:
        pixels = libraw_samples(f, w, h)
        result.update(decoded=int(pixels.size), minimum=int(pixels.min()), maximum=int(pixels.max()))
        check(result["maximum"] < 1 << bits, "解码后的数据超过标称位深")
        if reference is not None:
            orig, other = reference
            for key in ("width", "height", "cfa", "white", "black"):
                check(result[key] == orig[key], f"对照帧的 {key} 不一致")
            different, peak = 0, 0
            for y in range(0, h, 128):
                delta = pixels[y:y+128].astype("i4") - other[y:y+128]
                different += int((delta != 0).sum())
                peak = max(peak, int(abs(delta).max()))
            result.update(different_pixels=different, max_abs_error=peak)
        codes = [int(pixels[y, x]) for y0 in grid(h) for y in (y0,y0+1)
                 for x0 in grid(w) for x in (x0,x0+1)]
    elif compression == 1:
        xs = grid(w)
        for y0 in grid(h):
            for y in (y0, y0 + 1):
                row = read(offsets[y // rows] + y % rows * rowbytes, rowbytes)
                for x0 in xs:
                    if bits == 16:
                        codes.extend(struct.unpack_from(order + "HH", row, x0 * 2))
                    else:
                        # MSB-first packed samples irrespective of TIFF header byte order.
                        for x in (x0, x0 + 1):
                            pos, shift = divmod(x * 10, 8)
                            pair = (row[pos] << 8) | row[pos + 1]
                            codes.append((pair >> (6-shift)) & 1023)
    result.update(sampled=len(codes), sample_min=min(codes, default=None), sample_max=max(codes, default=None),
                  distinct=len(set(codes)) if codes else None, above_white=sum(x > white for x in codes) if codes else None)
    return result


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
    parser = argparse.ArgumentParser(description="离线核验 Bayer DNG，默认仅读取无损 JPEG 的头部及边界")
    parser.add_argument("paths", type=Path, nargs="+", help="DNG 文件、目录或 ZIP")
    parser.add_argument("--size", help="要求的尺寸，如 4096x3072")
    parser.add_argument("--limit", type=int, default=0, help="每个输入最多检查多少帧，默认全部")
    parser.add_argument("--json", action="store_true", help="每帧输出一行 JSON")
    parser.add_argument("--decode", action="store_true", help="用 rawpy/LibRaw 完整解码每个输入帧")
    parser.add_argument("--compare", type=Path, help="用 rawpy 将每个输入的 Bayer 值与同一曝光的原始 DNG 逐像素对比")
    parser.add_argument("--cinema", action="store_true", help="核验 CinemaDNG 标称帧率、时码和卷名")
    parser.add_argument("--sequence", action="store_true",
                        help="含 --cinema，按目录核验从 000000 和 00:00:00:00 开始的序号和时码")
    args = parser.parse_args()
    if args.limit < 0:
        parser.error("--limit 不能为负数")
    try:
        reference = load_reference(args.compare) if args.compare else None
    except (ValueError, OSError, RuntimeError, struct.error) as err:
        parser.error(f"无法读取对照帧 {err}")
    failed = False
    state = {}
    for path in args.paths:
        name = str(path)
        try:
            count = 0
            for name, f in frames(path):
                info = inspect_dng(f, args.size, args.cinema or args.sequence,
                                   decode=args.decode, reference=reference)
                if args.sequence:
                    check_sequence(name, info, state)
                if args.json:
                    print(json.dumps(dict(file=name, **info)))
                else:
                    fields = [name, "{width}x{height} {cfa} ISO {iso} {exposure_ms} ms "
                              "black={black} white={white} bits={bits} {layout}={segments}".format(**info)]
                    if info['compression'] == 7:
                        fields.append("SOF3")
                    if info['sampled']:
                        fields.append("samples={sampled} range={sample_min}..{sample_max} "
                                      "unique={distinct} above_white={above_white}".format(**info))
                    else:
                        fields.append("仅检查 JPEG 结构，未解码")
                    if "fps" in info:
                        fields.append("{fps} fps {timecode} reel={reel}".format(**info))
                    if "decoded" in info:
                        fields.append("decoded={decoded} range={minimum}..{maximum}".format(**info))
                    if reference is not None:
                        fields.append("different_pixels={different_pixels} max_abs_error={max_abs_error}".format(**info))
                    if "warning" in info:
                        fields.append(info["warning"])
                    print(*fields)
                if info.get("different_pixels"):
                    failed = True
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
