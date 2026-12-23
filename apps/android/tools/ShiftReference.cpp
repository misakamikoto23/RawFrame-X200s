// Desktop-only measurement. Reuse the application's linear reference
// demosaic and alignment on untone-mapped scene RGB. No image is saved.
#include "../../../core/src/shift_merge.h"
#include <vector>

#ifdef _WIN32
#define API extern "C" __declspec(dllexport)
#else
#define API extern "C" __attribute__((visibility("default")))
#endif
using namespace shift;
using namespace shift::merge_detail;
API int develop(const unsigned short* sensor,const float* md,int cfa,float* out){
    if(!sensor||!md||!out||cfa<0||cfa>3)return 0;
    Camera cam;float eye[9]={1,0,0,0,1,0,0,0,1};
    if(!cam.init(md,eye))return 0;
    std::vector<Tile> t(1);
    for(int y=0;y<H;y+=TH)for(int x=0;x<W;x+=TW){
        reference(t[0],sensor,cam,cfa,x,y);
        for(int j=0;j<TH;j++)for(int i=0;i<TW;i++){
            const RGB& v=t[0].base[j+B][i+B];
            float *p=out+3*((y+j)*W+(x+i));
            for(int k=0;k<3;k++)p[k]=large(0.f,dot(md+9+3*k,v.r,v.g,v.b));
        }
    }
    return 1;
}
API int motions(const unsigned short* ref,const unsigned short* other,const float* r,
                const float* v,int cfa,float* xy){
    if(!ref||!other||!r||!v||!xy||cfa<0||cfa>3)return 0;
    int x=cfa^1,y=cfa^2;
    std::vector<unsigned char> area(SCRATCH_BYTES+15);
    void* p=reinterpret_cast<void*>((reinterpret_cast<__UINTPTR_TYPE__>(area.data())+15)&~static_cast<__UINTPTR_TYPE__>(15));
    Grid g;
    if(!align(ref,other,cfa,p,g,v[18],(r[x]+r[y])*.5f,(v[x]+v[y])*.5f,r[4],v[4]))return 0;
    for(int j=0;j<H;j++)for(int i=0;i<W;i++){
        Motion m=sample(g,i,j);
        if(m.confidence<=.04f){
            if(g.inliers<192||g.confidence<=.22f){xy[0]=xy[1]=-200.f;xy+=2;continue;}
            m=modelAt(g,i,j);
        }
        xy[0]=i+m.dx;xy[1]=j+m.dy;xy+=2;
    }
    return 1;
}
