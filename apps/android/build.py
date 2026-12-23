"""Compatibility launcher for the old RawFrame APK names and --portable-only flag."""
import argparse
import os
from pathlib import Path
import shutil
import subprocess
import tempfile


ANDROID = Path(__file__).resolve().parent
REPO = ANDROID.parents[1]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--portable-only", action="store_true",
                        help="Build the Java-only APK without JNI libraries")
    args = parser.parse_args()
    wrapper = REPO / ("gradlew.bat" if os.name == "nt" else "gradlew")
    command = [str(wrapper), ":android:assembleDebug"]
    build = ANDROID / "build"
    if args.portable_only:
        command.append("-PportableOnly=true")
        build /= "portable"
    env = os.environ.copy()
    if env.get("RAWFRAME_KEYS_DIR"):
        env["RAWFRAME_KEYS_DIR"] = str(Path(env["RAWFRAME_KEYS_DIR"]).resolve())
    subprocess.run(command, cwd=REPO, env=env, check=True)

    source = build / "outputs" / "apk" / "debug" / "android-debug.apk"
    output = Path(os.environ.get("RAWFRAME_BUILD_DIR") or REPO / "build" / "android")
    output.mkdir(parents=True, exist_ok=True)
    destination = output / ("RawFrame-portable.apk" if args.portable_only else "RawFrame.apk")
    with tempfile.TemporaryDirectory(dir=output) as tmp:
        staged = Path(tmp) / destination.name
        shutil.copyfile(source, staged)
        os.replace(staged, destination)
    print("Debug APK:", destination)


if __name__ == "__main__":
    main()
