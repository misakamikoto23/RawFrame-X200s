"""Offscreen GLES3 integration test, no camera or media. First run PortableLogTest with
a shader output directory. Use Python 3 PortableLogGpuTest.py DIR [ANGLE_BIN_DIR].
On Linux this uses system EGL and GLESv2 with EGL_PLATFORM=surfaceless by default.
"""
import ctypes as c
import math
import os
from pathlib import Path
import struct
import sys

I, F, P, S = c.c_int, c.c_float, c.c_void_p, c.c_char_p


def ints(*a):
    return (I * len(a))(*a)


def bind(lib, name, ret, *types):
    fn = getattr(lib, name)
    fn.argtypes = types
    fn.restype = ret
    return fn


def open_gl(root):
    if root:
        e = c.CDLL(str(root / 'libEGL.dll'))
        g = c.CDLL(str(root / 'libGLESv2.dll'))
    else:
        os.environ.setdefault('EGL_PLATFORM', 'surfaceless')
        e, g = c.CDLL('libEGL.so.1'), c.CDLL('libGLESv2.so.2')
    display = bind(e, 'eglGetDisplay', P, P)(None)
    if not bind(e, 'eglInitialize', I, P, P, P)(display, None, None):
        raise RuntimeError('No EGL display')
    config, count = P(), I()
    attrs = ints(0x3033, 1, 0x3040, 64, 0x3024, 8, 0x3023, 8, 0x3022, 8, 0x3021, 8, 0x3038)
    bind(e, 'eglChooseConfig', I, P, P, P, I, P)(display, attrs, c.byref(config), 1, c.byref(count))
    if count.value < 1:
        raise RuntimeError('No GLES 3 RGBA8 configuration')
    ctx = bind(e, 'eglCreateContext', P, P, P, P, P)(display, config, None, ints(0x3098, 3, 0x3038))
    surface = bind(e, 'eglCreatePbufferSurface', P, P, P, P)(display, config, ints(0x3057, 28, 0x3056, 16, 0x3038))
    if not ctx or not surface or not bind(e, 'eglMakeCurrent', I, P, P, P, P)(display, surface, surface, ctx):
        raise RuntimeError('Cannot bind test surface')
    print(bind(g, 'glGetString', S, I)(0x1F01).decode())
    return e, display, g


def compile_shader(path, kind):
    shader = bind(gl, 'glCreateShader', I, I)(kind)
    source = S(path.read_bytes())
    bind(gl, 'glShaderSource', None, I, I, P, P)(shader, 1, c.byref(source), None)
    bind(gl, 'glCompileShader', None, I)(shader)
    ok = I()
    bind(gl, 'glGetShaderiv', None, I, I, P)(shader, 0x8B81, c.byref(ok))
    if not ok.value:
        error = c.create_string_buffer(4096)
        bind(gl, 'glGetShaderInfoLog', None, I, I, P, P)(shader, len(error), None, error)
        raise RuntimeError(f'{path} {error.value!r}')
    return shader


def transfer(profile, x):
    if profile == 'RFLOG':
        return 64 + 120 * math.log2(1 + x / .03)
    if profile == 'SLOG3':
        return 420 + 261.5 * math.log10((x + .01) / .19) if x >= .01125 else 95 + x * 76.2102946929 / .01125
    if profile == 'SLOG2':
        return 64 + 876 * (.432699 * math.log10(x * 155 / 219 / .9 + .037584) + .646596)
    if profile == 'LOGC3':
        return 1023 * (.247190 * math.log10(5.555556*x+.052272) + .385537 if x > .010591 else 5.367655*x+.092809)
    if profile == 'VLOG':
        return 1023 * (.241514 * math.log10(x+.00873) + .598206 if x >= .01 else 5.6*x+.125)
    raise ValueError(profile)


def pack(samples, bits):
    if bits == 16:
        return struct.pack('<32H', *samples)
    n = 4 if bits == 10 else 2
    shift = bits-8
    data = bytearray()
    for start in range(0, 32, n):
        group = samples[start:start+n]
        data.extend(q >> shift for q in group)
        data.append(sum((q % (1 << shift)) << (i * shift) for i, q in enumerate(group)))
    return bytes(data)


def fixture(bits, cfa):
    white = (1 << min(bits, 14))-1
    offset = (63, 66, 65, 68)
    wb = [1.75 if s == cfa else 1.55 if s == cfa ^ 3 else 1.125 if s < 2 else 1.0625 for s in range(4)]
    gain = [a / (white-b) for a, b in zip(wb, offset)]
    plane, packed = [], []
    for y in range(20):
        row = []
        for x in range(32):
            site = x%2 + (y%2)*2
            # A biased ramp, one black region and one full saturation region.
            code = round(.004*(x + 2*y + 9*site) / gain[site])
            row.append(white if x >= 26 else offset[site] + (code if x >= 6 else 0))
        plane.append([(v-offset[i])*gain[i] for i, v in zip((x%2+2*(y%2) for x in range(32)),row)])
        packed.append(pack(row, bits))
    return plane, (b'\xa5'*8).join(packed), offset, gain, (wb[cfa], (wb[cfa^1]+wb[cfa^2])*.5, wb[cfa^3])


def test_variant(path, vert):
    bits, cfa, profile = path.stem.split('_')
    bits, cfa = int(bits), int(cfa)
    frag = compile_shader(path, 0x8B30)
    p = bind(gl, 'glCreateProgram', I)()
    for shader in (vert, frag):
        bind(gl, 'glAttachShader', None, I, I)(p, shader)
    bind(gl, 'glLinkProgram', None, I)(p)
    linked = I()
    bind(gl, 'glGetProgramiv', None, I, I, P)(p, 0x8B82, c.byref(linked))
    if not linked.value:
        raise RuntimeError(f'{path} link failure')
    bind(gl, 'glUseProgram', None, I)(p)

    def location(name):
        return bind(gl, 'glGetUniformLocation', I, I, S)(p, name)

    plane, data, black, gain, head = fixture(bits, cfa)
    bind(gl, 'glUniform1i', None, I, I)(location(b'raw'), 0)
    bind(gl, 'glUniform4f', None, I, F, F, F, F)(location(b'black'), *black)
    bind(gl, 'glUniform4f', None, I, F, F, F, F)(location(b'gain'), *gain)
    bind(gl, 'glUniform3f', None, I, F, F, F)(location(b'head'), *head)
    matrix = (F*9)(1,0,0,0,1,0,0,0,1)
    bind(gl, 'glUniformMatrix3fv', None, I, I, I, P)(location(b'color'), 1, 0, matrix)
    tex = I()
    bind(gl, 'glGenTextures', None, I, P)(1, c.byref(tex))
    bind(gl, 'glBindTexture', None, I, I)(0x0DE1, tex)
    for attr in (0x2801, 0x2800):
        bind(gl, 'glTexParameteri', None, I, I, I)(0x0DE1, attr, 0x2600)
    words = bits == 16
    width = 32 if words else 4*bits
    set_pixel = bind(gl, 'glPixelStorei', None, I, I)
    set_pixel(0x0CF5, 1)
    set_pixel(0x0CF2, width+(4 if words else 8))
    bind(gl, 'glTexStorage2D', None, I, I, I, I, I)(0x0DE1, 1, 0x8234 if words else 0x8232, width, 20)
    bind(gl, 'glTexSubImage2D', None, I,I,I,I,I,I,I,I,P)(0x0DE1,0,0,0,width,20,0x8D94,0x1403 if words else 0x1401,data)
    bind(gl, 'glDisable', None, I)(0x0BD0)
    for w,h,scale in [(28,16,1), (16,9,1.75)]:
        bind(gl, 'glViewport', None, I,I,I,I)(0,0,w,h)
        bind(gl, 'glUniform3f', None, I, F, F, F)(location(b'origin'), 1.5, 9.5+h*scale*.5, scale)
        bind(gl, 'glDrawArrays', None, I,I,I)(4,0,3)
        buf = (c.c_ubyte * (w*h*4))()
        bind(gl, 'glReadPixels', None, I,I,I,I,I,I,P)(0,0,w,h,0x1908,0x1401,buf)
        error = bind(gl, 'glGetError', I)()
        if error:
            raise RuntimeError(f'{path} glError {error:#x}')
        for y in range(h):
            for x in range(w):
                a,b = 1.5+(x+.5)*scale, 9.5+(h*.5-y-.5)*scale
                if 24 < a < 28:
                    continue
                def interpolate(site):
                    i,j = site%2,site//2
                    xx,yy = i+2*int((a-i)/2),j+2*int((b-j)/2)
                    fx,fy = (a-xx)/2,(b-yy)/2
                    return sum(plane[yy+2*t][xx+2*s]*(fx if s else 1-fx)*(fy if t else 1-fy)
                               for t in range(2) for s in range(2))
                rgb = [interpolate(cfa), .5*(interpolate(cfa^1)+interpolate(cfa^2)), interpolate(cfa^3)]
                if a >= 28:
                    rgb = [max(rgb)]*3
                for k, v in enumerate(rgb):
                    expected = round(transfer(profile, v) * 255 / 1023)
                    got = buf[(y*w+x)*4+k]
                    if abs(expected - got) > 1:
                        raise AssertionError((path.name,x,y,k,expected,got))
    bind(gl, 'glDeleteTextures', None, I, P)(1, c.byref(tex))
    bind(gl, 'glDeleteProgram', None, I)(p)
    bind(gl, 'glDeleteShader', None, I)(frag)


if __name__ == '__main__':
    base = Path(sys.argv[1])
    egl, dpy, gl = open_gl(Path(sys.argv[2]) if len(sys.argv) > 2 else None)
    try:
        vs = compile_shader(base/'log.vert', 0x8B31)
        shaders = sorted(base.glob('*.frag'))
        if len(shaders) != 60:
            raise RuntimeError('Expected all 60 variants from PortableLogTest')
        for fs in shaders:
            test_variant(fs, vs)
        print('PortableLog GPU passed: 60 shader variants, two scales, tolerance 1 RGB code')
    finally:
        bind(egl, 'eglMakeCurrent', I, P,P,P,P)(dpy, None, None, None)
        bind(egl, 'eglTerminate', I, P)(dpy)
