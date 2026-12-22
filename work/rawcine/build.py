"""Build RawFrame on Windows with JDK 17, LLVM and Android SDK 35. No Gradle."""
import csv
import os
from pathlib import Path
import secrets
import argparse
import subprocess
import tempfile
import zipfile


ROOT = Path(__file__).resolve().parent
SDK = ROOT.parent / "sdk"
BUILD = ROOT.parent / "rawcine_build"
KEYS = ROOT.parent / "raw_keys"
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
    KEYS.mkdir(mode=0o700, exist_ok=True)
    if os.name == "nt":
        system = Path(os.environ["SystemRoot"]) / "System32"
        identity = subprocess.check_output(
            [str(system / "whoami.exe"), "/user", "/fo", "csv", "/nh"]
        ).decode("ascii", errors="replace")
        sid = next(csv.reader(identity.splitlines()))[-1].strip()
        if not sid.startswith("S-1-"):
            raise RuntimeError("Cannot determine the current Windows user SID")
        run(system / "icacls.exe", KEYS, "/inheritance:r", "/grant:r", "*" + sid + ":(OI)(CI)F", "/q")
    store, password = KEYS / "debug.p12", KEYS / "debug.pass"
    if not password.exists():
        if store.exists():
            raise RuntimeError("Restore the existing debug.pass for this debug.p12")
        with password.open("x", encoding="ascii") as f:
            f.write(secrets.token_hex(32))
    if not store.exists():
        run(KEYTOOL, "-genkeypair", "-noprompt", "-keystore", store, "-storetype", "PKCS12",
            "-storepass:file", password, "-keypass:file", password, "-alias", "probe",
            "-keyalg", "RSA", "-keysize", "3072", "-validity", "3650",
            "-dname", "CN=RawFrame Local, O=Local Test")
    return store, "file:" + str(password)


def compile_native(tmp):
    llvm = Path(os.environ.get("LLVM_BIN") or r"D:\Xilinx\Vivado\2024.1\tps\llvm\7.0\win64\bin")
    out=tmp/"librawcodec.so"
    # The portable JNI headers only need these ABI declarations for freestanding arm64.
    (tmp/'jni_md.h').write_text("""
    #define JNIEXPORT __attribute__((visibility("default")))
    #define JNIIMPORT
    #define JNICALL
    typedef int jint;
    typedef signed char jbyte;
    typedef long long jlong;
    """,encoding="ascii")
    (tmp/'stdio.h').write_text("/* no stdio required */\n", encoding="ascii")
    run(llvm/"clang++.exe","-target","aarch64-linux-android33","-O3","-ffreestanding","-fno-builtin",
        "-fno-exceptions","-fno-rtti","-fno-stack-protector","-fno-unwind-tables",
        "-fno-asynchronous-unwind-tables","-fPIC","-nostdlib","-std=c++17","-fvisibility=hidden",
        "-I",tmp,"-I",JDK/"include","-c",ROOT/"native"/"encoder.cpp","-o",tmp/"codec.o")
    run(llvm/"ld.lld.exe","-shared","--no-undefined","-z","max-page-size=16384",
        "-z","noexecstack","-soname","librawcodec.so","-o",out,tmp/"codec.o")
    libs={"arm64-v8a/librawcodec.so":out}
    # This separate JNI library has no dependency on the X200s codec, C++
    # runtime or NDK platform libraries. Build it for each supported ABI.
    for abi,target in (("arm64-v8a","aarch64-linux-android30"),
                       ("armeabi-v7a","armv7a-linux-androideabi30"),
                       ("x86_64","x86_64-linux-android30"),("x86","i686-linux-android30")):
        unit=tmp/(abi+".o")
        library=tmp/(abi+"-rawshift.so")
        run(llvm/"clang++.exe","-target",target,"-O3","-ffreestanding","-fno-builtin",
            "-fno-exceptions","-fno-rtti","-fno-stack-protector","-fno-unwind-tables",
            "-fno-asynchronous-unwind-tables","-fPIC","-nostdlib","-std=c++17","-fvisibility=hidden",
            "-I",tmp,"-I",JDK/"include","-c",ROOT/"native"/"portable_shift.cpp","-o",unit)
        run(llvm/"ld.lld.exe","-shared","--no-undefined","-z","max-page-size=16384",
            "-z","noexecstack","-soname","librawshift.so","-o",library,unit)
        libs[abi+"/librawshift.so"]=library
    return libs

def main():
    parser=argparse.ArgumentParser()
    parser.add_argument("--portable-only", action="store_true", help="Build a Java-only compatibility APK without native libraries")
    args=parser.parse_args()
    for tool in (JAVA, JAVAC, KEYTOOL, AAPT, ALIGN, D8, SIGNER, PLATFORM):
        if not tool.is_file():
            raise FileNotFoundError(f"{tool} missing. Check JAVA_HOME and ANDROID_HOME.")
    BUILD.mkdir(exist_ok=True)
    tmp = Path(tempfile.mkdtemp(prefix="run-", dir=BUILD))
    print("Working directory:", tmp, flush=True)
    native = None if args.portable_only else compile_native(tmp)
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
    run(JAVA, "-cp", D8, "com.android.tools.r8.D8", "--min-api", "30",
        "--lib", PLATFORM, "--output", dex, jar)
    if not (dex / "classes.dex").is_file():
        raise RuntimeError("D8 did not produce classes.dex")
    with zipfile.ZipFile(raw, "a") as archive:
        if native:
            for name,library in native.items():
                archive.write(library,"lib/"+name,compress_type=zipfile.ZIP_DEFLATED)
        for p in sorted(dex.glob("classes*.dex")):
            archive.write(p, p.name, compress_type=zipfile.ZIP_DEFLATED)
    aligned, signed = tmp / "aligned.zip", tmp / "verified.zip"
    run(ALIGN, "-p", "4", raw, aligned)
    store, passfile = debug_credentials()
    run(JAVA, "-jar", SIGNER, "sign", "--ks", store, "--ks-type", "PKCS12",
        "--ks-key-alias", "probe", "--ks-pass", passfile,
        "--v4-signing-enabled", "false", "--out", signed, aligned)
    run(JAVA, "-jar", SIGNER, "verify", "--verbose", "--min-sdk-version", "30", signed)
    run(ALIGN, "-c", "-p", "4", signed)
    final = BUILD / ("RawFrame-portable.apk" if args.portable_only else "RawFrame.apk")
    os.replace(signed, final)
    print("Verified debug APK:", final)


if __name__ == "__main__":
    main()

