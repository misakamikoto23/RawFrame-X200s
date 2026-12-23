#!/usr/bin/env python3
"""Verify the Debug APK and the legacy Java-only variant without a device."""
import argparse
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import zipfile


def check_manifest(apk: Path) -> None:
    badging = subprocess.check_output(["aapt", "dump", "badging", apk], encoding="utf-8")
    for field in ("package: name='lab.x200s.raw'", "sdkVersion:'30'", "targetSdkVersion:'37'",
                  "launchable-activity: name='lab.x200s.raw.StartActivity'"):
        if field not in badging:
            raise ValueError(f"Merged manifest does not contain {field}")
    xml = subprocess.check_output(["aapt", "dump", "xmltree", apk, "AndroidManifest.xml"], encoding="utf-8")
    for value in re.findall(r"android:screenOrientation.*?\(type 0x10\)(0x[0-9a-f]+)", xml):
        if int(value, 16) in (1, 7, 9, 12):
            raise ValueError("Portrait lock in merged manifest")


def check_elf(reader: str, library: Path) -> None:
    headers = subprocess.check_output([reader, "-lW", library], text=True)
    loads = [line.split() for line in headers.splitlines() if line.strip().startswith("LOAD ")]
    if not loads or any(int(segment[-1], 0) < 16384 for segment in loads):
        raise ValueError(f"Expected 16 KiB ELF LOAD alignment: {library}")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--portable-only", action="store_true")
    args = parser.parse_args()
    for tool, flags in (("apksigner", ["verify"]), ("zipalign", ["-c", "-P", "16", "4"])):
        executable = shutil.which(tool)
        if not executable:
            raise RuntimeError(f"Add Android SDK build-tools/36.0.0 to PATH: missing {tool}")
        subprocess.run([executable, *flags, args.apk], check=True)

    check_manifest(args.apk)
    expected = set()
    if not args.portable_only:
        expected.add("lib/arm64-v8a/librawcodec.so")
        for abi in ("arm64-v8a", "armeabi-v7a", "x86", "x86_64"):
            expected.add(f"lib/{abi}/librawshift.so")
    with zipfile.ZipFile(args.apk) as apk, tempfile.TemporaryDirectory() as temp:
        libraries = [name for name in apk.namelist() if name.endswith(".so")]
        if sorted(libraries) != sorted(expected):
            raise ValueError(f"Unexpected native libraries in {args.apk}: {libraries}")
        if libraries:
            reader = shutil.which("llvm-readelf") or shutil.which("readelf")
            if not reader:
                raise RuntimeError("Add NDK llvm-readelf or GNU readelf to PATH")
            for name in libraries:
                check_elf(reader, Path(apk.extract(name, temp)))
    print(f"PASS: {args.apk.name}, manifest, signature, ZIP alignment, {len(expected)} JNI libraries")


if __name__ == "__main__":
    main()
