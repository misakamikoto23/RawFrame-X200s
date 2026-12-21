#pragma once
#include "shift_merge.h"

namespace shift_jni {
using namespace shift;
constexpr int N=64, PIXELS=W*H*2, OUT=2*W, Y=OUT*(2*H), ROWS=64;
static bool supportedCount(int n){return n==16||n==32||n==48||n==64;}
static void* buffer(JNIEnv* env,jobject obj,jlong bytes){
    if(!obj||env->GetDirectBufferCapacity(obj)<bytes)return nullptr;
    return env->GetDirectBufferAddress(obj);
}
static void* aligned(JNIEnv* env,jobject obj,jlong bytes){
    auto p=reinterpret_cast<__UINTPTR_TYPE__>(buffer(env,obj,bytes+15));
    return reinterpret_cast<void*>((p+15)&~static_cast<__UINTPTR_TYPE__>(15));
}
static const unsigned short* raw(JNIEnv* env,jobject obj){
    auto p=buffer(env,obj,PIXELS);
    return (reinterpret_cast<__UINTPTR_TYPE__>(p)&1)?nullptr:(const unsigned short*)p;
}
}
extern "C" JNIEXPORT jint JNICALL Java_lab_x200s_raw_ShiftFusion_bytes(JNIEnv*,jclass,jint type){
    using namespace shift_jni;
    return (type==0?sizeof(Grid)*N:type==1?SCRATCH_BYTES:MERGE_BYTES+3*ROWS*OUT)+15;
}
extern "C" JNIEXPORT jboolean JNICALL Java_lab_x200s_raw_ShiftFusion_match(
    JNIEnv* e,jclass,jobject ref,jobject img,jobject grids,jint i,jint cfa,jobject scratch,jfloatArray stats,
    jfloatArray metadata){
    using namespace shift_jni;
    auto a=raw(e,ref),b=raw(e,img);
    auto g=(Grid*)aligned(e,grids,N*sizeof(Grid));
    void* s=aligned(e,scratch,SCRATCH_BYTES);
    if(!a||!b||!g||!s||!metadata||i<=0||i>=N||cfa<0||cfa>3||!stats||e->GetArrayLength(stats)!=5)return JNI_FALSE;
    int length=e->GetArrayLength(metadata),count=length/19;
    if(length!=19*count||!supportedCount(count)||i>=count)return JNI_FALSE;
    auto& m=g[i];
    if(count==48){
        float r[19],v[19];
        e->GetFloatArrayRegion(metadata,0,19,r);
        e->GetFloatArrayRegion(metadata,i*19,19,v);
        int x=cfa^1,y=cfa^2;
        if(!shift::align(a,b,cfa,s,m,v[18],(r[x]+r[y])*.5f,(v[x]+v[y])*.5f,r[4],v[4]))m.valid=0;
    }else if(!shift::align(a,b,cfa,s,m))m.valid=0;
    float r[5]={m.dx,m.dy,m.confidence,float(m.inliers),float(m.valid)};
    e->SetFloatArrayRegion(stats,0,5,r);
    return JNI_TRUE;
}
extern "C" JNIEXPORT jint JNICALL Java_lab_x200s_raw_ShiftFusion_stripe(
    JNIEnv* e,jclass,jobjectArray images,jobject grids,jfloatArray metadata,jint cfa,jint y0,jint rows,
    jbyteArray out,jobject scratch,jobject linear,jint extraStops){
    using namespace shift_jni;
    int count=images?e->GetArrayLength(images):0;
    if(!supportedCount(count)||extraStops<0||extraStops>2||(count!=48&&extraStops)||
       !metadata||!out||e->GetArrayLength(metadata)!=19*count||
       e->GetArrayLength(out)!=Y+Y/2||rows<1||rows>ROWS||y0<0||y0>H-rows)return -1;
    auto rgb=(unsigned short*)buffer(e,linear,rows*2*OUT*6);
    if(!rgb||(reinterpret_cast<__UINTPTR_TYPE__>(rgb)&1))return -1;
    const unsigned short* frames[N];
    for(int i=0;i<count;++i){
        jobject frame=e->GetObjectArrayElement(images,i);
        if(!frame)return -1;
        frames[i]=raw(e,frame);
        e->DeleteLocalRef(frame);
        if(!frames[i])return -1;
    }
    auto g=(Grid*)aligned(e,grids,N*sizeof(Grid));
    auto s=(unsigned char*)aligned(e,scratch,MERGE_BYTES+3*ROWS*OUT);
    if(!g||!s)return -1;
    float levels[N*19];
    e->GetFloatArrayRegion(metadata,0,count*19,levels);
    auto dest=s+MERGE_BYTES;
    int supported=0;
    if(!shift::merge(frames,g,levels,cfa,y0,rows,dest,s,true,&supported,count,count==48,rgb,extraStops))return -1;
    e->SetByteArrayRegion(out,y0*2*OUT,rows*2*OUT,(jbyte*)dest);
    if(e->ExceptionCheck())return -1;
    e->SetByteArrayRegion(out,Y+y0*OUT,rows*OUT,(jbyte*)(dest+rows*2*OUT));
    return e->ExceptionCheck()?-1:supported;
}
