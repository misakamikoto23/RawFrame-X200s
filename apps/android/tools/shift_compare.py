"""Measure just one completed HDR48 group. Reads only the manifest, reference
RAW, best registered short RAW and Linear DNG. Does not export any pixels.

Usage: python -B shift_compare.py GROUP --out metrics.json
Requires numpy, tifffile, scipy, OpenCV, g++ in PATH. No phone access.
"""
from pathlib import Path
import argparse
import ctypes as ct
import json
import os
import re
import subprocess

import cv2
import numpy as np
import tifffile

import shift_range
import shift_resolution

W, H = 4096, 3072
HERE = Path(__file__).resolve().parent


def require(value, error):
    if not value:
        raise ValueError(error)


def select(folder):
    data = json.loads((folder / 'shift.json').read_text(encoding='utf8'))
    require(data['stage'] in ('published', 'dng_saved') and data['target'] == data['saved'] == 48
            and data['hdrRequested'] and len(data['frames']) == 48, 'Not a completed HDR48 group')
    span = data.get('bracketStops', 1)
    require(span in (1, 2, 3), 'Invalid bracket')
    frames = data['frames']
    ref = frames[data['referenceIndex']]
    require(ref['registration'] == 'reference' and ref['targetEv'] == 0, 'Incorrect reference')
    for i, f in enumerate(frames):
        require(f['index'] == i and f['name'] == f'RAW_{i:02}.dng', 'Invalid frame name/index')
        require(f['targetEv'] == (0, -span, span)[i % 3], 'Missing bracket')
    short = max((f for f in frames if f['targetEv'] == -span and f['registration'] == 'matched'),
                key=lambda f: f['confidence'] - abs(ref['index']-f['index'])*.002, default=None)
    require(re.fullmatch(r'SHIFT_[0-9_]+(?:1|3)x_HDR48_Linear\.dng', data['linearDng']), 'DNG filename')
    return data, ref, short


def library():
    repo = HERE.parents[2]
    root = repo/'build'/'android'/'comparison'
    root.mkdir(parents=True, exist_ok=True)
    # Build only the local shipped source, independent of the group being read.
    lib = root / ('shift_ref.dll' if os.name == 'nt' else 'shift_ref.so')
    flags = ['-static'] if os.name == 'nt' else ['-fPIC']
    subprocess.run(['g++','-std=c++17','-O3','-shared',*flags,'-I',str(repo/'core'/'src'),str(HERE/'ShiftReference.cpp'),'-o',str(lib)],
                   check=True,cwd=root)
    native = ct.CDLL(str(lib))
    u16 = np.ctypeslib.ndpointer(np.uint16,flags=('C_CONTIGUOUS','ALIGNED'))
    f32 = np.ctypeslib.ndpointer(np.float32,flags=('C_CONTIGUOUS','ALIGNED'))
    native.develop.argtypes = [u16, f32, ct.c_int, f32]
    native.motions.argtypes = [u16, u16, f32, f32, ct.c_int, f32]
    return native


def read_frame(native, folder, row, cfa):
    path = folder/row['name']
    md = np.asarray(row['levels'],np.float32)
    require(md.shape == (19,) and np.isfinite(md).all() and 0 <= cfa <= 3, 'Invalid levels')
    require(path.stat().st_size == 4096 + W*H*2, 'Wrong RAW length')
    with tifffile.TiffFile(path) as tf:
        p = tf.pages[0]
        require(p.shape == (H,W) and p.dataoffsets == (4096,) and p.bitspersample == 16 and
                p.compression == 1 and int(p.photometric)==32803, 'Unexpected Bayer layout')
    raw = np.memmap(path,dtype='<u2',mode='r',offset=4096,shape=(H,W))
    rgb = np.empty((H,W,3),np.float32)
    require(native.develop(raw, md, cfa, rgb),'Single-frame demosaic failed')
    sensor = raw.astype(np.float32)
    for k,black in enumerate(md[:4]):
        a = sensor[k//2::2,k%2::2]
        a -= black
        a /= md[4]-black
    return raw,md,rgb,sensor


def linear(path):
    require(path.stat().st_size == 4096+2*H*2*W*6, 'Incomplete Linear DNG')
    with tifffile.TiffFile(path) as tf:
        p = tf.pages[0]
        require(p.shape==(2*H,2*W,3) and p.dtype==np.uint16 and p.compression==1
                and int(p.photometric)==34892 and p.dataoffsets==(4096,), 'Unexpected Linear DNG')
        baseline = tuple(p.tags[50730].value)
        require(baseline in ((3,1), (4,1), (5,1)), 'Unexpected BaselineExposure')
    return np.memmap(path,dtype='<u2',mode='r',offset=4096,shape=(2*H,2*W,3)).astype(np.float32)/np.float32(65536 >> int(baseline[0]))


def block(a,n):
    return a.reshape(H//4,n,W//4,n,3).mean((1,3))


def color_check(single, fused, sensor, short, cfa, md):
    if short is None:
        return None
    # 4x4 RAW blocks. Require the short exposure to have usable RGB and
    # independently look near-neutral, rather than selecting on fused color.
    a, b, s = block(single,4),block(fused,8),block(short,4)
    x, y = cfa^1, cfa^2
    clip = (sensor[x//2::2,x%2::2] >= .99) & (sensor[y//2::2,y%2::2] >= .99)
    clipped = clip.reshape(H//4,2,W//4,2).all((1,3))
    mask = clipped & np.isfinite(s).all(2) & (np.min(s,2) > .25) & (np.ptp(s,axis=2) < .12*np.mean(s,2))
    mask &= (a.min(2) > 0) & (b.min(2) > 0)
    n = int(mask.sum())
    result = {'neutral_blocks':n,'green_clipped_blocks':int(clipped.sum()),
              'metric':'log2((R+B)/(2G)), positive = magenta. Short exposure selects neutral patches.'}
    if n < 16:
        return result
    def magenta(im):
        r,g,blue = im[mask].T
        return np.log2((r+blue)/(2*g))
    for name,v in [('single',a), ('fused',b), ('short',s)]:
        err = magenta(v)
        result[name+'_magenta_ev'] = float(np.median(err))
        result[name+'_p90_abs_error_vs_short'] = float(np.percentile(abs(err-magenta(s)),90))
    # Invert the CCM only for short-validated near-neutral estimates.
    # This metric quantifies the amount of above-green-white signal validated
    # by the normalized short exposure. It cannot measure total camera DR.
    inv_g = np.linalg.inv(md[9:18].reshape(3,3))[1]
    white = (md[5+x]+md[5+y])*.5
    gs,gb = s[mask]@inv_g/white,b[mask]@inv_g/white
    keep = (gs > 1.04) & (gb > 1.04) & (abs(gb-gs) <= .08*gs)
    result['validated_green_blocks'] = int(keep.sum())
    if keep.sum() >= 16:
        result['green_headroom_p95_ev'] = float(np.percentile(np.log2(gb[keep]),95))
    return result


def compare(folder):
    d,r,under = select(folder)
    cfa = d['cfa']
    native = library()
    raw,md,a,sensor = read_frame(native,folder,r,cfa)
    require(abs(md[18]-1)<1e-5, 'Anchor scaling')
    b = linear(folder/d['linearDng'])
    short = None
    if under:
        sub,sm,rgb,s = read_frame(native,folder,under,cfa)
        warp = np.empty((H,W,2),np.float32)
        if native.motions(raw,sub,md,sm,cfa,warp):
            # No corroboration from the underexposed frame where it too clips.
            rgb[cv2.dilate((s>=.98).astype(np.uint8), np.ones((5,5),np.uint8))>0] = np.nan
            short = cv2.remap(rgb,warp,None,cv2.INTER_LINEAR,borderMode=cv2.BORDER_CONSTANT,
                              borderValue=(np.nan,np.nan,np.nan))
        del warp, sub, rgb, s
    registration = {'ev':{},'reference_index':r['index'],'short_index':under['index'] if short is not None else None}
    stops = d.get('bracketStops', 1)
    for ev in [-stops, 0, stops]:
        rows = [f for f in d['frames'] if f['targetEv']==ev]
        registration['ev'][str(ev)] = {'n':len(rows),'iso':int(np.median([f['iso'] for f in rows])),
            'exposure_ns':int(np.median([f['exposureNs'] for f in rows])),
            'measured_ev':float(np.median([f['actualEv'] for f in rows])),
            'registered':sum(f['registration'] in ('reference','matched') for f in rows)}
    return {'version':d['version'],'lensId':d['lensId'],'supportPercent':d['supportPercent'],
            'registered':registration,
            'range':shift_range.measure(a,b,sensor,short),'color':color_check(a,b,sensor,short,cfa,md),
            'resolution':shift_resolution.measure(a[:,:,1],b[:,:,1])}


if __name__=='__main__':
    args = argparse.ArgumentParser(description=__doc__)
    args.add_argument('folder',type=Path)
    args.add_argument('--out',type=Path)
    opts = args.parse_args()
    result = json.dumps(compare(opts.folder),indent=2,ensure_ascii=False,allow_nan=False)
    if opts.out:
        opts.out.write_text(result+'\n',encoding='utf8')
    else:
        print(result)
