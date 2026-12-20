#pragma once
#include <stddef.h>
#include <stdint.h>

// Preview-only path. The encoder's buffer is read synchronously and never modified.
namespace rawframe_mon {
constexpr int w=640,h=360,sw=h/2,sh=128;

template<int step>
inline void sample(const uint16_t* p, int width, int height, uint32_t* out) {
    const uint16_t* uv=p+width*height;
    for(int row=0;row<h;row++){
        const int y=step==0?row*height/h:row*step+(step-1)/2;
        const uint16_t* line=p+y*width;
        const uint16_t* chroma=uv+(y/2)*width;
        for(int col=0;col<w;col++){
            const int x=step==0?col*width/w:col*step+(step-1)/2;
            const int cx=x&~1;
            // Center 2x2 footprint and its matching chroma pair at UHD.
            unsigned luma;
            if constexpr(step==6||step==2)
                luma=(unsigned(line[x])+line[x+1]+line[x+width]+line[x+width+1]+128)>>8;
            else luma=line[x]>>6;
            *out++=luma|((uint32_t(chroma[cx])>>6)<<10)|((uint32_t(chroma[cx+1])>>6)<<20);
        }
    }
}

inline int cv(int x){return x<0?0:(x>1023?1023:x);}

// 33^3 cube in Android RGBA_8888 byte order. Tetrahedral interpolation in
// S-Log3 code space, using four lattice values and five bits of fraction.
inline uint32_t tetra(const uint32_t* cube,int r,int g,int b){
    const uint32_t* v=cube+(r>>5)+33*(g>>5)+1089*(b>>5);
    int x=r&31, y=g&31, z=b&31, i=1, j=33, k=1089;
    if(x<y){int a=x;x=y;y=a;a=i;i=j;j=a;}
    if(y<z){int a=y;y=z;z=a;a=j;j=k;k=a;}
    if(x<y){int a=x;x=y;y=a;a=i;i=j;j=a;}
    unsigned a=v[0],c=v[i],d=v[i+j],e=v[1123];
    constexpr unsigned rb=0x00ff00ffu,gr=0x0000ff00u;
    unsigned rb0=(a&rb)*(32-x)+(c&rb)*(x-y)+(d&rb)*(y-z)+(e&rb)*z+0x00100010u;
    unsigned g0=(a&gr)*(32-x)+(c&gr)*(x-y)+(d&gr)*(y-z)+(e&gr)*z+0x1000u;
    return 0xff000000u|((rb0>>5)&rb)|((g0>>5)&gr);
}

inline void render(const uint32_t* src,uint32_t* out,const uint32_t* cube,uint32_t* wave,int zebra){
    if(wave){
        volatile uint32_t* p=wave;
        for(int i=0;i<sw*sh;i++)p[i]=0;
    }
    const int threshold=zebra>0?(zebra*1023+99)/100:1024;
    for(int y=0;y<h;++y)for(int x=0;x<w;++x){
        const unsigned p=*src++;
        int v=p&1023,u=int((p>>10)&1023)-512,c=int(p>>20)-512;
        // Horizontal scope position follows portrait screen x, not sensor x.
        if(wave)++wave[((1023-v)>>3)*sw+((h-1-y)>>1)];
        int r=cv(v+((6450*c+2048)>>12)),g=cv(v+((-767*u-1917*c+2048)>>12)),
            b=cv(v+((7601*u+2048)>>12));
        uint32_t rgb=cube?tetra(cube,r,g,b):(0xff000000u|(r>>2)|((g>>2)<<8)|((b>>2)<<16));
        if(v>=threshold){
            // Alternating bright/dark diagonals on the monitor only.
            int phase=(x+y)&15;
            if(phase<8)rgb=0xff000000u|((rgb&0x00fcfcfcu)>>2);
            if(phase<4)rgb+=0x00309ec0u;
        }
        *out++=rgb;
    }
    if(wave){
        for(int i=0;i<sw*sh;i++){
            unsigned count=wave[i];
            if(!count){wave[i]=0;continue;}
            // Low-density samples are visible, brighter traces indicate higher density.
            unsigned a=count>=16?255:66+count*12;
            // Premultiplied RGBA to match Bitmap.copyPixelsFromBuffer.
            wave[i]=(a<<24)|(((a*7)>>3)<<16)|(a<<8)|((a*5)>>3);
        }
    }
}
}

#if !defined(_WIN32)
#include <jni.h>
extern "C" JNIEXPORT jboolean JNICALL Java_lab_x200s_raw_LogMonitor_downsample(
        JNIEnv* e,jclass,jobject in,jint width,jint height,jobject sampled){
    using namespace rawframe_mon;
    if(!in||!sampled||width<2||height<2||width>8192||height>8192||(width&1)||(height&1)||
       e->GetDirectBufferCapacity(in)<jlong(width)*height*3||
       e->GetDirectBufferCapacity(sampled)<w*h*4)return JNI_FALSE;
    const uint16_t* p=(const uint16_t*)e->GetDirectBufferAddress(in);
    uint32_t* dst=(uint32_t*)e->GetDirectBufferAddress(sampled);
    if(!p||!dst)return JNI_FALSE;
    if(width==3840&&height==2160)sample<6>(p,width,height,dst);
    else if(width==1920&&height==1080)sample<3>(p,width,height,dst);
    else if(width==1280&&height==720)sample<2>(p,width,height,dst);
    else if(width==640&&height==360)sample<1>(p,width,height,dst);
    else sample<0>(p,width,height,dst);
    return JNI_TRUE;
}
extern "C" JNIEXPORT jboolean JNICALL Java_lab_x200s_raw_LogMonitor_convert(
        JNIEnv* e,jclass,jobject sampled,jobject pixels,jobject lut,jobject scope,jint zebra){
    using namespace rawframe_mon;
    if(!sampled||!pixels||e->GetDirectBufferCapacity(sampled)<w*h*4||
       e->GetDirectBufferCapacity(pixels)<w*h*4||
       (lut&&e->GetDirectBufferCapacity(lut)<33*33*33*4)||
       (scope&&e->GetDirectBufferCapacity(scope)<sw*sh*4)||zebra<0||zebra>100)return JNI_FALSE;
    const uint32_t* src=(const uint32_t*)e->GetDirectBufferAddress(sampled);
    uint32_t* dst=(uint32_t*)e->GetDirectBufferAddress(pixels);
    const uint32_t* cube=lut?(const uint32_t*)e->GetDirectBufferAddress(lut):nullptr;
    uint32_t* wave=scope?(uint32_t*)e->GetDirectBufferAddress(scope):nullptr;
    if(!src||!dst||(lut&&!cube)||(scope&&!wave))return JNI_FALSE;
    render(src,dst,cube,wave,zebra);
    return JNI_TRUE;
}
#endif
