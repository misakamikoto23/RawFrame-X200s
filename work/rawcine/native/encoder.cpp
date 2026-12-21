#include "sof3.h"

// TIFF FillOrder=1. Four consecutive sensor values occupy 40 bits, MSB first.
// Detect high bits in every source sample so a wider sensor mode is never truncated.
static size_t pack10(const uint16_t* in, int stride, int w, int h, uint8_t* dst, size_t cap){
    if(w<=0||h<=0||stride<w||(w&3)||cap<(size_t)w*h*5/4)return 0;
    uint8_t* out=dst;
    unsigned combined=0;
    for(int y=0;y<h;++y){
        const uint16_t* x=in+(size_t)y*stride;
        for(int i=0;i<w;i+=4,x+=4,out+=5){
            unsigned a=x[0],b=x[1],c=x[2],d=x[3];
            combined|=a|b|c|d;
            out[0]=a>>2;out[1]=(a<<6)|(b>>4);out[2]=(b<<4)|(c>>6);
            out[3]=(c<<2)|(d>>8);out[4]=d;
        }
    }
    return combined>1023?0:(size_t)(out-dst);
}
static bool same10(const uint16_t* in,int stride,int w,int h,const uint8_t* p){
    for(int y=0;y<h;y++){
        const uint16_t* row=in+(size_t)y*stride;
        for(int x=0;x<w;x+=4,p+=5){
            uint64_t bits=((uint64_t)p[0]<<32)|((uint32_t)p[1]<<24)|(p[2]<<16)|(p[3]<<8)|p[4];
            for(int b=0;b<4;b++)if(row[x+b]!=((bits>>(30-10*b))&1023))return false;
        }
    }
    return true;
}
static int codec(int mode,const uint16_t* src,int stride,int w,int h,uint8_t* dst,size_t capacity,uint16_t* scratch){
    if(!src||!dst||stride<w||w!=4096||h!=256)return -1;
    size_t n=mode==1?pack10(src,stride,w,h,dst,capacity):encode_sof3(src,stride,w,h,dst,capacity);
    if(n==0)return 0;
    if(scratch){
        if(mode==1){if(!same10(src,stride,w,h,dst))return -2;}
        else{
            if(!decode_sof3(dst,n,scratch,w,w,h))return -3;
            for(int i=0;i<h;i++)for(int j=0;j<w;j++)
                if(src[(size_t)i*stride+j]!=scratch[i*w+j])return -4;
        }
    }
    return (int)n;
}
#if defined(_WIN32)
extern "C" __declspec(dllexport) int rawblock(int mode,const uint16_t* src,int stride,int w,int h,uint8_t* dst,size_t capacity,uint16_t* scratch){
    return codec(mode,src,stride,w,h,dst,capacity,scratch);
}
#else
#include <jni.h>
#include "monitor.h"
#include "shift_jni.h"
extern "C" JNIEXPORT jint JNICALL Java_lab_x200s_raw_PixelCodec_block(JNIEnv* env,jclass,jint mode,jobject input,jint strideBytes,jint index,jobject output,jobject tmp){
    constexpr int w=4096,h=256;
    if(index<0||index>=12||strideBytes<w*2||strideBytes>65536||(strideBytes&1)||
       !input||!output||(mode!=1&&mode!=2))return -5;
    if(env->GetDirectBufferCapacity(input)<(jlong)strideBytes*((index+1)*h-1)+w*2||
       (tmp&&env->GetDirectBufferCapacity(tmp)<w*h*2))return -6;
    const uint8_t* p=(const uint8_t*)env->GetDirectBufferAddress(input);
    uint8_t* q=(uint8_t*)env->GetDirectBufferAddress(output);
    jlong cap=env->GetDirectBufferCapacity(output);
    uint16_t* verify=tmp?(uint16_t*)env->GetDirectBufferAddress(tmp):nullptr;
    if(!p||!q||cap<=0||(tmp&&!verify))return -7;
    return codec(mode,(const uint16_t*)(p+(size_t)index*h*strideBytes),strideBytes/2,w,h,q,cap,verify);
}
#endif
