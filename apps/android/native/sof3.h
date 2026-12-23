#pragma once
#include <stddef.h>
#include <stdint.h>

// JPEG lossless sequential Huffman, 10 bits, predictor 1, point transform 0.
// DNG Compression 7. Each independent strip has two interleaved components
// so that the horizontal predictor sees the previous pixel of the same color.
// No heap, mutable static data, C++ runtime or OS-specific headers required.
namespace rawframe_sof3 {
constexpr uint8_t header[] = {
    0xff,0xd8,
    0xff,0xc3,0,14,10, 0,0,0,0, 2, 1,0x11,0, 2,0x11,0,
    0xff,0xc4,0,30,0,
    0,1,4,1,5,0,0,0,0,0,0,0,0,0,0,0,
    3,2,4,1,5,0,6,7,8,9,10,
    0xff,0xda,0,10,2, 1,0,2,0, 1,0,0
};
static_assert(sizeof(header) == 62, "JPEG header length");

// Low 15 bits are the complete Huffman + magnitude code. The upper half
// stores its length. Adding the two table words cannot carry into bit 16.
struct Tables {
    uint32_t codes[2047]{};
    uint8_t lengths[32]{};
    uint8_t symbols[32]{};
    constexpr Tables() {
        unsigned prefix=0, off=39;
        for(unsigned n=1;n<=5;n++){
            prefix<<=1;
            for(unsigned j=0;j<header[22+n];j++,prefix++){
                unsigned category=header[off++];
                for(unsigned k=prefix<<(5-n);k<((prefix+1)<<(5-n));k++){
                    lengths[k]=(uint8_t)n;
                    symbols[k]=(uint8_t)category;
                }
                unsigned base=((n+category)<<16)|(prefix<<category);
                if(!category){ codes[1023]=base; continue; }
                for(unsigned d=1u<<(category-1);d<(1u<<category);++d){
                    codes[1023+d]=base|d;
                    codes[1023-d]=base|((1u<<category)-1-d);
                }
            }
        }
    }
};
inline constexpr Tables lut{};
static_assert((lut.codes[1023]>>16)==4 && (lut.codes[0]>>16)==15 &&
              lut.lengths[31]==0, "Invalid JPEG coding table");

inline bool valid(int stride,int w,int h){
    return w>=2 && !(w&1) && w<=131070 && h>=1 && h<=65535 && stride>=w &&
           (size_t)stride <= (size_t)-1 / sizeof(uint16_t) / (size_t)h;
}
inline void write_header(uint8_t* p,int width,int height){
    for(size_t i=0;i<sizeof(header);i++) p[i]=header[i];
    p[7]=(uint8_t)(height>>8);p[8]=(uint8_t)height;
    p[9]=(uint8_t)(width>>9);p[10]=(uint8_t)(width>>1);
}
struct Entropy {
    uint8_t* p;
    uint8_t* end;
    uint64_t bits=0;
    unsigned used=0;
    inline bool byte(uint8_t b){
        if(p==end)return false;
        *p++=b;
        if(b==0xff){if(p==end)return false;*p++=0;}
        return true;
    }
    inline bool pair(int delta0,int delta1){
        const uint32_t a=lut.codes[delta0+1023],b=lut.codes[delta1+1023];
        const unsigned len=(a+b)>>16;
        const uint32_t v=((a&65535u)<<(b>>16))|(b&65535u);
        // Before append at most 31 bits are pending. The longest pair is
        // 30 bits. Only the lowest 'used' bits of the accumulator are live.
        bits=(bits<<len)|v;used+=len;
        if(used<32)return true;
        used-=32;
        const uint32_t chunk=(uint32_t)(bits>>used);
        const uint32_t inverse=~chunk;
        if((size_t)(end-p)<4)return false;
        if(!((inverse-0x01010101u)&chunk&0x80808080u)){
            p[0]=(uint8_t)(chunk>>24);p[1]=(uint8_t)(chunk>>16);
            p[2]=(uint8_t)(chunk>>8);p[3]=(uint8_t)chunk;p+=4;
            return true;
        }
        return byte((uint8_t)(chunk>>24))&&byte((uint8_t)(chunk>>16))&&
               byte((uint8_t)(chunk>>8))&&byte((uint8_t)chunk);
    }
    inline bool finish(){
        const unsigned pad=(0u-used)&7u;
        bits=(bits<<pad)|((1u<<pad)-1);used+=pad;
        while(used){used-=8;if(!byte((uint8_t)(bits>>used)))return false;}
        return true;
    }
};

struct Reader {
    const uint8_t* p;
    const uint8_t* end;
    uint32_t bits=0;
    unsigned used=0;
    inline bool read(int& predicted){
        while(used<15 && p<end){
            uint8_t b=*p++;
            if(b==0xff && (p==end || *p++!=0))return false;
            bits=(bits<<8)|b;used+=8;
        }
        unsigned index=(used<5?bits<<(5-used):bits>>(used-5))&31u;
        unsigned n=lut.lengths[index],s=lut.symbols[index];
        if(!n||used<n+s)return false;
        used-=n+s;
        if(s){
            int val=(int)(bits>>used)&((1<<s)-1);
            predicted+=val<1<<(s-1)?val-((1<<s)-1):val;
        }
        return (unsigned)predicted<=1023;
    }
};
} // namespace rawframe_sof3

// Returns byte count including SOI and EOI, or 0 on failure. Source and
// destination must not overlap. Any sample outside [0,1023] is rejected.
inline size_t encode_sof3(const uint16_t* src,int stridePixels,int width,int height,
                          uint8_t* dst,size_t capacity){
    using namespace rawframe_sof3;
    if(!src||!dst||!valid(stridePixels,width,height)||capacity<sizeof(header)+2)return 0;
    write_header(dst,width,height);
    Entropy out{dst+sizeof(header),dst+capacity-2};
    for(int y=0;y<height;y++){
        const uint16_t* row=src+(size_t)y*stridePixels;
        int a=y?row[-stridePixels]:512, b=y?row[1-stridePixels]:512;
        for(int x=0;x<width;x+=2){
            const int c=row[x],d=row[x+1];
            if((c|d)>1023 || !out.pair(c-a,d-b))return 0;
            a=c;b=d;
        }
    }
    if(!out.finish())return 0;
    *out.p++=0xff;*out.p++=0xd9;
    return (size_t)(out.p-dst);
}

// Strict verifier for this encoder's particular SOF3 profile, not a general
// JPEG reader. Any bad header, stuffing, pad bits or extra data fails.
inline bool decode_sof3(const uint8_t* data,size_t bytes,uint16_t* dst,
                        int stridePixels,int width,int height){
    using namespace rawframe_sof3;
    if(!data||!dst||!valid(stridePixels,width,height)||bytes<sizeof(header)+2||
       data[bytes-2]!=0xff||data[bytes-1]!=0xd9)return false;
    uint8_t expected[sizeof(header)];write_header(expected,width,height);
    for(size_t i=0;i<sizeof(header);i++)if(data[i]!=expected[i])return false;
    Reader in{data+sizeof(header),data+bytes-2};
    for(int y=0;y<height;y++){
        uint16_t* row=dst+(size_t)y*stridePixels;
        int a=y?row[-stridePixels]:512,b=y?row[1-stridePixels]:512;
        for(int x=0;x<width;x+=2){
            if(!in.read(a)||!in.read(b))return false;
            row[x]=(uint16_t)a;row[x+1]=(uint16_t)b;
        }
    }
    if(in.p!=in.end||in.used>7)return false;
    uint32_t mask=(1u<<in.used)-1u;
    return (in.bits&mask)==mask;
}
