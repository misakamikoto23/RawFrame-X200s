// Synthetic only. g++ -O3 -std=c++17 tools/ShiftAlignTest.cpp -o ShiftAlignTest
#include "../../../core/src/shift_align.h"
#if defined(SHIFT_ALIGN_ARM_TEST)
extern "C" __attribute__((visibility("default"))) bool shift_align_smoke(
        const unsigned short* a,const unsigned short* b,int cfa,void* work,shift::Grid* grid,
        float ratio,float blackA,float blackB,float whiteA,float whiteB){
    return shift::align(a,b,cfa,work,*grid,ratio,blackA,blackB,whiteA,whiteB);
}
#else
#include <algorithm>
#include <cassert>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <vector>
using namespace shift;

namespace {
using Pixel=unsigned short;
std::vector<Pixel> r(W*H),s(W*H);
alignas(16) unsigned char scratch[SCRATCH_BYTES+64];
Grid grid;
unsigned hash32(unsigned a){
    a^=a>>16;a*=0x7feb352du;a^=a>>15;a*=0x846ca68bu;return a^(a>>16);
}
float h(int i,int j,unsigned seed){
    return (int(hash32(i*0x736de1d3u+j*0x52431091u+seed)&65535)-32768)/32768.f;
}
float texture(float x,float y,unsigned seed){
    int i=int(x),j=int(y);
    float u=x-i,v=y-j;
    u=u*u*(3-2*u);v=v*v*(3-2*v);
    return ((1-u)*h(i,j,seed)+u*h(i+1,j,seed))*(1-v)+
           ((1-u)*h(i,j+1,seed)+u*h(i+1,j+1,seed))*v;
}
struct Test {
    const char* label;
    int cfa;
    float dx,dy,gain,angle;
    bool moving;
    unsigned seed;
    float contrast=1.f,noise=3.f;
    float refBlack=0,srcBlack=0,refWhite=0,srcWhite=0;
};
void render(std::vector<Pixel>& out,Test t,bool src){
    const float sc=1/(1+t.angle*t.angle);
    for(int y=0;y<H;y++){
        for(int x=0;x<W;x++){
            // Different content on other sites. Registration must select green
            // according to the actual CFA (including alternating green rows).
            int site=(y&1)*2+(x&1);
            if(site==t.cfa||site==(t.cfa^3)){
                out[y*W+x]=Pixel(hash32(x+y*W+(src?41:93))&1023);
                continue;
            }
            float u=x+.5f-W*.5f,v=y+.5f-H*.5f;
            if(src){
                float a=u-t.dx,b=v-t.dy;
                u=(a+t.angle*b)*sc;v=(b-t.angle*a)*sc;
                if(t.moving&&x>1170&&x<2750&&y>850&&y<2110){u+=18;v-=21;}
            }
            u+=W*.5f+512;v+=H*.5f+512;
            unsigned seed=src?t.seed:7;
            float value=374+140*texture(u/73.f,v/73.f,seed)+104*texture(u/23.f,v/23.f,seed+1)
                          +90*texture(u/8.f,v/8.f,seed+2)+50*texture(u/3.5f,v/3.5f,seed+3);
            if(t.refWhite){
                // Same scene radiance, independent exposure, read noise and two
                // different green black levels. The longer exposure clips much
                // of the fine texture and loses all structure in the left fifth.
                float light=.94f+(value-374)*.003f;
                if(u<512+W*.2f)light=1.35f+.12f*light;
                if(u>512+W*.95f)light*=.035f;
                float signal=light*(src?t.gain:1.f)/std::max(t.gain,1.f);
                float black=src?t.srcBlack:t.refBlack,white=src?t.srcWhite:t.refWhite;
                float noise=((y&1?2.f:-2.f)+t.noise*h(x,y,src?42:18))*white/1023;
                value=black+signal*(white-black)+noise;
                out[y*W+x]=Pixel(std::min(white,std::max(value+.5f,0.f)));
                continue;
            }
            value*=t.contrast;
            if(src)value=t.gain*value+12;
            value+=64+(y&1)*4+t.noise*h(x,y,src?42:18);
            out[y*W+x]=Pixel(std::min(1023.f,std::max(value+.5f,0.f)));
        }
    }
}
void pair(Test t,bool expected){
    render(r,t,false);render(s,t,true);
    auto start=std::chrono::steady_clock::now();
    bool ok=t.refWhite?align(r.data(),s.data(),t.cfa,scratch,grid,1.f/t.gain,
                            t.refBlack,t.srcBlack,t.refWhite,t.srcWhite):
                       align(r.data(),s.data(),t.cfa,scratch,grid);
    auto ms=std::chrono::duration<double,std::milli>(std::chrono::steady_clock::now()-start).count();
    std::vector<float> errors;
    int moving=0,rejected=0,clipped=0;
    for(int j=0;j<GH;j++)for(int i=0;i<GW;i++){
        float x=31.5f+STEP*i,y=31.5f+STEP*j;
        Motion m=sample(grid,x,y);
        assert(m.confidence>=0&&m.confidence<=1);
        float dx=t.dx-t.angle*(y+.5f-H*.5f),dy=t.dy+t.angle*(x+.5f-W*.5f);
        if(t.refWhite&&x<W*.2f-48){
            // Motion is unobservable on one side of this pair. Do not claim a
            // local match; retain the affine estimate for highlight fallback.
            const Motion& a=grid.cells[j][i];
            assert(!m.confidence&&!a.confidence);
            if(ok)assert(std::hypot(a.dx-dx,a.dy-dy)<.14);
            clipped++;
        }
        if(t.moving&&x>1260&&x<2640&&y>930&&y<2010){
            moving++;if(m.confidence==0)rejected++;continue;
        }
        if(!m.confidence)continue;
        errors.push_back(std::hypot(dx-m.dx,dy-m.dy));
    }
    std::sort(errors.begin(),errors.end());
    float p50=errors.empty()?0:errors[errors.size()/2];
    float p95=errors.empty()?0:errors[errors.size()*95/100];
    std::printf("%s valid=%d shift=(%.4f,%.4f) conf=%.3f inliers=%d median=%.4f p95=%.4f moving=%d/%d clipped=%d %.1f ms\n",
                t.label,int(ok),grid.dx,grid.dy,grid.confidence,grid.inliers,p50,p95,rejected,moving,clipped,ms);
    std::fflush(stdout);
    assert(ok==expected&&grid.valid==int(ok));
    if(ok){
        assert(std::hypot(grid.dx-t.dx,grid.dy-t.dy)<.10);
        assert(errors.size()>GW*GH*(t.refWhite?.42f:.63f)&&p50<.16f&&p95<.33f);
        if(t.refWhite)assert(clipped>500&&p95<.15f);
        assert(rejected>=moving*.95f);
    }else assert(grid.inliers==0&&grid.confidence==0&&errors.empty());
}
}
int main(){
    std::fill(scratch+SCRATCH_BYTES,scratch+sizeof scratch,0xa5);
    pair({"RGGB",0,7.35f,-4.70f,1.17f,0,false,7},true);
    pair({"GRBG",1,-82.4f,37.65f,.79f,0,false,7},true);
    pair({"GBRG",2,.36f,.72f,1.f,0,false,7},true);
    pair({"BGGR",3,.08f,-.18f,.65f,0,false,7},true);
    pair({"rotation",0,5.3f,-2.4f,1.1f,.005f,false,7},true);
    pair({"moving",1,-9.1f,3.4f,1.f,0,true,7},true);
    pair({"near limit",0,99.8f,1.45f,1.f,0,false,7},true);
    pair({"low light",1,-4.94f,-6.22f,.9f,0,false,7,.28f,10.f},true);
    pair({"too far",2,145.f,-6.f,1.f,0,false,7},false);
    pair({"unrelated",3,0,0,1,0,false,3215},false);
    pair({"HDR -1EV",0,7.35f,-4.70f,.5f,0,false,7,1,3,64,71,1023,1023},true);
    pair({"HDR +1EV",1,-58.4f,36.75f,2.f,.003f,false,7,1,3,73,64,1023,1023},true);
    pair({"HDR 12->10",2,-3.42f,.69f,.5f,-.002f,true,7,1,3,260,64,4095,1023},true);
    pair({"HDR 10->12",3,1.64f,-7.43f,2.f,0,false,7,1,3,63,256,1023,4095},true);
    pair({"HDR -2EV",2,3.45f,-7.25f,.25f,.001f,false,7,1,3,70,65,1023,1023},true);
    pair({"HDR +2EV",0,-12.2f,8.6f,4.f,0,false,7,1,3,64,64,1023,1023},true);
    pair({"HDR -3EV",1,5.45f,-1.3f,.125f,.002f,false,7,1,3,64,69,1023,1023},true);
    pair({"HDR +3EV",3,-8.6f,3.2f,8.f,0,false,7,1,3,64,70,1023,1023},true);
    pair({"HDR -3.32EV",3,7.35f,-4.7f,.1001f,0,false,7,1,3,64,64,1023,1023},true);
    pair({"HDR +3.32EV",0,-9.3f,6.7f,9.99f,0,false,7,1,3,64,64,1023,1023},true);
    // Invalid metadata on an otherwise valid pair must fail closed.
    assert(!align(r.data(),s.data(),0,scratch,grid,.099f,64,64,1023,1023));
    assert(!align(r.data(),s.data(),0,scratch,grid,10.01f,64,64,1023,1023));
    assert(!align(r.data(),s.data(),3,scratch,grid,0,63,256,1023,4095));
    assert(!align(r.data(),s.data(),3,scratch,grid,NAN,63,256,1023,4095));
    assert(!align(r.data(),s.data(),3,scratch,grid,.5f,63,256,1023,0));
    assert(!align(r.data(),s.data(),3,scratch,grid,.5f,63,256,63,4095));
    assert(!align(r.data(),s.data(),3,scratch,grid,.5f,63,256,1023,65536));
    assert(!grid.valid&&!grid.inliers&&!grid.confidence);
    // If only one side is fully clipped there is no registration signal.
    std::fill(s.begin(),s.end(),4095);
    assert(!align(r.data(),s.data(),3,scratch,grid,.5f,63,256,1023,4095));
    // Repeated same-quality peaks must not yield a spurious translation.
    for(int y=0;y<H;y++)for(int x=0;x<W;x++){
        int p=y*W+x;
        r[p]=Pixel(200+300*(((x/32)^(y/32))&1));
        s[p]=Pixel(215+350*((((x+8)/32)^(y/32))&1));
    }
    assert(!align(r.data(),s.data(),0,scratch,grid));
    for(int i=0;i<W*H;i++)s[i]=r[i]=Pixel(64+((i%W)/8));
    assert(!align(r.data(),s.data(),0,scratch,grid));
    std::fill(r.begin(),r.end(),222);
    std::fill(s.begin(),s.end(),255);
    assert(!align(r.data(),s.data(),0,scratch,grid)&&!grid.valid);
    assert(!align(r.data(),s.data(),4,scratch,grid));
    assert(!align(r.data(),s.data(),0,scratch+1,grid));
    assert(!align(nullptr,s.data(),0,scratch,grid));
    for(int j=0;j<GH;j++)for(int i=0;i<GW;i++)assert(grid.cells[j][i].confidence==0);
    grid.valid=1;
    grid.cells[0][0]={1.f,2.f,1.f};
    grid.cells[0][1]={5.f,-2.f,1.f};
    grid.cells[1][0]={73.f,73.f,0.f};
    grid.cells[1][1]={73.f,73.f,0.f};
    Motion m=sample(grid,63.5f,63.5f);
    assert(m.dx==3.f&&m.dy==0.f&&m.confidence==.5f);
    assert(sample(grid,-100,-100).dx==1.f);
    assert(sample(grid,W+1.f,H+1.f).confidence==0.f);
    for(unsigned i=SCRATCH_BYTES;i<sizeof scratch;i++)assert(scratch[i]==0xa5);
    std::puts("Shift alignment checks passed");
}
#endif
