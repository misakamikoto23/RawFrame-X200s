// Synthetic RGB16 and coverage checks. No phone or photo files required.
// g++ -std=c++17 -O3 ShiftDynamicMergeTest.cpp -o shiftDynamicMerge
#include "../../../core/src/shift_dynamic_merge.h"
#if defined(SHIFT_DYNAMIC_MERGE_ARM_TEST)
extern "C" __attribute__((visibility("default"))) bool shift_dynamic_merge_smoke(
        const unsigned short** f,const void* g,const float* m,int c,int y,int n,
        void* s,int* support,int count,bool hdr,unsigned short* rgb,int stops,int w,int h){
    return shift_dynamic::merge(f,g,m,c,y,n,s,support,count,hdr,rgb,stops,w,h);
}
#else
#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstdio>
#include <vector>

namespace {
using Word=unsigned short;
using Plane=std::vector<Word>;
alignas(16) unsigned char scratch[shift::MERGE_BYTES+32];
constexpr Word mark=0x5999;

struct Stack {
    int w,h,n,cfa,extra,gw,gh;
    std::vector<unsigned char> storage;
    void* grids;
    const Word* frames[64]={};
    float md[64*19]={};
    shift_dynamic::Grid& grid(int i){return shift_dynamic::gridAt(grids,i,w,h);}
    Stack(int width,int height,int count,int phase,int stops=1):
        w(width),h(height),n(count),cfa(phase),extra(stops-1),gw((w+63)/64),gh((h+63)/64),
        storage(n*shift_dynamic::gridBytes(w,h)+15){
        grids=storage.data()+((-reinterpret_cast<__UINTPTR_TYPE__>(storage.data()))&15);
        for(int i=0;i<n;i++){
            auto& g=grid(i);
            g.dx=.5f*(i%4);g.dy=.5f*((i/4)%4);g.valid=i>0;
            g.inliers=gw*gh;g.confidence=.96f;
            std::fill_n(g.cells,gw*gh,shift::Motion{g.dx,g.dy,.96f});
            float* p=md+19*i;
            for(int k=0;k<4;k++){p[k]=64;p[5+k]=1;}
            p[4]=4095;p[9]=p[13]=p[17]=1;
            p[18]=n!=48||i%3==0?1:i%3==1?float(1<<stops):1.f/(1<<stops);
            g.gain=p[18]; // Already incorporated in metadata. Never apply twice.
        }
    }
    Plane run(int y,int rows,int& supported){
        Plane rgb(12*w*rows+32,mark);
        supported=-1;
        assert(shift_dynamic::merge(frames,grids,md,cfa,y,rows,scratch,&supported,n,n==48,
                                    rgb.data()+16,extra,w,h));
        assert(supported>=0&&supported<=w*rows);
        for(int k=0;k<16;k++){
            assert(rgb[k]==mark&&rgb[rgb.size()-1-k]==mark);
            assert(scratch[shift::MERGE_BYTES+k]==0x57);
        }
        return Plane(rgb.begin()+16,rgb.end()-16);
    }
    void split(const Plane& all,int total){
        int sum=0;
        for(int y=0;y<h;){
            int lines=std::min(h-y,1+(y*19+10)%47),supported;
            auto part=run(y,lines,supported);
            assert(std::equal(part.begin(),part.end(),all.begin()+12*w*y));
            sum+=supported;y+=lines;
        }
        assert(total==sum);
    }
};

double wave(double x,double y){
    return .25+.085*std::sin(6.283185307179586*(.575*x+.055*y)+.3);
}
void detail(int w,int h,int cfa,int n){
    Stack s(w,h,n,cfa);
    std::vector<Plane> data(16,Plane(w*h));
    for(int i=0;i<n;i++){
        auto& g=s.grid(i);
        auto& p=data[i%16];
        if(i<16)for(int y=0;y<h;y++)for(int x=0;x<w;x++)
            p[y*w+x]=Word(64.5+4031*wave(x-g.dx,y-g.dy));
        s.frames[i]=p.data();
    }
    int supported;
    auto full=s.run(0,h,supported);
    assert(supported>w*h*.75);
    s.split(full,supported);
    for(int i=1;i<n;i++)s.grid(i).valid=0;
    auto base=s.run(0,h,supported);assert(!supported);
    double e0=0,e1=0;
    for(int y=12;y<2*h-12;y++)for(int x=12;x<2*w-12;x++){
        int pos=3*(y*2*w+x)+1;
        double truth=8192*wave(.5*x-.25,.5*y-.25);
        e0+=std::pow(truth-base[pos],2);
        e1+=std::pow(truth-full[pos],2);
    }
    std::printf("%dx%d CFA %d count %d: G RMSE ratio %.4f\n",w,h,cfa,n,std::sqrt(e1/e0));
    assert(e1<e0*.65);
    // Duplicated frames carry no new phase. Keep the reference without
    // hallucinating local details even when the global registration passed.
    for(int i=1;i<n;i++){
        auto& g=s.grid(i);g.valid=1;g.dx=g.dy=0;
        std::fill_n(g.cells,s.gw*s.gh,shift::Motion{0,0,1});
        s.frames[i]=s.frames[0];
    }
    assert(s.run(0,h,supported)==base&&!supported);
}

void bracket(int cfa,int stops){
    constexpr int w=278,h=162;
    Stack s(w,h,48,cfa,stops);
    Plane inputs[3];
    const float level=1.46f*(1<<s.extra);
    const float values[]={2.05f,1.f,1.008f,1.77f};
    for(int i=0;i<s.n;i++){
        float* p=s.md+19*i;
        for(int k=0;k<4;k++)p[5+k]=values[k^cfa];
        Plane& a=inputs[i%3];
        if(i<3){
            a.resize(w*h);
            for(int y=0;y<h;y++)for(int x=0;x<w;x++){
                int k=(y&1)*2+(x&1),color=k^cfa;
                float scene=x<w/2?level:color==0?1.45f:color==3?1.36f:.15f;
                a[y*w+x]=Word(std::min(4095.f,64.5f+4031*scene/(p[5+k]*p[18])));
            }
        }
        s.frames[i]=a.data();
    }
    int count;
    Plane out=s.run(0,h,count);
    s.split(out,count);
    const float units=float(8192>>s.extra);
    for(int c=0;c<3;c++){
        float white=out[3*(w*2*h+w/2)+c]/units;
        float purple=out[3*(w*2*h+3*w/2)+c]/units;
        assert(std::abs(white-level)<.018);
        assert(std::abs(purple-(c==0?1.45:c==2?1.36:.15))<.02);
    }
    // Short exposures can inform a clipped patch even without trustworthy
    // local detail. They must not be counted as subpixel support there.
    for(int i=1;i<s.n;i++)for(int j=0;j<s.gw*s.gh;j++)s.grid(i).cells[j].confidence=0;
    auto noPhase=s.run(0,h,count);
    assert(count==0);
    for(int c=0;c<3;c++)assert(std::abs(noPhase[3*(w*2*h+w/2)+c]/units-level)<.022);
}

// Match the legacy ABI exactly for a real X200s-sized image, including
// partial stripes and sparse zero-confidence areas in the motion grids.
void parity(int count){
    constexpr int w=shift::W,h=shift::H;
    Stack s(w,h,count,1,count==48?3:1);
    std::vector<shift::Grid> old(count);
    Plane raw(w*h);
    for(int y=0;y<h;y++)for(int x=0;x<w;x++)raw[y*w+x]=Word(320+((x+7*y)%3700));
    for(int i=0;i<count;i++){
        auto& a=s.grid(i);
        auto& b=old[i];
        b.valid=a.valid;b.dx=a.dx;b.dy=a.dy;b.confidence=a.confidence;b.inliers=a.inliers;
        for(int y=0;y<s.gh;y++)for(int x=0;x<s.gw;x++){
            shift::Motion m={a.dx+.02f*y,a.dy-.017f*x,(x+y)%7==0?0.f:.98f};
            b.cells[y][x]=a.cells[y*s.gw+x]=m;
        }
        s.frames[i]=raw.data();
    }
    for(int y:{0,1523,h-19}){
        int rows=19,oldCount,newCount;
        std::vector<unsigned char> jpeg(6*w*rows);
        Plane expected(12*w*rows);
        assert(shift::merge(s.frames,old.data(),s.md,s.cfa,y,rows,jpeg.data(),scratch,true,
                            &oldCount,count,count==48,expected.data(),s.extra));
        auto actual=s.run(y,rows,newCount);
        assert(actual==expected&&newCount==oldCount);
    }
}
void displacement(){
    Stack s(518,454,16,2);
    Plane raw(s.w*s.h,900);
    for(int i=0;i<s.n;i++){
        s.frames[i]=raw.data();
        if(i){
            auto& g=s.grid(i);
            g.dx+=158;g.dy-=160;
            std::fill_n(g.cells,s.gw*s.gh,shift::Motion{g.dx,g.dy,.98f});
        }
    }
    int valid;
    auto all=s.run(0,s.h,valid);
    assert(valid>90000&&valid<125000);
    s.split(all,valid);
    for(Word v:all)assert(std::abs(v-int(836.*8192/4031+.5))<=1);
}
void invalid(){
    Stack s(128,128,16,0);
    Plane raw(128*128),rgb(12*128);
    s.frames[0]=raw.data();
    auto ok=[&](int w,int h,int line,int n,int extra,void* g,void* mem,Word* dst){
        return shift_dynamic::merge(s.frames,g,s.md,0,line,1,mem,nullptr,n,false,dst,extra,w,h);
    };
    assert(ok(128,128,127,16,0,s.grids,scratch,rgb.data()));
    assert(!ok(127,128,0,16,0,s.grids,scratch,rgb.data()));
    assert(!ok(128,129,0,16,0,s.grids,scratch,rgb.data()));
    assert(!ok(5200,5002,0,16,0,s.grids,scratch,rgb.data()));
    assert(!ok(128,128,128,16,0,s.grids,scratch,rgb.data()));
    assert(!ok(128,128,0,48,0,s.grids,scratch,rgb.data()));
    assert(!ok(128,128,0,16,1,s.grids,scratch,rgb.data()));
    assert(!ok(128,128,0,16,0,s.grids,scratch+1,rgb.data()));
    assert(!ok(128,128,0,16,0,s.grids,scratch,nullptr));
    assert(!ok(128,128,0,16,0,nullptr,scratch,rgb.data()));
}
}
int main(){
    std::fill_n(scratch,sizeof scratch,0x57);
    detail(128,128,0,16);detail(130,174,1,32);
    detail(258,154,2,64);detail(198,202,3,16);
    for(int stops=1;stops<=3;stops++)bracket(stops,stops);
    displacement();parity(16);parity(48);invalid();
    std::puts("Dynamic merge passed: 4 CFAs, HDR 1/2/3 EV, 160px motion, fallback, stripe and X200s parity");
}
#endif
