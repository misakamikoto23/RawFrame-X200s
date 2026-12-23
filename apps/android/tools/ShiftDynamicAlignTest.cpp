// g++ -std=c++17 -O3 tools/ShiftDynamicAlignTest.cpp -o ShiftDynamicAlignTest
#include "../../../core/src/shift_dynamic_align.h"
#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstdio>
#include <vector>
using namespace shift_dynamic;
namespace {
using Pixel=unsigned short;
struct Buffer {
    std::vector<unsigned char> bytes;
    unsigned char* data;
    unsigned length;
    explicit Buffer(unsigned size):bytes(size+64,0xa5),data(bytes.data()+16),length(size){
        while(reinterpret_cast<__UINTPTR_TYPE__>(data)&15u)++data;
    }
    void check()const{
        for(unsigned i=0;i<16;i++)assert(data[-1-int(i)]==0xa5&&data[length+i]==0xa5);
    }
};
unsigned hash(unsigned a){
    a^=a>>16;a*=0x7feb352du;a^=a>>15;a*=0x846ca68bu;return a^(a>>16);
}
float rand2(int i,int j,unsigned seed){
    return float(int(hash(0x826f9125u*i+0x177b1c9bu*j+seed)&65535)-32768)/32768;
}
float layer(float x,float y,unsigned seed){
    int i=int(x),j=int(y);
    float u=x-i,v=y-j;
    u=u*u*(3-2*u);v=v*v*(3-2*v);
    return ((1-u)*rand2(i,j,seed)+u*rand2(i+1,j,seed))*(1-v)+
           ((1-u)*rand2(i,j+1,seed)+u*rand2(i+1,j+1,seed))*v;
}
struct Pair {
    int w,h,cfa;
    float dx,dy,roll,actual,declared;
    bool hdr,moving;
    float a[19]={73,50,94,61,1023};
    float b[19]={201,301,187,257,4095};
    bool patch=false;
    void draw(Pixel* out,bool source,bool unrelated=false)const{
        const float* md=source?b:a;
        float factor=(source?actual:1)/std::max(1.f,actual);
        for(int j=0;j<h;j++)for(int i=0;i<w;i++){
            int site=(i&1)+2*(j&1);
            if(site==cfa||site==(cfa^3)){
                out[j*w+i]=Pixel(hash(i+j*w+(source?527:124))&1023);
                continue;
            }
            float x=i+.5f-w*.5f,y=j+.5f-h*.5f;
            if(source){
                float p=x-dx,q=y-dy;
                x=(p+roll*q)/(1+roll*roll);y=(q-roll*p)/(1+roll*roll);
                if(moving&&i>w/3&&i<2*w/3&&j>h/3&&j<2*h/3){x+=27;y-=15;}
            }
            x+=512+w*.5f;y+=512+h*.5f;
            unsigned key=unrelated?921:47;
            float t=.38f+.11f*layer(x/72,y/72,key)+.09f*layer(x/21,y/21,key+1)
                    +.09f*layer(x/7,y/7,key+2)+.06f*layer(x/3.5f,y/3.5f,key+3);
            if(hdr&&x<512+w*.15f)t=1.6f;
            if(patch&&source&&i<w/4)t*=.77f;
            t=t*factor+.002f*rand2(i,j,source?89:72);
            out[j*w+i]=Pixel(std::min(md[4],std::max(0.f,md[site]+t*(md[4]-md[site])+.5f)));
        }
    }
    void test(bool rejection=false){
        a[18]=1;b[18]=1/declared;
        int gw=(w+63)/64,gh=(h+63)/64;
        unsigned size=gridBytes(w,h);
        Buffer grid(3*size),temp(scratchBytes(w,h));
        std::vector<Pixel> x(w*h),y(w*h);
        draw(x.data(),false);draw(y.data(),true);
        Grid& g=gridAt(grid.data,1,w,h);
        assert(reinterpret_cast<unsigned char*>(&g)==grid.data+size);
        assert(&gridAt((const void*)grid.data,1,w,h)==&g);
        float seed[]={dx+.07f,dy-.05f,0,-roll,roll,0};
        for(int k=0;k<2;k++){
            bool ok=align(x.data(),y.data(),w,h,cfa,temp.data,g,a,b,hdr,k?seed:nullptr);
            std::vector<float> errors;
            int movingCells=0,leaks=0;
            for(int j=0;j<gh;j++)for(int i=0;i<gw;i++){
                float u=64*i+31.5f,v=64*j+31.5f;
                Motion m=sample(g,u,v,w,h);
                assert(m.confidence>=0&&m.confidence<=1);
                if(moving&&u>w/3+56&&u<2*w/3-56&&v>h/3+56&&v<2*h/3-56){
                    movingCells++;if(m.confidence>0)leaks++;continue;
                }
                if(m.confidence>0)
                    errors.push_back(std::hypot(m.dx-dx+roll*(v+.5f-h*.5f),m.dy-dy-roll*(u+.5f-w*.5f)));
            }
            std::sort(errors.begin(),errors.end());
            float p95=errors.empty()?0:errors[errors.size()*95/100];
            std::printf("%dx%d CFA%d %s: valid=%d shift=(%.3f,%.3f) gain=%.4f cells=%d/%d p95=%.4f moving=%d/%d\n",
                       w,h,cfa,k?"seed":"auto",g.valid,g.dx,g.dy,g.gain,g.inliers,gw*gh,p95,leaks,movingCells);
            std::fflush(stdout);
            assert(ok&&g.valid&&g.inliers>=3&&g.confidence>0);
            assert(std::hypot(g.dx-dx,g.dy-dy)<.12f&&p95<.24f);
            assert(std::abs(g.gain*actual-1)<.03f);
            assert(leaks<=movingCells*.05f);
            grid.check();temp.check();
        }
        if(rejection){
            auto reject=[&](const float* start){
                assert(!align(x.data(),y.data(),w,h,cfa,temp.data,g,a,b,hdr,start));
                assert(!g.valid&&!g.inliers&&!g.confidence);
                for(int j=0;j<gw*gh;j++)assert(!g.cells[j].confidence);
            };
            seed[0]=NAN;reject(seed);
            seed[0]=dx;
            b[18]=NAN;reject(nullptr);
            b[18]=1/declared;
            float white=a[4];a[4]=0;reject(nullptr);a[4]=white;
            assert(!align(x.data(),y.data(),w,h,cfa,temp.data+1,g,a,b,hdr));
            assert(!align(x.data(),y.data(),w,h,4,temp.data,g,a,b,hdr));
            assert(!align(nullptr,y.data(),w,h,cfa,temp.data,g,a,b,hdr));
            draw(y.data(),true,true);
            reject(nullptr);reject(seed);
            for(int j=0;j<h;j++)for(int i=0;i<w;i++){
                x[j*w+i]=Pixel(230+300*(((i/32)^(j/32))&1));
                y[j*w+i]=Pixel(920+1200*((((i+8)/32)^(j/32))&1));
            }
            reject(nullptr);
            std::fill(y.begin(),y.end(),4095);reject(nullptr);reject(seed);
        }
        for(unsigned j=0;j<size;j++)assert(grid.data[j]==0xa5&&grid.data[2*size+j]==0xa5);
        grid.check();temp.check();
    }
};
void gainGuards(){
    Buffer memory(gridBytes(256,256));
    Grid& g=gridAt(memory.data,0,256,256);
    g.confidence=1;
    float factors[16];
    for(int i=0;i<16;i++){
        g.cells[i].confidence=1;
        factors[i]=i<8?1.25f:.83f;
    }
    // Equally strong conflicting regions cannot determine a global change.
    assert(align_impl::gain(g,factors,16,1,false)==1);
    for(float& f:factors)f=1.5f;
    assert(align_impl::gain(g,factors,16,2,true)==2);
    assert(std::abs(align_impl::gain(g,factors,16,1,false)-1.5f)<.0001f);
    for(float& f:factors)f=1.75f;
    assert(align_impl::gain(g,factors,16,1,false)==1);
    memory.check();
}
}
int main(int argc,char**){
    gainGuards();
    assert(!gridBytes(127,128)&&!scratchBytes(128,129)&&!gridBytes(8192,8192));
    assert(!scratchBytes(32768,128)&&scratchBytes(32766,128)>0);
    assert(scratchBytes(6500,4000)<35*1024*1024);
    Pair{128,128,0,.35f,-.46f,0,1,1,false,false}.test();
    Pair{322,246,2,4.35f,-3.4f,.001f,.82f,1,false,false}.test();
    Pair{770,514,1,18.26f,-15.68f,.004f,1.19f,1,false,false}.test(true);
    Pair{1026,770,3,3.73f,-2.37f,-.002f,1,1,false,true}.test();
    for(float actual:{1.5f,1.f/1.5f}){
        Pair pulse{1024,768,1,4.35f,-3.4f,.001f,actual,1,false,false};
        pulse.patch=true; // A quarter of the frame changes brightness independently.
        pulse.test();
    }
    Pair{1600,1198,1,177.34f,-82.6f,.002f,1,1,false,false}.test();
    for(int ev=-3;ev<=3;ev++)if(ev){
        float scale=std::ldexp(1.f,ev);
        Pair{1032,774,(ev+4)%4,-7.7f,4.18f,.002f,scale,scale,true,false}.test();
    }
    if(argc>1){
        Pair{130,130,0,.32f,.13f,0,1,1,false,false}.test();
        Pair{32766,128,1,.32f,.13f,0,1,1,false,false}.test();
        Pair{128,32766,2,.32f,.13f,0,1,1,false,false}.test();
        Pair{6500,4000,3,7.52f,-6.37f,.001f,1,1,false,false}.test();
        Pair{4032,3024,0,-159.68f,108.29f,.0015f,1.24f,1,false,false}.test();
        Pair{4096,3072,1,7.34f,-4.25f,.004f,1,1,false,true}.test();
    }
    std::puts("Dynamic shift registration passed");
}
