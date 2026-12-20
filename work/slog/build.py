"""Build the debug probe on Windows with JDK 17 and Android SDK 35. No Gradle."""
import os
from pathlib import Path
import subprocess
import tempfile
import zipfile


ROOT = Path(__file__).resolve().parent
SDK = ROOT.parent / "sdk"
BUILD = ROOT.parent / "slog_build"
KEYS = Path(os.environ.get("PROBE_KEYS") or ROOT.parent / "probe_keys")
JDK = Path(os.environ.get("JAVA_HOME") or SDK / "jdk" / "jdk-17.0.21.1+2")
ANDROID = os.environ.get("ANDROID_HOME")
TOOLS = Path(ANDROID) / "build-tools" / "35.0.0" if ANDROID else SDK / "btools" / "android-15"
PLATFORM = (Path(ANDROID) / "platforms" if ANDROID else SDK / "platform") / "android-35" / "android.jar"
JAVA = JDK / "bin" / "java.exe"
JAVAC = JDK / "bin" / "javac.exe"
KEYTOOL = JDK / "bin" / "keytool.exe"
AAPT = TOOLS / "aapt2.exe"
ALIGN = TOOLS / "zipalign.exe"
D8 = TOOLS / "lib" / "d8.jar"
SIGNER = TOOLS / "lib" / "apksigner.jar"


def run(*args):
    subprocess.run([str(arg) for arg in args], cwd=ROOT, stdin=subprocess.DEVNULL, check=True)


def debug_credentials():
    # Keep both credentials outside the project and build trees. Never pass the secret
    # on a command line. A replacement key would break updates of installed debug builds.
    store, password = KEYS / "debug.p12", KEYS / "debug.pass"
    if not (store.is_file() and password.is_file()):
        raise FileNotFoundError("Set PROBE_KEYS to a directory with your own debug.p12 (alias probe) and debug.pass")
    return store, "file:" + str(password)

def main():
    for tool in (JAVA, JAVAC, KEYTOOL, AAPT, ALIGN, D8, SIGNER, PLATFORM):
        if not tool.is_file():
            raise FileNotFoundError(f"{tool} missing. Check JAVA_HOME and ANDROID_HOME.")
    BUILD.mkdir(exist_ok=True)
    tmp = Path(tempfile.mkdtemp(prefix="run-", dir=BUILD))
    print("Working directory:", tmp, flush=True)
    generated, classes, dex = (tmp / name for name in ("gen", "classes", "dex"))
    for directory in (generated, classes, dex):
        directory.mkdir()
    resources, raw = tmp / "resources.zip", tmp / "unsigned.zip"
    run(AAPT, "compile", "--dir", ROOT / "res", "-o", resources)
    run(AAPT, "link", "-I", PLATFORM, "--manifest", ROOT / "AndroidManifest.xml",
        "--java", generated, "-o", raw, resources)
    sources = sorted((ROOT / "src").rglob("*.java")) + sorted(generated.rglob("*.java"))
    run(JAVAC, "--release", "8", "-encoding", "UTF-8", "-classpath", PLATFORM,
        "-d", classes, *sources)
    jar = tmp / "classes.jar"
    with zipfile.ZipFile(jar, "w") as archive:
        for p in sorted(classes.rglob("*.class")):
            archive.write(p, p.relative_to(classes).as_posix())
    run(JAVA, "-cp", D8, "com.android.tools.r8.D8", "--min-api", "33",
        "--lib", PLATFORM, "--output", dex, jar)
    if not (dex / "classes.dex").is_file():
        raise RuntimeError("D8 did not produce classes.dex")
    with zipfile.ZipFile(raw, "a") as archive:
        for p in sorted(dex.glob("classes*.dex")):
            archive.write(p, p.name, compress_type=zipfile.ZIP_DEFLATED)
    aligned, signed = tmp / "aligned.zip", tmp / "verified.zip"
    run(ALIGN, "-p", "4", raw, aligned)
    store, passfile = debug_credentials()
    run(JAVA, "-jar", SIGNER, "sign", "--ks", store, "--ks-type", "PKCS12",
        "--ks-key-alias", "probe", "--ks-pass", passfile,
        "--v4-signing-enabled", "false", "--out", signed, aligned)
    run(JAVA, "-jar", SIGNER, "verify", "--verbose", "--min-sdk-version", "33", signed)
    run(ALIGN, "-c", "-p", "4", signed)
    final = BUILD / "X200s-SLog3-1.6.0.apk"
    os.replace(signed, final)
    print("Verified debug APK:", final)


if __name__ == "__main__":
    main()

