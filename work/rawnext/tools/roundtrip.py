"""Host-side exact sample check. ABI matches native/encoder.cpp built as pixel.dll.
Use an existing 4096x3072 one-strip RawFrame 1.0 DNG. Windows, NumPy and rawpy.
This exercise creates no output images. The existing header and camera tags are reused.
"""
from pathlib import Path
import ctypes as C
import numpy as np
import struct, io, sys, json
import rawpy
def test(dll,source):
    lib=C.CDLL(str(Path(dll).resolve()))
    lib.rawblock.argtypes=(C.c_int,C.c_void_p,C.c_int,C.c_int,C.c_int,C.c_void_p,C.c_size_t,C.c_void_p)
    lib.rawblock.restype=C.c_int
    orig=Path(source)
    with rawpy.imread(str(orig)) as image:
        im=image.raw_image.copy()
    assert im.shape==(3072,4096) and im.dtype==np.uint16 and im.max()<=1023
    with orig.open('rb') as src:
        header=bytearray(src.read(4096))
    data=[]
    for codec in (1,2):
        b=header.copy()
        n=struct.unpack_from('<H',b,8)[0]
        tags={}
        for i in range(n):
            t,kind,num,offset=struct.unpack_from('<HHII',b,10+i*12)
            tags[t]=(kind,num,offset)
        blocks=[]
        dest=np.empty(4096*256*2+256,dtype='u1')
        check=np.empty((256,4096),dtype='u2')
        for y in range(0,3072,256):
            row=im[y:y+256]
            size=lib.rawblock(codec,row.ctypes.data,4096,4096,256,dest.ctypes.data,dest.size,check.ctypes.data)
            assert size>0
            blocks.append(dest[:size].tobytes())
        bad=row.copy()
        bad[-1,-1]=1024
        assert lib.rawblock(codec,bad.ctypes.data,4096,4096,256,dest.ctypes.data,dest.size,0)==0
        tags[258]=(3,1,10)
        if codec==1:
            tags[279]=(4,1,sum(map(len,blocks)))
        else:
            tags[259]=(3,1,7)
            for x in [273,278,279]:
                del tags[x]
            tags[322]=(4,1,4096)
            tags[323]=(4,1,256)
            lengths=list(map(len,blocks))
            for tag,pos,values in [(324,3200,[4096+sum(lengths[:i]) for i in range(12)]),(325,3400,lengths)]:
                tags[tag]=(4,12,pos)
                struct.pack_into('<12I',b,pos,*values)
        struct.pack_into('<H',b,8,len(tags))
        for i,t in enumerate(sorted(tags)):
            struct.pack_into('<HHII',b,10+12*i,t,*tags[t])
        struct.pack_into('<I',b,10+12*len(tags),0)
        encoded=bytes(b)+b''.join(blocks)
        with rawpy.imread(io.BytesIO(encoded)) as dec:
            diff=dec.raw_image.astype(np.int32)-im
            err=int(np.max(np.abs(diff)))
            count=int(np.count_nonzero(diff))
            assert err==count==0
        data.append(dict(mode=codec,bytes=len(encoded),originalBytes=orig.stat().st_size,compared=int(im.size),
                         different=count,maxError=err,rejectOverflow=True,libraw=list(rawpy.libraw_version)))
    return data
if __name__=='__main__':
    print(json.dumps(test(sys.argv[1],sys.argv[2]),indent=2))
