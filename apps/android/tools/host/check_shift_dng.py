"""Exercise the production Linear DNG writer with generated samples.

Run from the repository root. Requires JDK 17, numpy, tifffile and rawpy.
Only --charts keeps fixtures for external applications; --rendered reads
matching 16-bit TIFF exports without changing the input or output files.
"""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile

import numpy as np
import tifffile

ROOT = Path(__file__).resolve().parents[2]
REPO = ROOT.parents[1]
sys.path.append(str(REPO / '.local' / 'rawdng_tools' / 'lib'))
sys.path.append(str(REPO / 'work' / 'rawdng_tools' / 'lib'))
import rawpy

LEVELS = np.array([0, 1, 1475, 8192, 8193, 16384, 32768, 49152, 65534, 65535], dtype=np.uint16)


def check(ok, message):
    if not ok:
        raise AssertionError(message)


def matrix(values):
    pairs = np.array(values, dtype=np.float64).reshape(9, 2)
    return (pairs[:, 0] / pairs[:, 1]).reshape(3, 3)


def verify(path, large):
    width, height, orientation, flip = (8192, 6144, 6, 6) if large else (128, 96, 1, 0)
    check(path.stat().st_size == 4096 + 6 * width * height, 'file size')
    with tifffile.TiffFile(path) as tif:
        page = tif.pages[0]
        tags = {key: tag.value for key, tag in page.tags.items()}
        check(tif.byteorder == '<' and len(tif.pages) == 1, 'IFD layout')
        check(page.shape == (height, width, 3) and page.dtype == np.uint16, 'storage')
        check(tags[262] == 34892 and tags[259] == 1 and tags[284] == 1, 'LinearRaw')
        check(tags[258] == (16, 16, 16) and tags[277] == 3, 'RGB16')
        check(tags[274] == orientation and tags[50720] == (width, height), 'geometry')
        check(tags[50829] == (0, 0, height, width), 'active area')
        check(tags[50714] == (0,) * 3 and tags[50717] == (65535,) * 3, 'black/white')
        check(tags[50728] == (1, 1) * 3 and tags[50778] == 21, 'WB and D65')
        check(tags[50730] == (3, 1), 'baseline exposure')
        check(('HDR' in tags[270]) == large and ('Tele' if large else 'Main') in tags[50708],
              'capture description')
        check(('16 frames' if large else '8 frames') in tags[270], 'burst size')
        exif = tags[34665]
        check(exif['ISOSpeedRatings'] == (400 if large else 125), 'ISO')
        check(exif['ExposureTime'] == ((16666667, 1000000000) if large else (1, 50)), 'exposure')

        # Recover xy primaries from camera-to-XYZ rather than copying the writer constants.
        rgb_to_xyz = np.linalg.inv(matrix(tags[50721]))
        xy = (rgb_to_xyz / rgb_to_xyz.sum(axis=0))[:2].T
        np.testing.assert_allclose(xy, [[.64, .33], [.30, .60], [.15, .06]], atol=2e-7)
        for m, white in [(rgb_to_xyz, [.3127, .3290]), (matrix(tags[50964]), [.3457, .3585])]:
            xyz = m @ np.ones(3)
            np.testing.assert_allclose(xyz[:2] / xyz.sum(), white, atol=2e-7)
            check(abs(xyz[1] - 1) < 1e-6, 'unit white')

        # Compare both readers with independent expected values, using bounded
        # Python temporaries. LibRaw may pad its three color planes to four.
        mapped = page.asarray(out='memmap')
        with rawpy.imread(str(path)) as raw:
            check((raw.sizes.raw_width, raw.sizes.raw_height, raw.sizes.flip) ==
                  (width, height, flip), 'LibRaw orientation')
            check(raw.white_level == 65535 and raw.black_level_per_channel[:3] == [0, 0, 0],
                  'LibRaw clipping range')
            np.testing.assert_allclose(raw.camera_whitebalance[:3], [1, 1, 1])
            np.testing.assert_allclose(raw.color_matrix[:, :3], np.eye(3), atol=2e-5)
            pixels = raw.raw_image
            check(pixels.shape[:2] == (height, width) and pixels.dtype == np.uint16, 'LibRaw dimensions')
            x = np.arange(width, dtype=np.uint32)[None, :]
            for start in range(0, height, 64):
                stop = min(height, start + 64)
                y = np.arange(start, stop, dtype=np.uint32)[:, None]
                for c, (a, b) in enumerate(((3, 5), (7, 11), (17, 13))):
                    expected = (x * a + y * b).astype(np.uint16)
                    if large:
                        expected[:, :len(LEVELS)] = LEVELS
                    else:
                        expected.fill(0)
                    check(np.array_equal(mapped[start:stop, :, c], expected), f'TIFF rows {start}:{stop}')
                    check(np.array_equal(pixels[start:stop, :, c], expected), f'LibRaw rows {start}:{stop}')
            del pixels
            if large:
                rgb = raw.postprocess(gamma=(1, 1), no_auto_bright=True, use_camera_wb=True,
                                      output_bps=16, output_color=rawpy.ColorSpace.sRGB)
                check(rgb.shape == (width, height, 3), 'developed portrait rotation')
                ramp = rgb[:len(LEVELS), -1, :].astype(np.int32)
                check(np.all(np.diff(ramp, axis=0) >= 0), 'non-monotonic development')
                print('LibRaw linear no-auto-bright RGB at scene 1.0', ramp[3].tolist())
        del mapped
    print(f'{width}x{height} LinearRaw, EXIF {orientation}, {3*width*height:,} RGB samples '
          f'identical in tifffile and LibRaw {rawpy.libraw_version}')


CHARTS = [(3, 1), (3, 3), (3, 6), (3, 8), (4, 1), (5, 1)]
ROTATIONS = {1: 0, 3: 2, 6: 1, 8: -1}


def chart_name(baseline, orientation):
    return f"linear-b{baseline}-o{orientation}"


def patches(image, orientation):
    # Undo EXIF rotation to check both the actual corners and the rendered dimensions.
    upright = np.rot90(image, k=ROTATIONS[orientation])
    check(upright.shape == (512, 768, 3) and upright.dtype == np.uint16, "expected full-size RGB16")
    colors = upright[64::128, 96::192].astype(np.int32)
    for index in range(3):
        primary = colors[0, index]
        check(np.argmax(primary) == index and primary[index] > 1.2 * np.max(np.delete(primary, index)),
              f"wrong orientation or primary channel {index}")
    ramp = colors[1:3, :, 1].ravel()
    check(np.all(np.diff(ramp[:4]) > 0) and np.all(np.diff(ramp) >= 0), "non-monotonic neutral ramp")
    check(np.max(np.ptp(colors[1:3], axis=2)) < 65535 * .01, "neutral ramp channel spread exceeds 1%")
    return colors


def verify_charts(folder, rendered):
    print(f"rawpy {rawpy.__version__}, LibRaw {rawpy.libraw_version}; RGB16, no auto-bright or maximum adjustment")
    references = {}
    for baseline, orientation in CHARTS:
        name = chart_name(baseline, orientation)
        path = folder / (name + ".dng")
        print(name, hashlib.sha256(path.read_bytes()).hexdigest())
        with tifffile.TiffFile(path) as tif:
            page = tif.pages[0]
            check(page.tags[50730].value == (baseline, 1) and page.tags[274].value == orientation,
                  "DNG baseline or orientation mismatch")
            check(page.photometric == 34892 and page.shape == (512, 768, 3), "expected LinearRaw")
            codes = page.asarray()
        with rawpy.imread(str(path)) as raw:
            check(np.array_equal(raw.raw_image[:, :, :3], codes), "LibRaw changed RGB16 samples")
            image = raw.postprocess(gamma=(1, 1), no_auto_bright=True, adjust_maximum_thr=0,
                                    use_camera_wb=True, output_bps=16, output_color=rawpy.ColorSpace.sRGB)
            colors = patches(image, orientation)
            print("  rawpy linear gray:", colors[0, 3].tolist())
            # Exposure-neutral check is on the stored codes, not a vendor's chosen tone curve.
            np.testing.assert_allclose(codes[64, 672] * (1.0 / (65536 >> baseline)), .18, atol=.00025)
        for directory in rendered:
            files = [p for p in directory.iterdir()
                     if p.stem == name and p.suffix.lower() in (".tif", ".tiff")]
            check(len(files) == 1, f"need one {name} TIFF in {directory.name}")
            colors = patches(tifffile.imread(files[0]), orientation)
            print(f"  {directory.name} gray: {colors[0, 3].tolist()}, ramp: {colors[1:3, :, 1].ravel().tolist()}")
            if baseline == 3:
                if orientation == 1:
                    references[directory] = colors
                else:
                    np.testing.assert_allclose(colors, references[directory], atol=256,
                                               err_msg="patches differ after undoing orientation")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--charts", type=Path, help="keep six synthetic DNGs in a new or empty folder")
    parser.add_argument("--rendered", type=Path, action="append", default=[],
                        help="check a directory of matching TIFF exports; repeat for each renderer")
    args = parser.parse_args()
    scratch = REPO / 'build' / 'android' / 'shift-dng'
    scratch.mkdir(parents=True, exist_ok=True)
    legacy_jdk = REPO / 'work' / 'sdk' / 'jdk' / 'jdk-17.0.21.1+2'
    default_jdk = legacy_jdk if legacy_jdk.exists() else REPO / '.local' / 'sdk' / 'jdk' / 'jdk-17.0.21.1+2'
    if not default_jdk.is_dir() and shutil.which("javac"):
        default_jdk = Path(shutil.which("javac")).resolve().parents[1]
    jdk = Path(os.environ.get('JAVA_HOME') or default_jdk)
    suffix = '.exe' if os.name == 'nt' else ''
    with tempfile.TemporaryDirectory(dir=scratch) as tmp:
        output = Path(tmp) / 'out'
        output.mkdir()
        charts = args.charts or Path(tmp) / "charts"
        charts.mkdir(exist_ok=True, parents=True)
        if any(charts.iterdir()):
            parser.error("--charts must be new or empty; existing files are never replaced")
        subprocess.run([jdk/'bin'/('javac'+suffix), '--release', '8', '-encoding', 'UTF-8', '-d', tmp,
                        ROOT/'src/lab/x200s/raw/ShiftDng.java', ROOT/'tools/ShiftDngTest.java'], check=True)
        subprocess.run([jdk/'bin'/('java'+suffix), '-Xmx48m', '-XX:MaxDirectMemorySize=24m',
                        '-cp', tmp, 'lab.x200s.raw.ShiftDngTest', output], check=True)
        verify(output / 'main.dng', False)
        verify(output / 'tele.dng', True)
        subprocess.run([jdk/'bin'/('java'+suffix), '-Duser.timezone=UTC', '-cp', tmp,
                        'lab.x200s.raw.ShiftDngTest', charts, '--charts'], check=True)
        verify_charts(charts, args.rendered)


if __name__ == '__main__':
    main()
