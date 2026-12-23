#pragma once
#include <stddef.h>
#include <stdint.h>
#if defined(__aarch64__) && defined(__ARM_NEON)
#include <arm_neon.h>
#endif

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

// One tile covers the exact 6x6 source footprint for a 640x360 monitor pixel,
// including the samples not used by the downsampled preview. A Bayer site is
// classified before white balance, demosaicing, highlight treatment and Log.
inline unsigned larger(unsigned a,unsigned b){return a>b?a:b;}
inline unsigned peak3(const uint16_t* p){return larger(larger(p[0],p[2]),p[4]);}
inline unsigned peak9(const uint16_t* p,size_t stride){
    return larger(larger(peak3(p),peak3(p+stride*2)),peak3(p+stride*4));
}
#if defined(__aarch64__) && defined(__ARM_NEON)
// Four six-site tiles per load. For [0 1 2 3 4 5], LD3 gives [0 3],
// [1 4], [2 5]. Reversing the middle pair keeps even and odd sites separate.
inline uint16x8_t rowPeaks(const uint16_t* src){
    uint16x8x3_t a=vld3q_u16(src);
    return vmaxq_u16(a.val[0],vmaxq_u16(vrev32q_u16(a.val[1]),a.val[2]));
}
inline uint16x8_t sitePeaks(const uint16_t* src,size_t stride){
    return vmaxq_u16(rowPeaks(src),vmaxq_u16(rowPeaks(src+stride*2),rowPeaks(src+stride*4)));
}
inline uint16x8_t alternate(unsigned a,unsigned b){
    return vreinterpretq_u16_u32(vdupq_n_u32(a|(b<<16))); // arm64-v8a little endian
}
#endif
inline int rawMask(const uint16_t* src,size_t stride,int cfa,int white,const float* black,
                   int percent,uint8_t* dst){
    if(!src||!dst||!black||stride<w*6||cfa<0||cfa>3||white<1||white>65535||
       percent<1||percent>100)return -1;
    unsigned limit[4],channel[4];
    for(int i=0;i<4;i++){
        if(!(black[i]>=0.f&&black[i]<white))return -1;
        // ceil(black + (white - black)*percent/100), independently for Gr and Gb.
        limit[i]=white-unsigned((white-double(black[i]))*(100-percent)/100);
        channel[i]=i==cfa?1u:i==3-cfa?4u:2u;
    }
#if defined(__aarch64__) && defined(__ARM_NEON)
    static_assert(w%8==0,"whole 8-tile groups required");
    const auto t0=alternate(limit[0],limit[1]),t1=alternate(limit[2],limit[3]);
    const auto m0=alternate(channel[0],channel[1]),m1=alternate(channel[2],channel[3]);
    auto four=[&](const uint16_t* p){
        const auto a=vandq_u16(vcgeq_u16(sitePeaks(p,stride),t0),m0);
        const auto b=vandq_u16(vcgeq_u16(sitePeaks(p+stride,stride),t1),m1);
        const auto bits=vmovn_u16(vorrq_u16(a,b));
        return vorr_u8(bits,vrev16_u8(bits));
    };
    auto any=vdup_n_u8(0);
    for(int y=0;y<h;y++){
        const uint16_t* p=src+y*6*stride;
        for(int x=0;x<w;x+=8,p+=48){
            const auto mask=vuzp1_u8(four(p),four(p+24));
            vst1_u8(dst,mask);dst+=8;
            any=vorr_u8(any,mask);
        }
    }
    any=vorr_u8(any,vext_u8(any,any,4));
    any=vorr_u8(any,vext_u8(any,any,2));
    any=vorr_u8(any,vext_u8(any,any,1));
    return vget_lane_u8(any,0);
#else
    unsigned any=0;
    for(int y=0;y<h;y++){
        const uint16_t* p=src+y*6*stride;
        for(int x=0;x<w;x++,p+=6){
            const unsigned bits=(peak9(p,stride)>=limit[0]?channel[0]:0)|
                                (peak9(p+1,stride)>=limit[1]?channel[1]:0)|
                                (peak9(p+stride,stride)>=limit[2]?channel[2]:0)|
                                (peak9(p+stride+1,stride)>=limit[3]?channel[3]:0);
            *dst++=uint8_t(bits);
            any|=bits;
        }
    }
    return int(any);
#endif
}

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

inline void render(const uint32_t* src,uint32_t* out,const uint32_t* cube,uint32_t* wave,int zebra,
                   const uint8_t* raw=nullptr,bool bt2020=false){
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
        // Full-range NCL. RF-Log uses BT.2020, legacy clips retain BT.709.
        int r=cv(v+(((bt2020?6040:6450)*c+2048)>>12)),
            g=cv(v+(((bt2020?-674:-767)*u-(bt2020?2340:1917)*c+2048)>>12)),
            b=cv(v+(((bt2020?7706:7601)*u+2048)>>12));
        uint32_t rgb=cube?tetra(cube,r,g,b):(0xff000000u|(r>>2)|((g>>2)<<8)|((b>>2)<<16));
        if(raw){
            // RGBA byte order. Red + green = yellow, all three = white.
            constexpr uint32_t colors[8]={0,0xff5555ffu,0xff87e845u,0xff42ebffu,
                                         0xffffa861u,0xffff67ffu,0xfffff454u,0xffffffffu};
            unsigned channels=*raw++&7;
            if(channels){
                int phase=(x+y)&15;
                if(phase<4)rgb=colors[channels];
                else if(phase<8)rgb=0xff101010u;
            }
        }else if(v>=threshold){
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

#if !defined(_WIN32) && !defined(RAWFRAME_NO_JNI)
#include <jni.h>
extern "C" JNIEXPORT jint JNICALL Java_lab_x200s_raw_LogMonitor_rawClip(
        JNIEnv* e,jclass,jobject raw,jint offset,jint stride,jint x,jint y,jint cfa,
        jint white,jfloat b0,jfloat b1,jfloat b2,jfloat b3,jint percent,jobject mask){
    using namespace rawframe_mon;
    if(!raw||!mask||offset<0||x<0||y<0||x>8192||y>8192||stride>65536||
       ((offset|stride|x|y)&1)||stride<(x+6*w)*2||
       e->GetDirectBufferCapacity(raw)<offset+jlong(y+6*h-1)*stride+(x+6*w)*2||
       e->GetDirectBufferCapacity(mask)<w*h)return -1;
    const uint8_t* p=(const uint8_t*)e->GetDirectBufferAddress(raw);
    if(!p||((uintptr_t)p&1))return -1;
    const float black[4]={b0,b1,b2,b3};
    return rawMask((const uint16_t*)(p+offset+y*stride+x*2),stride/2,cfa,white,black,percent,
                   (uint8_t*)e->GetDirectBufferAddress(mask));
}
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
        JNIEnv* e,jclass,jobject sampled,jobject pixels,jobject lut,jobject scope,jint zebra,jobject mask,jboolean bt2020){
    using namespace rawframe_mon;
    if(!sampled||!pixels||e->GetDirectBufferCapacity(sampled)<w*h*4||
       e->GetDirectBufferCapacity(pixels)<w*h*4||
       (lut&&e->GetDirectBufferCapacity(lut)<33*33*33*4)||
       (scope&&e->GetDirectBufferCapacity(scope)<sw*sh*4)||(mask&&e->GetDirectBufferCapacity(mask)<w*h)||
       zebra<0||zebra>100)return JNI_FALSE;
    const uint32_t* src=(const uint32_t*)e->GetDirectBufferAddress(sampled);
    uint32_t* dst=(uint32_t*)e->GetDirectBufferAddress(pixels);
    const uint32_t* cube=lut?(const uint32_t*)e->GetDirectBufferAddress(lut):nullptr;
    uint32_t* wave=scope?(uint32_t*)e->GetDirectBufferAddress(scope):nullptr;
    const uint8_t* raw=mask?(const uint8_t*)e->GetDirectBufferAddress(mask):nullptr;
    if(!src||!dst||(lut&&!cube)||(scope&&!wave)||(mask&&!raw))return JNI_FALSE;
    render(src,dst,cube,wave,zebra,raw,bt2020!=JNI_FALSE);
    return JNI_TRUE;
}
#endif
