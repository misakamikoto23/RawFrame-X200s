"""Build bridge.cpp with g++ -std=c++17 -O3 -shared -static -o bridge.dll.
Tests are synthetic only. Decoder cross-check requires rawpy and NumPy."""
from pathlib import Path
import ctypes as C
import io
import struct
import sys
import time
import numpy as np

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / 'rawdng_tools' / 'lib'))
import rawpy

lib = C.CDLL(str(HERE / 'bridge.dll'))
P, I, N = C.c_void_p, C.c_int, C.c_size_t
lib.encode.argtypes = P,I,I,I,P,N
lib.encode.restype = N
lib.decode.argtypes = P,N,P,I,I,I
lib.decode.restype = I
rng = np.random.default_rng(5713)

def encode(img):
    h,w = img.shape
    src = img.ctypes.data
    assert img.dtype == np.uint16 and img.strides[1] == 2
    stride = img.strides[0] // 2
    limit = 4*w*h+128
    packed = np.empty(limit,dtype=np.uint8)
    size = lib.encode(src,stride,w,h,packed.ctypes.data,limit)
    assert size > 0
    dst = np.full((h,stride+2),65535,dtype=np.uint16)
    assert lib.decode(packed.ctypes.data,size,dst.ctypes.data,stride+2,w,h)
    assert np.all(dst[:,:w] == img)
    assert np.all(dst[:,w:] == 65535)
    if w*h < 20000:
        # Exact-fit and constrained destinations, including at stuffing boundaries.
        exact = np.full(size+4,211,dtype=np.uint8)
        assert lib.encode(src,stride,w,h,exact.ctypes.data,size) == size
        assert np.array_equal(exact[:size],packed[:size])
        assert np.all(exact[size:] == 211)
        for cap in [0,60,64,size-1,size//2]:
            exact.fill(211)
            assert not lib.encode(src,stride,w,h,exact.ctypes.data,cap)
            assert np.all(exact[cap:] == 211)
        for cap in [0,60,64,size-1,size//2]:
            assert not lib.decode(packed.ctypes.data,cap,dst.ctypes.data,stride+2,w,h)
    return bytes(packed[:size])

def dng(img, rows):
    h,w = img.shape
    assert not h%rows
    tiles = [encode(img[y:y+rows]) for y in range(0,h,rows)]
    offsets = [4096]
    for tile in tiles[:-1]:
        offsets.append(offsets[-1]+len(tile))
    fields = {}
    def add(tag, kind, values):
        if isinstance(values, bytes):
            data = values
            count = len(data)
        else:
            fmt = {1:'B',3:'H',4:'I',5:'I',10:'i'}[kind]*len(values)
            data = struct.pack('<'+fmt,*values)
            count = len(values)//2 if kind in (5,10) else len(values)
        fields[tag] = (kind,count,data)
    for key,value in [(254,0),(256,w),(257,h),(322,w),(323,rows),(50717,1023)]:
        add(key,4,[value])
    for key,value in [(258,10),(259,7),(262,32803),(274,1),(277,1),(284,1),(50711,1),(50778,21)]:
        add(key,3,[value])
    for key,value in [(271,b'Lab\0'),(272,b'Synthetic\0'),(50708,b'Lab Synthetic\0')]:
        add(key,2,value)
    for key,value in [(33422,[0,1,1,2]),(50706,[1,4,0,0]),(50707,[1,1,0,0]),(50710,[0,1,2])]:
        add(key,1,value)
    add(324,4,offsets)
    add(325,4,[len(tile) for tile in tiles])
    add(33421,3,[2,2])
    add(50713,3,[2,2])
    add(50714,3,[64]*4)
    add(50719,4,[0,0])
    add(50720,4,[w,h])
    add(50721,10,[1,1,0,1,0,1,0,1,1,1,0,1,0,1,0,1,1,1])
    add(50728,5,[1,2,1,1,1,2])
    add(50829,4,[0,0,h,w])
    hdr = bytearray(4096)
    struct.pack_into('<2sHIH',hdr,0,b'II',42,8,len(fields))
    pos = 1024
    for i,(tag,(kind,count,data)) in enumerate(sorted(fields.items())):
        if len(data)>4:
            hdr[pos:pos+len(data)] = data
            data,pos = struct.pack('<I',pos),(pos+len(data)+3)&~3
        struct.pack_into('<HHI4s',hdr,10+i*12,tag,kind,count,data)
    assert pos<=4096
    payload = bytes(hdr) + b''.join(tiles)
    with rawpy.imread(io.BytesIO(payload)) as im:
        rd = im.raw_image
        assert rd.shape==img.shape
        assert np.array_equal(rd,img), (np.count_nonzero(rd!=img),np.max(np.abs(rd.astype(int)-img)))
    print(w,h,rows,'tiles',len(tiles),'MiB',round(len(payload)/2**20,3),'LibRaw max error 0')

def bench(img):
    h,w = img.shape
    buf = np.empty(4*h*w+128,dtype=np.uint8)
    enc = lambda: lib.encode(img.ctypes.data,img.strides[0]//2,w,h,buf.ctypes.data,buf.nbytes)
    size=enc()
    assert size
    samples=[]
    for run in range(7):
        before=time.perf_counter()
        assert enc()==size
        samples.append(time.perf_counter()-before)
    print('x86 single thread, median ms',round(np.median(samples)*1e3,2),'MP/s',round(w*h/np.median(samples)/1e6,2))

if __name__ == '__main__':
    print('LibRaw', rawpy.libraw_version)
    for h in (1,2,3,7,23):
        for w in (2,4,6,12,16,26,64,94,512):
            for hi in (1,4,16,1024):
                img = rng.integers(0,hi,(h,w+8),dtype=np.uint16)[:,:w]
                encode(img)
    for v in (1024,2048,32767,65535):
        img = np.array([[0,0],[v,0]],dtype=np.uint16)
        output = np.zeros(128,dtype=np.uint8)
        assert not lib.encode(img.ctypes.data,2,2,2,output.ctypes.data,output.nbytes)
    # Every residual from -1023 through +1023 in both of the interleaved channels.
    ramp=np.arange(1024,dtype=np.uint16)
    cases=np.empty((1024,4),dtype=np.uint16)
    cases[:,0]=cases[:,3]=ramp
    cases[:,1]=cases[:,2]=0
    encode(cases)
    h,w = 3072,4096
    noise = rng.normal(0,9,(h,w)).round().astype(np.int16)
    img = np.clip(np.arange(w,dtype=np.int16)[None,:]//4+noise,0,1023).astype(np.uint16)
    for rows in (256,512,h):
        dng(img,rows)
    bench(img)
    img = rng.integers(0,1024,(h,w),dtype=np.uint16)
    dng(img,256)
    bench(img)
    img[:] = 0
    img[:,2::4]=1023
    img[:,3::4]=1023
    dng(img,256)
    img[:]=512
    dng(img,256)
