"""Synthetic, uncompressed and losslessly compressed Bayer DNG fixtures for RawFrame."""
from pathlib import Path
import sys
import struct
import numpy as np

BASE=Path(__file__).resolve().parent
TOOLS=BASE.parent/'rawdng_tools'
sys.path.insert(0,str(TOOLS/'lib'))
sys.path.insert(0,str(BASE.parent/'rawnext'/'tools'))
import rawpy

def pack10(im):
    q=im.reshape(-1,4)
    b=np.zeros((len(q),5),np.uint8)
    b[:,0]=q[:,0]>>2
    b[:,1]=(q[:,0]<<6)|(q[:,1]>>4)
    b[:,2]=(q[:,1]<<4)|(q[:,2]>>6)
    b[:,3]=(q[:,2]<<2)|(q[:,3]>>8)
    b[:,4]=q[:,3]
    return b.tobytes()

def jpeg(im):
    h,w=im.shape
    def segment(marker,payload):
        return struct.pack('>HH',0xff00+marker,2+len(payload))+payload
    b=b'\xff\xd8'
    b+=segment(0xc4,bytes((0,0,0,0,11))+bytes(12)+bytes(range(11)))
    b+=segment(0xc3,struct.pack('>BHH',10,h,w//2)+bytes((2,1,0x11,0,2,0x11,0)))
    b+=segment(0xda,bytes((2,1,0,2,0,1,0,0)))
    # Simple canonical category codes, 4 bits each. Lossless JPEG predictor 1.
    prev=np.roll(im,2,axis=1)
    prev[0,:2]=512
    prev[1:,:2]=im[:-1,:2]
    diff=(im.view('i2')-prev.view('i2')).reshape(-1).astype('i4')
    cat=np.floor(np.log2(np.maximum(abs(diff),1))).astype('i4')+(diff!=0)
    token=(cat<<cat)+np.where(diff<0,diff+(1<<cat)-1,diff)
    lengths=cat+4
    data=[]
    for i in range(0,len(token),262144):
        t=token[i:i+262144,None]
        positions=np.arange(13,-1,-1)
        data.append(((t>>positions)&1)[positions<lengths[i:i+262144,None]].astype('u1'))
    bits=np.concatenate(data)
    bits=np.pad(bits,(0,-len(bits)%8),constant_values=1)
    return b+np.packbits(bits).tobytes().replace(b'\xff',b'\xff\0')+b'\xff\xd9'

def dng(im,bits=10,compression=1,rows=None,tile=False,index=0):
    h,w=im.shape
    if rows is None: rows=h
    with next(TOOLS.glob('RF*.dng')).open('rb') as f:
        b=bytearray(f.read(4096))
    k=struct.unpack_from('<H',b,8)[0]
    tags={}
    for j in range(k):
        t,ty,n,v=struct.unpack_from('<HHII',b,10+j*12)
        tags[t]=(ty,n,v)
    struct.pack_into('<II',b,tags[50720][2],w,h)
    struct.pack_into('<IIII',b,tags[50829][2],0,0,h,w)
    struct.pack_into('8B',b,tags[51043][2],index,0,0,0,0,0,0,0)
    tags[256]=(4,1,w)
    tags[257]=(4,1,h)
    tags[258]=(3,1,bits)
    tags[259]=(3,1,compression)
    units=[]
    for sy in range(0,h,rows):
        a=im[sy:sy+rows]
        if tile and len(a)!=rows:a=np.pad(a,((0,rows-len(a)),(0,0)))
        units.append(jpeg(a) if compression==7 else pack10(a) if bits==10 else a.tobytes())
    n=len(units)
    sizes=list(map(len,units))
    offsets=[4096+sum(sizes[:i]) for i in range(n)]
    if tile:
        for t in (273,278,279):del tags[t]
        tags[322]=(4,1,w)
    tags[323 if tile else 278]=(4,1,rows)
    for t,val,pos in ((324 if tile else 273,offsets,2304),(325 if tile else 279,sizes,3072)):
        struct.pack_into(f'<{n}I',b,pos,*val)
        tags[t]=(4,n,pos if n>1 else val[0])
    struct.pack_into('<H',b,8,len(tags))
    for i,t in enumerate(sorted(tags)):
        struct.pack_into('<HHII',b,10+i*12,t,*tags[t])
    struct.pack_into('<I',b,10+12*len(tags),0)
    return b+b''.join(units)

def pattern(h=384,w=512):
    a=np.random.default_rng(123).integers(0,1024,(h,w),dtype='u2')
    a[0,:4]=0,1023,0,1023
    return a
if __name__=='__main__':
    import io
    h,w=(3072,4096) if '--full' in sys.argv else (384,512)
    x=pattern(h,w)
    for name,bits,c,rows,tile in [('original',16,1,h,False),('t10',10,1,h,False),('jpg',10,7,h,False),
                ('jpg_multiple',10,7,h//3,False),('jpg_tiles',10,7,h//3,True)]:
        bb=dng(x,bits,c,rows,tile)
        p=BASE/(name+'.dng')
        p.write_bytes(bb)
        try:
            with rawpy.imread(io.BytesIO(bb)) as raw:
                a=raw.raw_image
                print(name,len(bb),raw.sizes,a.shape, np.count_nonzero(a!=x),a.ravel()[:4], raw.white_level,flush=True)
        except Exception as e:
            print(name,e,flush=True)
