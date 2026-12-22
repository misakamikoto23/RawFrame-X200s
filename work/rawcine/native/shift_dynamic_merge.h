#pragma once
#include "shift_dynamic_align.h"
#include "shift_merge.h"

// Portable Camera2 uses tightly packed RAW16 and a variable-sized grid per
// input frame. The optical model, noise weights, local support, demosaic,
// high-light recovery and linear signal units are shared with the X200s path.
namespace shift_dynamic {
struct MergeLayout {
    using MotionGrid=Grid;
    int width,height,gw,gh;
    const Grid& at(const void* grids,int i)const{return gridAt(grids,i,width,height);}
    const Motion& cell(const Grid& g,int i,int j)const{return g.cells[j*gw+i];}
    Motion motion(const Grid& g,float x,float y)const{return sample(g,x,y,width,height);}
};

// Frames and metadata are already in reference-first order. Each 19th float
// includes any measured exposure adjustment. Do not multiply by Grid::gain
// again. A stripe of 'rows' input lines writes 24*w*rows bytes of RGB16,
// without retaining an extra NV21 image or applying a display curve.
inline bool merge(const unsigned short* const* frames,const void* grids,const float* metadata,
                  int cfa,int y0,int rows,void* scratch,int* supported,int count,bool hdr,
                  unsigned short* rgb,int extraStops,int w,int h){
    if(!dimensions(w,h)||!rgb||hdr!=(count==48)||
       (reinterpret_cast<__UINTPTR_TYPE__>(grids)&15))return false;
    return shift::merge_detail::render(frames,grids,metadata,cfa,y0,rows,nullptr,scratch,true,supported,
        count,hdr,rgb,extraStops,MergeLayout{w,h,(w+63)/64,(h+63)/64});
}
} // namespace shift_dynamic
