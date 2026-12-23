// Offline. g++ -std=c++17 -O3 tools/RawClipTest.cpp -o RawClipTest
#define RAWFRAME_NO_JNI
#include "../native/monitor.h"
#include <cassert>
#include <cstdio>
#include <vector>

using namespace rawframe_mon;
int main(){
    constexpr int stride=4096+8;
    constexpr int expected[4][4]={{1,2,2,4},{2,1,4,2},{2,4,1,2},{4,2,2,1}};
    // Different black values force independent tests for the two green positions.
    const float black[4]={64,24,128,200.25f};
    const int thresholds[4]={1004,1004,1006,1007};
    std::vector<uint16_t> sensor(stride*(6*h+4),65535);
    uint16_t* crop=sensor.data()+stride*2+128;
    std::vector<uint8_t> mask(w*h,0),reference(w*h,0);
    for(int y=0;y<6*h;y++)for(int x=0;x<6*w;x++)
        crop[y*stride+x]=uint16_t(thresholds[(x&1)+2*(y&1)]-1);
    assert(rawMask(crop,stride,0,1023,black,98,mask.data())==0);
    assert(mask==reference);
    assert(rawMask(crop,stride,-1,1023,black,98,mask.data())<0);
    assert(rawMask(crop,6*w-1,0,1023,black,98,mask.data())<0);
    assert(rawMask(crop,stride,0,198,black,98,mask.data())<0);
    // One sample per tile, covering all 36 spatial offsets and all eight SIMD lanes.
    for(int ty=0;ty<h;ty++)for(int tx=0;tx<w;tx++){
        int k=(tx/8+ty*5)%36,dx=k%6,dy=k/6;
        crop[(ty*6+dy)*stride+tx*6+dx]++;
    }
    for(int cfa=0;cfa<4;cfa++){
        for(int ty=0;ty<h;ty++)for(int tx=0;tx<w;tx++){
            int k=(tx/8+ty*5)%36;
            reference[ty*w+tx]=uint8_t(expected[cfa][(k&1)+2*((k/6)&1)]);
        }
        assert(rawMask(crop,stride,cfa,1023,black,98,mask.data())==7);
        assert(mask==reference);
    }
    // A sparse random scan against independent per-site classification.
    unsigned seed=32189;
    for(int y=0;y<h*6;y++)for(int x=0;x<w*6;x++){
        seed=seed*1664525u+1013904223u;
        crop[y*stride+x]=uint16_t(seed>>22);
    }
    const auto original=sensor;
    for(int cfa=0;cfa<4;cfa++){
        reference.assign(w*h,0);
        for(int y=0;y<h*6;y++)for(int x=0;x<w*6;x++){
            int k=(x&1)+2*(y&1);
            if(crop[y*stride+x]>=thresholds[k])reference[(y/6)*w+x/6]|=expected[cfa][k];
        }
        assert(rawMask(crop,stride,cfa,1023,black,98,mask.data())==7);
        assert(mask==reference);
    }
    assert(sensor==original);
    // The overlay uses RAW even on a dark Log image and never changes the waveform.
    constexpr uint32_t dark=120u|(512u<<10)|(512u<<20);
    const std::vector<uint32_t> sample(w*h,dark);
    std::vector<uint32_t> pixels(w*h),wave(sw*sh);
    render(sample.data(),pixels.data(),nullptr,wave.data(),0);
    const auto before=pixels,trace=wave;
    mask.assign(w*h,0);mask[0]=1;mask[1]=2;mask[2]=4;mask[3]=7;
    render(sample.data(),pixels.data(),nullptr,wave.data(),0,mask.data());
    assert(wave==trace&&pixels[0]==0xff5555ffu&&pixels[1]==0xff87e845u&&
           pixels[2]==0xffffa861u&&pixels[3]==0xffffffffu&&pixels[4]==before[4]);
    render(sample.data(),pixels.data(),nullptr,wave.data(),70);
    assert(pixels==before&&wave==trace);
    render(sample.data(),pixels.data(),nullptr,wave.data(),10);
    assert(pixels!=before&&wave==trace);
    // Matrix-dependent decode into a gray-film monitor, no LUT. Test
    // negative as well as positive chroma offsets on the direct P010 path.
    std::vector<uint32_t> colors(w*h);
    for(int i=0;i<w*h;i++)colors[i]=512u|((300u+i%400u)<<10)|((710u-i%390u)<<20);
    render(colors.data(),pixels.data(),nullptr,nullptr,0,nullptr,true);
    for(int i=0;i<w*h;i++){
        int u=int((colors[i]>>10)&1023)-512,v=int(colors[i]>>20)-512;
        const double ref[]={512+1.4746*v,512-.1645531268*u-.5713531268*v,512+1.8814*u};
        for(int c=0;c<3;c++){
            int delta=int((pixels[i]>>(8*c))&255)-(int(ref[c]+.5)>>2);
            assert(delta>=-1&&delta<=1);
        }
    }
    std::puts("BT.2020 full-range NCL monitor decode passed");
    std::puts("RAW RGB passed: 4 CFAs, 36 offsets, both green sites, padded stride, mask, waveform and luma zebras");
}
