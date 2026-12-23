#!/usr/bin/env python3
"""Unified host verification entrypoint for RawFrame.

Runs platform-independent verification without requiring an Android phone or SDK:
  1. Shared C++ core CMake build & CTest (core/tests/CoreAbiTest.cpp)
  2. Standalone C++ Bayer alignment/merge tests (apps/android/tools/Shift*.cpp)
  3. Standalone pure-Java unit tests (zero Android SDK dependency)
  4. JSON Schema syntax checks (schemas/*.schema.json)
  5. Python tooling syntax verification (py_compile)
  6. HTML documentation portal integrity check (tools/check_docs.py)
"""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import py_compile
import re
import shutil
import subprocess
import sys
import tempfile


REPO = Path(__file__).resolve().parents[1]
ANDROID = REPO / "apps" / "android"
CORE = REPO / "core"
SCHEMAS = REPO / "schemas"
BUILD_ROOT = REPO / "build" / "host-tests"


def run_step(title: str, cmd: list[str], cwd: Path = REPO) -> None:
    print(f"\n==> {title}")
    print("    $", " ".join(str(x) for x in cmd))
    subprocess.run([str(x) for x in cmd], cwd=cwd, check=True)


def detect_cxx() -> str:
    env_cxx = os.environ.get("CXX")
    if env_cxx:
        return env_cxx
    for candidate in ("clang++", "g++"):
        found = shutil.which(candidate)
        if found:
            return found
    raise RuntimeError("No C++17 compiler (clang++ or g++) found on PATH")


def javac_release_flags(javac: str) -> list[str]:
    proc = subprocess.run([javac, "-version"], capture_output=True, text=True)
    version_out = (proc.stdout + proc.stderr).strip()
    m = re.search(r"(\d+)\.(\d+)", version_out)
    if m and int(m.group(1)) == 1 and int(m.group(2)) <= 8:
        return ["-source", "8", "-target", "8"]
    return ["--release", "8"]


def test_core_cmake() -> None:
    cmake = shutil.which("cmake")
    ctest = shutil.which("ctest")
    if not cmake or not ctest:
        print("\n==> [SKIP] cmake/ctest not found; falling back to direct CoreAbiTest compile")
        cxx = detect_cxx()
        out_dir = BUILD_ROOT / "core-direct"
        out_dir.mkdir(parents=True, exist_ok=True)
        exe = out_dir / "core_abi_test"
        run_step(
            "Compile CoreAbiTest (direct)",
            [cxx, "-std=c++17", "-O3", "-I", str(CORE / "include"), "-I", str(CORE / "src"),
             str(CORE / "src" / "rawframe_core.cpp"), str(CORE / "tests" / "CoreAbiTest.cpp"),
             "-o", str(exe)],
        )
        run_step("Run CoreAbiTest", [str(exe)])
        return

    build_dir = BUILD_ROOT / "core-cmake"
    run_step("Configure core/ CMake", [cmake, "-S", str(CORE), "-B", str(build_dir), "-DBUILD_TESTING=ON"])
    run_step("Build core/ CMake", [cmake, "--build", str(build_dir), "--parallel"])
    run_step("Run core/ CTest", [ctest, "--test-dir", str(build_dir), "--output-on-failure"])


def test_cpp_suite(run_full: bool) -> None:
    cxx = detect_cxx()
    out_dir = BUILD_ROOT / "cpp"
    out_dir.mkdir(parents=True, exist_ok=True)

    fast_tests = [
        ("ShiftDynamicAlignTest", ANDROID / "tools" / "ShiftDynamicAlignTest.cpp", []),
        ("ShiftDynamicMergeTest", ANDROID / "tools" / "ShiftDynamicMergeTest.cpp", []),
        ("ShiftHighlightTest", ANDROID / "tools" / "ShiftHighlightTest.cpp", []),
    ]
    if run_full:
        fast_tests.extend([
            ("ShiftAlignTest", ANDROID / "tools" / "ShiftAlignTest.cpp", []),
            ("ShiftMergeTest", ANDROID / "tools" / "ShiftMergeTest.cpp", ["--all-full"]),
        ])

    for name, src, extra_args in fast_tests:
        exe = out_dir / (name + (".exe" if os.name == "nt" else ""))
        run_step(f"Compile {name}", [cxx, "-std=c++17", "-O3", "-fno-strict-aliasing", str(src), "-o", str(exe)])
        run_step(f"Run {name}", [str(exe), *extra_args])


def test_java_suite() -> None:
    javac = shutil.which("javac")
    java = shutil.which("java")
    if not javac or not java:
        print("\n==> [SKIP] javac/java not found; skipping pure-Java unit tests")
        return

    src_pkg = ANDROID / "src" / "lab" / "x200s" / "raw"
    tools = ANDROID / "tools"
    rel_flags = javac_release_flags(javac)

    # Pure Java groups that do not depend on android.jar or org.json
    groups = [
        (
            "Portable adapter & framing tests",
            [
                src_pkg / "PackedBayer.java",
                src_pkg / "BayerDng.java",
                src_pkg / "HistoryDng.java",
                src_pkg / "ShiftDng.java",
                src_pkg / "RawColor.java",
                src_pkg / "PortableHdrMerge.java",
                src_pkg / "CaptureBudget.java",
                src_pkg / "HandheldMotion.java",
                src_pkg / "VideoChoice.java",
                src_pkg / "PortableRate.java",
                src_pkg / "RawWindow.java",
                src_pkg / "ShiftPlan.java",
                src_pkg / "ShiftMotionTime.java",
                src_pkg / "ShiftBracket.java",
                src_pkg / "ShiftTiming.java",
                src_pkg / "RetroClock.java",
                src_pkg / "MediaNames.java",
                src_pkg / "LogBitrate.java",
                src_pkg / "ExposureControl.java",
                tools / "PackedBayerTest.java",
                tools / "FusionDngTest.java",
                tools / "CaptureGuideTest.java",
                tools / "VideoChoiceTest.java",
                tools / "PortableRateTest.java",
                tools / "RawWindowTest.java",
                tools / "ShiftPlanTest.java",
                tools / "ShiftMotionTest.java",
                tools / "ShiftBracketTest.java",
                tools / "ShiftTimingTest.java",
                tools / "RetroClockTest.java",
                tools / "MediaNamesTest.java",
                tools / "LogBitrateTest.java",
                tools / "ExposureControlTest.java",
            ],
            [
                "lab.x200s.raw.PackedBayerTest",
                "lab.x200s.raw.FusionDngTest",
                "lab.x200s.raw.CaptureGuideTest",
                "lab.x200s.raw.VideoChoiceTest",
                "lab.x200s.raw.PortableRateTest",
                "lab.x200s.raw.RawWindowTest",
                "lab.x200s.raw.ShiftPlanTest",
                "lab.x200s.raw.ShiftMotionTest",
                "lab.x200s.raw.ShiftBracketTest",
                "lab.x200s.raw.ShiftTimingTest",
                "lab.x200s.raw.RetroClockTest",
                "lab.x200s.raw.MediaNamesTest",
                "lab.x200s.raw.LogBitrateTest",
                "lab.x200s.raw.ExposureControlTest",
            ],
        ),
    ]

    with tempfile.TemporaryDirectory(prefix="rf-java-") as tmp:
        for title, sources, mains in groups:
            run_step(f"Compile {title}", [javac, *rel_flags, "-encoding", "UTF-8", "-d", tmp, *[str(s) for s in sources]])
            for cls in mains:
                run_step(f"Run {cls}", [java, "-cp", tmp, cls])


def test_schemas_and_python() -> None:
    print("\n==> Validate JSON schemas & Python tooling syntax")
    schema_files = sorted(SCHEMAS.glob("*.schema.json"))
    if not schema_files:
        raise RuntimeError("No *.schema.json files found in schemas/")
    for sf in schema_files:
        data = json.loads(sf.read_text(encoding="utf-8"))
        if "$schema" not in data or "title" not in data:
            raise AssertionError(f"{sf.name}: missing $schema or title")
        print(f"    OK schema: {sf.relative_to(REPO).as_posix()}")

    py_files = [
        ANDROID / "build.py",
        REPO / "tools" / "check_android_apk.py",
        REPO / "tools" / "check_docs.py",
        REPO / "tools" / "run_host_tests.py",
        REPO / "tools" / "report-generator" / "report.py",
        REPO / "tools" / "resolve" / "RawFrame_RFLog.py",
        REPO / "tools" / "resolve" / "test_resolve.py",
        ANDROID / "tools" / "host" / "check_shift_jni.py",
        ANDROID / "tools" / "host" / "check_shift_dng.py",
        ANDROID / "tools" / "check_looks.py",
        ANDROID / "tools" / "shift_compare.py",
        ANDROID / "tools" / "rawframe.py",
    ]
    for pf in py_files:
        py_compile.compile(str(pf), doraise=True)
    print(f"    OK py_compile: {len(py_files)} scripts")


def test_docs(strict: bool) -> None:
    cmd = [sys.executable, str(REPO / "tools" / "check_docs.py")]
    if strict:
        cmd.append("--strict-manifest")
    run_step("Validate HTML documentation portal", cmd)


def main() -> int:
    parser = argparse.ArgumentParser(description="Run RawFrame host verification suite")
    parser.add_argument("--full", action="store_true", help="Include heavy full-resolution ShiftAlign/ShiftMerge C++ tests")
    parser.add_argument("--skip-docs", action="store_true", help="Skip HTML documentation validation")
    parser.add_argument("--strict-docs", action="store_true", help="Require every docs HTML page to be in site-manifest.js")
    args = parser.parse_args()

    BUILD_ROOT.mkdir(parents=True, exist_ok=True)
    test_core_cmake()
    test_cpp_suite(args.full)
    test_java_suite()
    test_schemas_and_python()
    if not args.skip_docs:
        test_docs(args.strict_docs)

    print("\nALL HOST CHECKS PASSED.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
