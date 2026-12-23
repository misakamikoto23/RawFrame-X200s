"""Compile the production JNI entry points on a desktop and feed only generated data.

Run python -B tools/host/check_shift_jni.py from the rawcine project.
Requires a 64-bit JDK 17 and g++ with C++17 support. No SDK or phone involved.
"""
import os
from pathlib import Path
import subprocess
import sys


def main():
    host = Path(__file__).resolve().parent
    root = host.parent.parent
    repo = root.parents[1]
    dest = repo / 'build' / 'android' / 'test20' / 'jni'
    dest.mkdir(parents=True, exist_ok=True)
    legacy_jdk = repo / 'work' / 'sdk' / 'jdk' / 'jdk-17.0.21.1+2'
    default_jdk = legacy_jdk if legacy_jdk.exists() else repo / '.local' / 'sdk' / 'jdk' / 'jdk-17.0.21.1+2'
    jdk = Path(os.environ.get('JAVA_HOME') or default_jdk)
    platform = {'win32': 'win32', 'darwin': 'darwin', 'linux': 'linux'}[sys.platform]
    lib = dest / ('shift_host.' + {'win32': 'dll', 'darwin': 'dylib', 'linux': 'so'}[platform])
    suffix = '.exe' if platform == 'win32' else ''
    includes = [root/'native', repo/'core'/'src', jdk/'include', jdk/'include'/platform]
    flags = ['-std=c++17', '-O3', '-shared', '-fno-strict-aliasing']
    flags += ['-static-libgcc', '-static-libstdc++'] if platform == 'win32' else ['-fPIC']
    subprocess.run([os.environ.get('CXX', 'g++'), *flags, *('-I'+str(p) for p in includes),
                    '-x', 'c++', '-', '-o', lib], cwd=dest, check=True,
                   input=b'#include <jni.h>\n#include "shift_jni.h"\n')
    subprocess.run([jdk/'bin'/('javac'+suffix), '--release', '8', '-encoding', 'UTF-8',
                    '-d', dest, host/'lab/x200s/raw/ShiftFusion.java'], cwd=dest, check=True)
    subprocess.run([jdk/'bin'/('java'+suffix), '-Xcheck:jni', '-Xmx256m', '-XX:MaxDirectMemorySize=640m',
                    '-cp', dest, 'lab.x200s.raw.ShiftFusion', lib], cwd=dest, check=True)


if __name__ == '__main__':
    main()
