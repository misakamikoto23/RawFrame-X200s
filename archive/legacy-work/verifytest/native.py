import ctypes as C
import os, io, sys
import fixtures as f
import numpy as np
import verify_dng as v

def native_plane():
    if os.name == 'nt':
        keep=os.add_dll_directory('C:/msys64/ucrt64/bin')
    lib=C.CDLL(str(f.BASE.parent/'sof3test'/'bridge.dll'))
    lib.encode.argtypes=[C.c_void_p,C.c_int,C.c_int,C.c_int,C.c_void_p,C.c_size_t]
    lib.encode.restype=C.c_size_t
    def native(plane):
        h,w=plane.shape
        dst=np.empty(h*w*4+512,dtype='u1')
        n=lib.encode(plane.ctypes.data,plane.strides[0]//2,w,h,dst.ctypes.data,len(dst))
        assert n>0
        return dst[:n].tobytes()
    return native

if __name__=='__main__':
    f.jpeg=native_plane()
    x=f.pattern(3072,4096)
    ref=v.load_reference(f.BASE/'original.dng')
    for rows in [256,512,1024,3072]:
        b=f.dng(x,10,7,rows,True)
        info=v.inspect_dng(io.BytesIO(b),"4096x3072",True,True,ref)
        print(rows,info['different_pixels'],info['max_abs_error'],info['bytes'],flush=True)
        assert info['different_pixels']==0
        if rows==256: (f.BASE/'native.dng').write_bytes(b)
