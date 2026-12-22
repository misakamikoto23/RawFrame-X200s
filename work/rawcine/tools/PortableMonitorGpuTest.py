"""Run PortableMonitorTest with a data directory, then pass it and an optional
ANGLE binary directory here. Real GLES3 external texture, synthetic pixels only.
"""
import ctypes as c
import itertools
from pathlib import Path
import sys

import PortableLogGpuTest as gpu
from PortableLogGpuTest import bind, I, P, S, F, ints
from monitor_lut import MATRICES, encode


def expected(rgb, profile, raw, cube):
    v = [x / 255 for x in rgb]
    if not raw and (profile != 'SDR' or cube):
        v = [x / 4.5 if x < .081 else ((x + .099) / 1.099) ** (1 / .45) for x in v]
        profile = 'SLOG3' if profile == 'SDR' else profile
        m = MATRICES[profile]
        # Invert the published working-space-to-709 matrix for simulated ISP input.
        def cofactor(i, j):
            a,b,x,y = (i + 1) % 3, (i + 2) % 3, (j + 1) % 3, (j + 2) % 3
            return m[a][x] * m[b][y] - m[b][x] * m[a][y]
        det = sum(m[0][j] * cofactor(0, j) for j in range(3))
        v = [encode(sum(v[i] * cofactor(i, j) for i in range(3)) / det, profile) / 1023
             for j in range(3)]
    if not cube:
        return [round(x * 255) for x in v]
    # Match the player's 33^3 trilinear lookup, including the half-texel offset.
    q = [x * 1023 / 32 for x in v]
    out = [0., 0., 0.]
    for offsets in itertools.product([0, 1], repeat=3):
        weight,idx = 1,0
        for axis,x in enumerate(q):
            f = x - int(x)
            weight *= f if offsets[axis] else 1 - f
            idx += (int(x) + offsets[axis]) * (33 ** axis)
        for k in range(3):
            out[k] += weight * cube[idx * 4 + k]
    return [round(x) for x in out]


def corner(x,y,angle,front):
    if front:
        x = 1-x
    for _ in range(angle // 90):
        x,y = 1-y,x
    return x,y


def exercise(root, e, d, g):
    gpu.gl = g
    def fn(name, *args):
        return bind(g, 'gl'+name, None, *args)
    def extension(name, ret, *params):
        address = bind(e, 'eglGetProcAddress', P, S)(name.encode())
        if not address:
            raise RuntimeError('Missing ' + name)
        return c.CFUNCTYPE(ret, *params)(address)
    tex = (I*3)()
    fn('GenTextures',I,P)(3,tex)
    def attach(target, name):
        fn('BindTexture',I,I)(target,name)
        for key in (0x2801,0x2800):
            fn('TexParameteri',I,I,I)(target,key,0x2601)
        for key in (0x2802,0x2803):
            fn('TexParameteri',I,I,I)(target,key,0x812F)
    # Colour patches, ordered by GL rows starting at the bottom.
    colors = [(22,40,18),(37,112,175),(184,89,50),(188,188,188)]
    fixture = bytes(x for rgb in colors for x in (*rgb,255))
    attach(0x0DE1,tex[0])
    fn('TexImage2D',I,I,I,I,I,I,I,I,P)(0x0DE1,0,0x8058,2,2,0,0x1908,0x1401,fixture)
    ctx = bind(e,'eglGetCurrentContext',P)()
    image = extension('eglCreateImageKHR',P,P,P,I,P,P)(d,ctx,0x30B1,tex[0],ints(0x30D2,1,0x3038))
    if not image:
        raise RuntimeError('EGL_KHR_gl_texture_2D_image unavailable')
    attach(0x8D65,tex[1])
    extension('glEGLImageTargetTexture2DOES',None,I,P)(0x8D65,image)
    fn('ActiveTexture',I)(0x84C1)
    attach(0x806F,tex[2])
    fn('TexStorage3D',I,I,I,I,I,I)(0x806F,1,0x8058,33,33,33)
    fn('Viewport',I,I,I,I)(0,0,2,2)
    fn('Disable',I)(0x0BD0)
    runs = 0
    for path in sorted(root.glob('*.frag')):
        profile = path.stem
        fs = gpu.compile_shader(path,0x8B30)
        for view in sorted(root.glob('*.vert')):
            angle,front = int(view.stem.split('-')[0]), 'front' in view.stem
            vs = gpu.compile_shader(view,0x8B31)
            program = bind(g,'glCreateProgram',I)()
            for shader in (fs,vs):
                fn('AttachShader',I,I)(program,shader)
            fn('LinkProgram',I)(program)
            linked = I()
            fn('GetProgramiv',I,I,P)(program,0x8B82,c.byref(linked))
            if not linked.value:
                raise RuntimeError((path.name,view.name,'link failed'))
            fn('UseProgram',I)(program)
            def loc(name):
                return bind(g,'glGetUniformLocation',I,I,S)(program,name)
            def uniform(name,value):
                fn('Uniform1i',I,I)(loc(name),value)
            uniform(b'video',0)
            uniform(b'cube',1)
            for look in (0,1,3,13):
                lut_profile = 'SLOG3' if profile=='SDR' else profile
                cube = (root/f'{lut_profile}-{look}.rgba').read_bytes() if look else None
                if cube:
                    fn('TexSubImage3D',I,I,I,I,I,I,I,I,I,I,P)(0x806F,0,0,0,0,33,33,33,0x1908,0x1401,cube)
                uniform(b'applyLook',int(bool(look)))
                for raw in ([False] if profile=='SDR' else [False,True]):
                    uniform(b'fromLog',int(raw))
                    # Simulate Camera2's orientation metadata on SDR. EGL Log
                    # buffers are unrotated, so the shader supplies it instead.
                    orient = lambda x,y: (x,y) if raw else corner(x,y,angle,front)
                    a,b = orient(0,0)
                    h,j = orient(1,0)
                    k,l = orient(0,1)
                    matrix = (F*16)(h-a,j-b,0,0, k-a,l-b,0,0, 0,0,1,0, a,b,0,1)
                    fn('UniformMatrix4fv',I,I,I,P)(loc(b'transform'),1,0,matrix)
                    fn('DrawArrays',I,I,I)(4,0,3)
                    result = (c.c_ubyte*16)()
                    fn('ReadPixels',I,I,I,I,I,I,P)(0,0,2,2,0x1908,0x1401,result)
                    error = bind(g,'glGetError',I)()
                    if error:
                        raise RuntimeError(hex(error))
                    for i in range(4):
                        x,y = corner(i%2,i//2,angle,front)
                        want = expected(colors[x+2*y],profile,raw,cube)
                        got = result[4*i:4*i+3]
                        if any(abs(u-v)>2 for u,v in zip(got,want)):
                            raise AssertionError((profile,view.name,look,raw,i,got,want))
                    runs += 1
            fn('DeleteShader',I)(vs)
            fn('DeleteProgram',I)(program)
        fn('DeleteShader',I)(fs)
    extension('eglDestroyImageKHR',I,P,P)(d,image)
    print(f'Portable monitor GPU passed: {runs} OES/LUT/orientation combinations, tolerance 2 RGB codes')


if __name__ == '__main__':
    egl,display,gl = gpu.open_gl(Path(sys.argv[2]) if len(sys.argv)>2 else None)
    try:
        exercise(Path(sys.argv[1]),egl,display,gl)
    finally:
        bind(egl,'eglMakeCurrent',I,P,P,P,P)(display,None,None,None)
        bind(egl,'eglTerminate',I,P)(display)
