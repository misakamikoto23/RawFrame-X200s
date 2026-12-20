"""Select and copy a RawFrame take via USB or check a local take. Python 3.9+."""
import argparse
import csv
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
from verify_dng import inspect_dng, check_sequence

BASE = "/sdcard/Android/media/lab.x200s.raw/RawFrame/"
NAME = re.compile(r"RF_[0-9]{8}_[0-9]{6}_[0-9]{3}")
HERE = Path(__file__).resolve().parent

def require(ok, msg):
    if not ok:
        raise ValueError(msg)

def inspect_take(folder):
    summary = json.loads((folder / 'take.json').read_text(encoding='utf8'))
    reel = summary['reel']
    require(NAME.fullmatch(reel), "卷名异常")
    rate = int(summary['nominalFps'])
    count = int(summary['frames'])
    require(0 < count <= 999999 and rate in (24, 30), "帧数或速率异常")
    with (folder / 'frames.csv').open(encoding='utf-8-sig', newline='') as f:
        rows = list(csv.DictReader(f))
    files = sorted(p for p in folder.iterdir() if p.suffix.lower() == '.dng')
    require(len(files) == count == len(rows), "DNG 数量、逐帧表和摘要不一致")
    prev, first, gaps, state = None, int(rows[0]['sensor_ns']), 0, {}
    for n, (row, file) in enumerate(zip(rows, files)):
        want = f'{reel}_{n:06d}.dng'
        require(file.name == want == row['file'] and int(row['index']) == n, "帧名不连续，应为 " + want)
        require(file.stat().st_size == int(row['bytes']) == 25169920, "文件长度异常 " + want)
        with file.open('rb') as fd:
            meta = inspect_dng(fd, "4096x3072", True)
        check_sequence(str(file), meta, state)
        require(meta['fps'] == rate == int(row['nominal_fps']) and meta['reel'] == reel, "帧率或卷名不同 " + want)
        require(meta['iso'] == int(row['iso']) and abs(meta['exposure_ms'] * 1e6 - int(row['exposure_ns'])) <= 1, "曝光信息不同 " + want)
        stamp = int(row['sensor_ns'])
        dt = 0 if prev is None else stamp - prev
        require(int(row['relative_ns']) == stamp-first and int(row['interval_ns']) == dt and
                (n == 0 or dt > 0), "时间戳异常 " + want)
        if dt > 1.5e9 / rate:
            gaps += 1
        prev = stamp
        if (n+1) % 50 == 0:
            print(f"已检查 {n+1}/{count}", flush=True)
    require(first == int(summary['firstNs']) and prev == int(summary['lastNs']), "首末时间戳不符")
    fps = (count-1)*1e9/(prev-first) if count > 1 else 0
    print(f"{reel}    {count} 帧    标称 {rate} fps    实际 {fps:.3f} fps    长间隔 {gaps} 次")
    if gaps or summary.get('skipped') or summary.get('note'):
        print("文件核验完成，录制存在提示。", summary.get('note', ''), "跳过帧数", summary.get('skipped', 0))
    else:
        print("帧号、时码、文件长度、曝光与传感器时间表核验通过。")
    return count

def copy_take(options):
    adblink = options.adb or shutil.which('adb')
    if not adblink:
        for candidate in [HERE / 'platform-tools' / 'adb.exe', HERE / 'adb.exe',
                          HERE.parent.parent / 'work/sdk/adb/platform-tools/adb.exe',
                          Path(os.environ.get('LOCALAPPDATA', '.')) / 'Android/sdk/platform-tools/adb.exe']:
            if candidate.is_file():
                adblink = str(candidate)
                break
    require(adblink, "未找到 adb。请把 Android SDK 的 platform-tools 文件夹放到脚本旁，或使用 --adb 指定 adb.exe 路径。")
    cmd = [str(adblink)]
    if options.serial:
        cmd += ['-s', options.serial]
    def shell(*args):
        return subprocess.check_output(cmd + ['shell', *args], encoding='utf8', errors='replace')
    names = sorted([s.strip() for s in shell('ls', '-1', BASE).splitlines() if NAME.fullmatch(s.strip())], reverse=True)
    require(names, "未找到原帧素材，请先完成录制。")
    available = []
    for name in names:
        try:
            info = json.loads(shell("cat", BASE + name + '/take.json'))
            if info.get('reel') != name or not 0 < int(info['frames']) <= 999999:
                continue
            size = int(info["frames"]) * 25169920
            available.append((name,size))
            print(f"{len(available):2d}   {name}   {info['frames']} 帧    {info['nominalFps']} fps    {size/2**30:.2f} GiB")
        except (ValueError, KeyError, subprocess.CalledProcessError):
            print("跳过未完成的片段", name)
    require(available, "没有可以复制的已结束片段。")
    if options.list:
        return
    answer = input("输入要复制的序号，直接回车可退出  ").strip()
    if not answer:
        return
    index = int(answer) - 1
    require(0 <= index < len(available), "无效序号")
    name, size = available[index]
    target = options.output.resolve()
    target.mkdir(parents=True, exist_ok=True)
    folder = target / name
    require(not folder.exists(), "同名目录已存在，请更换保存目录或使用 --check 直接核验。")
    require(shutil.disk_usage(target).free > size + 256*1024*1024, "电脑空间不足")
    folder.mkdir()
    print("保存至", folder)
    for pattern in ["take.json", "frames.csv"]:
        subprocess.run(cmd + ['pull', BASE+name+'/'+pattern, str(folder / pattern)], check=True)
    metadata = json.loads((folder/'take.json').read_text(encoding='utf8'))
    require(int(metadata['frames']) * 25169920 == size and metadata['reel'] == name, "片段已变化")
    # Only pull the expected names of the selected clip, in bounded batches.
    for n in range(0,int(metadata['frames']),32):
        parts = [BASE+name+'/'+f'{name}_{i:06d}.dng' for i in range(n, min(n+32,int(metadata['frames'])))]
        subprocess.run(cmd + ['pull'] + parts + [str(folder)], check=True)
    inspect_take(folder)

def main():
    p = argparse.ArgumentParser(description="原帧 RAW 的 USB 复制和逐帧核验，仅从手机读取")
    p.add_argument('--adb', help="adb.exe 路径")
    p.add_argument('--serial', help="多台手机连接时可指定序列号")
    p.add_argument('--list', action='store_true', help="仅列出片段，无需输入")
    p.add_argument('--output', type=Path, default=Path.cwd()/'RawFrame_Clips', help="电脑保存目录")
    p.add_argument('--check', type=Path, help="仅核验已复制的本地单段目录，不连接手机")
    args = p.parse_args()
    if args.check:
        inspect_take(args.check)
    else:
        copy_take(args)

if __name__ == '__main__':
    try:
        main()
    except EOFError:
        sys.exit(0)
    except (Exception, KeyboardInterrupt) as exc:
        print("未完成", exc, file=sys.stderr)
        sys.exit(1)
