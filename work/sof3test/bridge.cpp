#include "../rawnext/native/sof3.h"
extern "C" __declspec(dllexport) size_t encode(const uint16_t* src,int stride,int width,int height,
                                               uint8_t* dst,size_t capacity){
    return encode_sof3(src,stride,width,height,dst,capacity);
}
extern "C" __declspec(dllexport) int decode(const uint8_t* data,size_t bytes,uint16_t* dst,
                                             int stride,int width,int height){
    return decode_sof3(data,bytes,dst,stride,width,height);
}
