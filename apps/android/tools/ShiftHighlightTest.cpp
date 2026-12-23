// g++ -std=c++17 -O3 ShiftHighlightTest.cpp -o ShiftHighlightTest
// Synthetic, camera-linear patches. --report displays measurements.
#include "../../../core/src/shift_merge.h"
#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <vector>
namespace {
using namespace shift;
constexpr int L=32,S=2*W;
alignas(16) unsigned char scratch[MERGE_BYTES];
Grid grids[48];
const unsigned short* frames[48];
float metadata[19*48];
std::vector<unsigned short> photos[3],rgb(S*2*L*3);
std::vector<unsigned char> nv(S*3*L);
// Plausible D65 mobile camera response, including negative CCM terms.
constexpr float ccm[]={1.687f,-.563f,-.124f,-.221f,1.429f,-.208f,.031f,-.487f,1.456f};
struct Patch {const char* name;float r,g,b;};
constexpr Patch patches[]={
    {"gray",.18f,.18f,.18f}, {"white",.93f,.93f,.93f},
    {"green first",1.46f,1.46f,1.46f}, {"green + blue",1.87f,1.87f,1.87f},
    {"white 2.3",2.3f,2.3f,2.3f}, {"all clipped",6,6,6},
    {"purple LED",1.55f,.14f,1.45f}, {"LED R+B clip",2.5f,.09f,2.3f},
    {"warm light",1.64f,1.18f,.43f}, {"cool light",1.26f,1.43f,1.92f},
    {"measured pink",1.71f,1.13f,1.70f}, {"blue LED",.15f,.2f,2.6f}
};
bool report;
void run(int cfa,bool hdr,bool aligned,bool detail,bool shortOnly=false,int extraStops=0){
    const int scale=1<<extraStops;
    const float units=8192.f/scale,shortRatio=2.f*scale;
    const float ratio[]={1,shortRatio,1.f/shortRatio};
    constexpr float gains[]={2.08f,1.f,1.018f,1.65f};
    int count=hdr?48:16;
    for(int n=0;n<count;n++){
        int exp=hdr?n%3:0;
        float* p=metadata+n*19;
        for(int k=0;k<4;k++){p[k]=float(56+7*k);p[5+k]=gains[k^cfa];}
        p[4]=1023;std::copy_n(ccm,9,p+9);p[18]=ratio[exp];
        if(n<3){
            auto& v=photos[exp];v.resize(W*(L+16));
            for(int y=0;y<L+16;y++)for(int x=0;x<W;x++){
                int k=(y&1)*2+(x&1),site=k^cfa;
                float neutral=.89f+(x-3072)*.0036f*scale;
                Patch q=x<3072?patches[x/256]:Patch{"ramp",neutral,neutral,neutral};
                float channel=site==0?q.r:site==3?q.b:q.g;
                float raw=p[k]+(p[4]-p[k])*channel/(p[5+k]*p[18]);
                v[y*W+x]=static_cast<unsigned short>(std::min(1023.f,raw+.5f));
            }
        }
        frames[n]=photos[exp].data();
        Grid& grid=grids[n];
        grid.valid=aligned&&(!shortOnly||n==1);
        grid.dx=.5f*(n%4);grid.dy=.5f*((n/4)%4);
        grid.confidence=.92f;grid.inliers=2800;
        for(auto& row:grid.cells)for(auto& m:row)m={grid.dx,grid.dy,.98f};
    }
    assert(merge(frames,grids,metadata,cfa,0,L,nv.data(),scratch,true,nullptr,count,hdr,rgb.data(),extraStops));
    bool recovered=hdr&&aligned;
    if(detail)std::printf("%s %s (%.0f units)\n",hdr?"HDR":"single exposure",
                         aligned?(shortOnly?"one short frame":"aligned"):"reference only",units);
    for(int i=0;i<12;i++){
        int x=256*i+120,uv=S*(2*L+16)+2*x;
        const auto& q=patches[i];
        float p[3]={};
        float spread=0;
        for(int j=0;j<8;j++)for(int k=0;k<8;k++){
            auto a=rgb.data()+3*((32+j)*S+2*x+k);
            for(int c=0;c<3;c++)p[c]+=a[c]/(units*64);
            spread=std::max(spread,(*std::max_element(a,a+3)-*std::min_element(a,a+3))/units);
        }
        if(detail)std::printf("  %-14s RGB %5.3f %5.3f %5.3f    VU %3d %3d\n",
                q.name,p[0],p[1],p[2],int(nv[uv]),int(nv[uv+1]));
        if(report)continue;
        if(i<=5){
            assert(spread<.025f);
            assert(std::abs(nv[uv]-128)<=1&&std::abs(nv[uv+1]-128)<=1);
            float goal=std::min(q.g,gains[0]*(recovered?shortRatio:1));
            assert(std::abs(p[1]-goal)<.03f);
        }else{
            float maxY=recovered?shortRatio:1;
            float r=std::min(q.r,maxY*gains[0]),b=std::min(q.b,maxY*gains[3]);
            float g=std::min(q.g,maxY*1.009f);
            for(int c=0;c<3;c++){
                float expected=std::max(0.f,ccm[3*c]*r+ccm[3*c+1]*g+ccm[3*c+2]*b);
                // The hue of a recovered channel is evidence, including
                // lights whose red and blue happen to be equally strong.
                if(recovered||i==6||i==7||i==11)assert(std::abs(p[c]-expected)<.035f);
            }
        }
    }
    if(!report){
        // Sweep all clipping transitions. Do not collapse a recovered
        // highlight back to the reference level once the last site clips.
        int previous=0;
        for(int x=3100;x<W-16;x+=4){
            auto a=rgb.data()+3*(32*S+2*x);
            int value=(a[0]+a[1]+a[2])/3;
            assert(value+110>=previous);previous=value;
            assert(*std::max_element(a,a+3)-*std::min_element(a,a+3)<450);
        }
        if(extraStops>0&&recovered)assert(previous>units*3.6f*scale);
    }
}
}
int main(int argc,char** argv){
    report=argc>1&&std::strcmp(argv[1],"--report")==0;
    for(int cfa=0;cfa<(report?1:4);cfa++){
        run(cfa,false,true,cfa==0);
        run(cfa,true,true,cfa==0);
        run(cfa,true,false,cfa==0);
        run(cfa,false,false,false);
        run(cfa,true,true,false,true);
        for(int extra=1;extra<=2;extra++){
            run(cfa,true,true,cfa==0,false,extra);
            run(cfa,true,true,false,true,extra);
        }
    }
    if(!report)std::puts("Highlight checks passed: 4 CFA phases, clip ramp, NEUTRAL, colored LEDs, HDR 1/2/3 EV and fallback");
}
