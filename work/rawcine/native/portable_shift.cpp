#include <jni.h>
#include "shift_dynamic_merge.h"

#if defined(__ANDROID__) && defined(__arm__)
// The freestanding armv7 link has no compiler-rt. Correlation sums are
// bounded below 2^53, so combining two halves in fp64 is exact here.
extern "C" float __aeabi_ul2f(unsigned long long x){
    return float(double(unsigned(x>>32))*4294967296.0+double(unsigned(x)));
}
extern "C" float __aeabi_l2f(long long x){
    return float(double(int(x>>32))*4294967296.0+double(unsigned(x)));
}
#endif

// This library is independent of the X200s encoder and its fixed-size ABI.
// Java owns all file mappings and joins every stripe worker before closing them.
namespace {
using namespace shift_dynamic;
bool supported(int n){return n==16||n==32||n==48||n==64;}
void* buffer(JNIEnv* e,jobject object,jlong size,int align){
    if(!object||size<1||e->GetDirectBufferCapacity(object)<size+(align==16?15:0))return nullptr;
    auto p=reinterpret_cast<__UINTPTR_TYPE__>(e->GetDirectBufferAddress(object));
    if(align==16)p=(p+15)&~static_cast<__UINTPTR_TYPE__>(15);
    if(p&1u)return nullptr;
    return reinterpret_cast<void*>(p);
}
const unsigned short* raw(JNIEnv* e,jobject image,int w,int h){
    return static_cast<const unsigned short*>(buffer(e,image,2LL*w*h,2));
}
}
extern "C" JNIEXPORT jint JNICALL Java_lab_x200s_raw_PortableNativeShift_bytes(
        JNIEnv*,jclass,jint kind,jint w,jint h,jint n){
    if(!dimensions(w,h)||!supported(n))return 0;
    switch(kind){
        case 0:return n*gridBytes(w,h)+15;
        case 1:return scratchBytes(w,h)+15;
        case 2:return shift::MERGE_BYTES+15;
        default:return 0;
    }
}
extern "C" JNIEXPORT jboolean JNICALL Java_lab_x200s_raw_PortableNativeShift_find(
        JNIEnv* e,jclass,jobject ref,jobject frame,jint w,jint h,jint cfa,jint slot,
        jobject grids,jobject scratch,jfloatArray metadata,jfloatArray stats,jfloatArray start){
    if(!dimensions(w,h)||cfa<0||cfa>3||!stats||!metadata||e->GetArrayLength(stats)!=6)return JNI_FALSE;
    int length=e->GetArrayLength(metadata),n=length/19;
    if(n*19!=length||!supported(n)||slot<1||slot>=n)return JNI_FALSE;
    const auto a=raw(e,ref,w,h),b=raw(e,frame,w,h);
    void* g=buffer(e,grids,n*gridBytes(w,h),16);
    void* s=buffer(e,scratch,scratchBytes(w,h),16);
    if(!a||!b||!g||!s)return JNI_FALSE;
    float r[19],v[19],seed[6];
    e->GetFloatArrayRegion(metadata,0,19,r);
    e->GetFloatArrayRegion(metadata,19*slot,19,v);
    if(start){
        if(e->GetArrayLength(start)!=6)return JNI_FALSE;
        e->GetFloatArrayRegion(start,0,6,seed);
    }
    if(e->ExceptionCheck())return JNI_FALSE;
    Grid& grid=gridAt(g,slot,w,h);
    bool ok=align(a,b,w,h,cfa,s,grid,r,v,n==48,start?seed:nullptr);
    if(!ok)grid.valid=0;
    float values[6]={0,0,0,0,0,1};
    if(ok&&grid.valid){
        values[0]=grid.dx;values[1]=grid.dy;values[2]=grid.confidence;
        values[3]=float(grid.inliers);values[4]=1;values[5]=grid.gain;
    }
    e->SetFloatArrayRegion(stats,0,6,values);
    return e->ExceptionCheck()?JNI_FALSE:JNI_TRUE;
}
extern "C" JNIEXPORT jint JNICALL Java_lab_x200s_raw_PortableNativeShift_stripe(
        JNIEnv* e,jclass,jobjectArray planes,jobject grids,jfloatArray metadata,jint w,jint h,
        jint cfa,jint y,jint rows,jobject scratch,jobject linear,jint extraStops){
    int n=planes?e->GetArrayLength(planes):0;
    if(!dimensions(w,h)||!supported(n)||cfa<0||cfa>3||y<0||rows<1||rows>64||y>h-rows||
       (y&1)||(rows&1)||extraStops<0||extraStops>2||(extraStops&&n!=48)||
       !metadata||e->GetArrayLength(metadata)!=19*n)return -1;
    auto rgb=static_cast<unsigned short*>(buffer(e,linear,24LL*w*rows,2));
    auto g=buffer(e,grids,n*gridBytes(w,h),16);
    void* work=buffer(e,scratch,shift::MERGE_BYTES,16);
    if(!rgb||!g||!work)return -1;
    const unsigned short* frames[64];
    float md[64*19];
    e->GetFloatArrayRegion(metadata,0,19*n,md);
    if(e->ExceptionCheck())return -1;
    for(int i=0;i<n;i++){
        jobject f=e->GetObjectArrayElement(planes,i);
        if(!f){
            if(i==0||e->ExceptionCheck())return -1;
            frames[i]=nullptr;continue;
        }
        frames[i]=raw(e,f,w,h);
        e->DeleteLocalRef(f);
        if(!frames[i]||(i>0&&!gridAt(g,i,w,h).valid))return -1;
    }
    int supportedPixels=0;
    if(!merge(frames,g,md,cfa,y,rows,work,&supportedPixels,n,n==48,rgb,extraStops,w,h))return -1;
    return supportedPixels;
}
