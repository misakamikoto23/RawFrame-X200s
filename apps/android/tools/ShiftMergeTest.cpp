// Offline, synthetic inputs only. g++ -std=c++17 -O3 ShiftMergeTest.cpp -o shiftMerge
// Pass --full for 16, --hdr-full for 16 and 48, or --all-full for all four modes (~1.7 GiB).
#include "../../../core/src/shift_merge.h"
#if defined(SHIFT_MERGE_ARM_TEST)
extern "C" __attribute__((visibility("default"))) bool shift_merge_smoke(
        const unsigned short** f,const shift::Grid* g,const float* m,int c,int y,int n,
        unsigned char* out,void* s,bool compact,int* supported,int count,bool hdr,unsigned short* rgb){
    return shift::merge(f,g,m,c,y,n,out,s,compact,supported,count,hdr,rgb);
}
#else
#include <algorithm>
#include <cassert>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <vector>
using namespace shift;
namespace {
constexpr int ROWS=96,STRIDE=2*W;
alignas(16) unsigned char memory[MERGE_BYTES+32];
Grid grid[64];
float meta[64*19];
const unsigned short* frames[64];
std::vector<unsigned short> sensor[64];
constexpr double pi=3.141592653589793;
double wave(double x,double y){return .25+.085*std::sin(2*pi*(.575*x+.055*y)+.3);}
double standard(double scene,bool hdr=false){
    if(scene<=0)return 0;
    double a=scene<=.75?1.5*scene/(1+2*scene/3):1-.25/(1+8*(scene-.75)/3);
    if(hdr&&scene>.5)a=1-.4375/(1+27*(scene-.5)/14);
    return 255*(a<.018053968510807?4.5*a:1.09929682680944*std::pow(a,.45)-.09929682680944);
}
int rounded(double v){return int(v+.5);}
void setup(int cfa){
    constexpr float phase[]={0.f,.5f,1.f,-.5f};
    for(int n=0;n<16;n++){
        float dx=phase[n&3],dy=phase[n/4];
        float* p=meta+n*19;
        for(int k=0;k<4;k++){p[k]=float(63+13*k+n);p[5+k]=1.f+.18f*k+.01f*n;}
        p[4]=4095;p[18]=1+.025f*n;
        // Per-frame white balance, exposure and CCM differ. The known
        // camera primary readings must still map to the same output.
        float q[]={1.f+.015f*n,1.f-.01f*n,1.f+.02f*n};
        const float c[]={1.2f,-.1f,-.1f,-.05f,1.2f,-.15f,0,-.2f,1.2f};
        for(int i=0;i<9;i++)p[9+i]=c[i]*q[i%3];
        grid[n].valid=n!=0;grid[n].dx=dx;grid[n].dy=dy;
        for(auto& row:grid[n].cells)for(auto& at:row)at={dx,dy,1};
        // Zero-filled rows beyond the tested strip model the sensor border.
        sensor[n].resize(n?(ROWS+32)*W:W*H);
        frames[n]=sensor[n].data();
        for(int y=0;y<ROWS+32;y++)for(int x=0;x<W;x++){
            int k=(y&1)*2+(x&1),color=(k^cfa)==0?0:(k^cfa)==3?2:1;
            double u=x-dx,v=y-dy;
            double scene=u<1880?wave(u,v):u<2260?(color==0?.36:color==1?.22:.12):
                         u<2660?(n?.58:.12):u<3072&&n==3?.91:.18;
            if(u>3400&&u<3700&&n==6&&color==2)scene=.94;
            double code=p[k]+scene*(p[4]-p[k])/(p[5+k]*p[18]*q[color]);
            sensor[n][y*W+x]=static_cast<unsigned short>(rounded(code));
        }
    }
}
void check_neutral(const unsigned char* image,int x,int y,double level,int rows){
    int luma=rounded(standard(level));
    int uv=rows*2*STRIDE+y*STRIDE+2*x;
    assert(std::abs(image[uv]-128)<=1&&std::abs(image[uv+1]-128)<=1);
    for(int j=0;j<2;j++)for(int i=0;i<2;i++)
        assert(std::abs(image[(2*y+j)*STRIDE+2*x+i]-luma)<=1);
}
void compare_detail(const unsigned char* ref,const unsigned char* burst,int cfa){
    double e0=0,e1=0,m0=0,m1=0;
    int n=0;
    for(int y=12;y<2*ROWS-12;y++)for(int x=20;x<3680;x++){
        double signal=wave(.5*x-.25,.5*y-.25);
        double goal=standard(signal);
        double a=ref[y*STRIDE+x]-goal,b=burst[y*STRIDE+x]-goal;
        e0+=a*a;e1+=b*b;
        m0+=(ref[y*STRIDE+x]-standard(.25))*(goal-standard(.25));
        m1+=(burst[y*STRIDE+x]-standard(.25))*(goal-standard(.25));
        ++n;
    }
    std::printf("CFA %d synthetic 0.575 cycles/raw pixel, Y RMSE %.3f -> %.3f, correlated detail %.2fx\n",
                cfa,std::sqrt(e0/n),std::sqrt(e1/n),m1/m0);
    assert(e1<e0*.70&&m1>1.5*m0);
}
void check_color(const unsigned char* image){
    double r=standard(1.2*.36-.1*.22-.1*.12),g=standard(-.05*.36+1.2*.22-.15*.12);
    double b=standard(-.2*.22+1.2*.12),l=.299*r+.587*g+.114*b;
    int x=2011,y=31,i=y*STRIDE+2*x;
    assert(std::abs(image[2*y*STRIDE+2*x]-rounded(l))<=1);
    assert(std::abs(image[2*ROWS*STRIDE+i]-rounded(128+.7132668*(r-l)))<=1);
    assert(std::abs(image[2*ROWS*STRIDE+i+1]-rounded(128+.5643341*(b-l)))<=1);
}
double texture(double t,int scale,unsigned seed){
    auto level=[&](unsigned key){
        unsigned x=key*22695477u+seed;
        x=(x^(x>>15))*2654435761u;
        return (int((x^(x>>16))&65535)-32768)/32768.;
    };
    t=(t+512.)/scale;
    unsigned a=unsigned(t);
    double u=t-a;
    u=u*u*(3-2*u);
    return (1-u)*level(a)+u*level(a+1);
}
double horizontal(double x){
    return .045*texture(x,6,75)+.055*texture(x,31,81)+.036*texture(x,119,7)
         +.055*std::sin(.575*2*pi*x+.3);
}
double vertical(double y){
    return .037*texture(y,5,202)+.052*texture(y,27,181)+.039*texture(y,83,703);
}
void hdr_checks(){
    constexpr int cfa=2,lines=32,offset=17;
    constexpr int samples=STRIDE*2*lines*3;
    std::vector<unsigned short> rgb(samples+16,0xabba),single(samples);
    std::vector<unsigned char> image(3*lines*STRIDE);
    unsigned seed=451721;
    for(int n=0;n<64;n++){
        float dx=(n%4)*.5f,dy=(n/4%4)*.5f,angle=(n%5-2)*.001f;
        if(n==0)angle=0;
        Grid& g=grid[n];g.valid=1;g.dx=dx;g.dy=dy;g.inliers=2500;g.confidence=.8f;
        for(int j=0;j<GH;j++)for(int i=0;i<GW;i++){
            float x=i*STEP+31.5f,y=j*STEP+31.5f;
            g.cells[j][i]={dx-angle*(y-32),dy+angle*(x-2048),x>3550?0.f:.98f};
        }
        float* p=meta+19*n;
        std::fill_n(p,19,0);p[4]=float(3970+n);p[9]=p[13]=p[17]=1;
        p[18]=n<16?1.f:n<32?.5f:n<48?2.f:1.f;
        for(int k=0;k<4;k++){
            p[k]=float(64+n+13*k);
            p[k+5]=(k^cfa)==0?1.15f:(k^cfa)==3?1.25f:1;
        }
        if(n)sensor[n].resize(W*(ROWS+32));
        frames[n]=sensor[n].data();
        for(int y=0;y<ROWS+32;y++)for(int x=0;x<W;x++){
            int k=(y&1)*2+(x&1),s=k^cfa;
            double u=(x-2048-dx+angle*(y-32-dy))/(1+angle*angle)+2048;
            double light=u<512?.018:u<1024?.18:u<1400?.61:u<1800?1.56:
                         u<2200?(s==0?1.4:s==3?.21:.50):u<2600?(s==0?1.45:s==3?1.65:1.30):
                         u<3000?(n?.84:.12):u<3400?4.:1.55;
            double raw=p[k]+light*(p[4]-p[k])/(p[k+5]*p[18]);
            seed=seed*1664525u+1013904223u;
            if(x<512)raw+=double((seed>>28)&15)-7.5;
            sensor[n][y*W+x]=static_cast<unsigned short>(rounded(std::min<double>(p[4],raw)));
        }
    }
    int support=-1;
    for(int i=1;i<64;i++)grid[i].valid=0;
    assert(merge(frames,grid,meta,cfa,offset,lines,image.data(),memory,true,&support,48,true,single.data()));
    auto neutralPlateau=[&](const std::vector<unsigned short>& data,int x,float shortest){
        for(int y=0;y<2*lines;y++)for(int i=0;i<2;i++){
            const unsigned short* p=data.data()+3*(STRIDE*y+2*x+i);
            auto limits=std::minmax_element(p,p+3);
            // All color sites reached white. Use a neutral plateau bounded
            // by the visible range of the shortest accepted exposure.
            assert(*limits.second-*limits.first<=5);
            assert(*limits.first>=rounded(8192*shortest)-5);
            assert(*limits.second<=rounded(8192*1.25*shortest)+5);
        }
    };
    assert(support==0);neutralPlateau(single,1500,1);
    assert(!merge(frames,grid,meta,cfa,offset,lines,image.data(),memory,true,&support,65));
    for(int count:{16,32,64}){
        for(int i=1;i<64;i++)grid[i].valid=i>=count-16&&i<count;
        assert(merge(frames,grid,meta,cfa,offset,lines,image.data(),memory,true,&support,count,false,rgb.data()));
        assert(support>W*lines/5);
        assert(std::abs(rgb[700*6]-rounded(.18*8192))<=4);
    }
    for(int i=1;i<64;i++)grid[i].valid=1;
    assert(merge(frames,grid,meta,cfa,offset,lines,image.data(),memory,true,&support,48,true,rgb.data()));
    assert(support>W*lines/2);
    for(int i=samples;i<samples+16;i++)assert(rgb[i]==0xabba);
    {
        // RGB must always start at stripe row zero, even for full-image NV21.
        std::vector<unsigned char> nv21(6*W*H,0xdd);
        std::vector<unsigned short> stripe(samples);
        assert(merge(frames,grid,meta,cfa,offset,lines,nv21.data(),memory,false,nullptr,48,true,stripe.data()));
        assert(std::equal(stripe.begin(),stripe.end(),rgb.begin()));
        assert(std::equal(image.begin(),image.begin()+2*lines*STRIDE,nv21.begin()+2*offset*STRIDE));
        assert(std::equal(image.begin()+2*lines*STRIDE,image.end(),nv21.begin()+(2*H+offset)*STRIDE));
    }
    auto check=[&](int x,double r,double g,double b){
        for(int y=0;y<2*lines;y++)for(int i=0;i<2;i++){
            auto p=rgb.data()+3*(STRIDE*y+2*x+i);
            assert(std::abs(p[0]-rounded(8192*r))<=5);
            assert(std::abs(p[1]-rounded(8192*g))<=5);
            assert(std::abs(p[2]-rounded(8192*b))<=5);
        }
    };
    check(720,.18,.18,.18);check(1220,.61,.61,.61);check(1520,1.56,1.56,1.56);
    check(2010,1.40,.50,.21);check(2400,1.45,1.30,1.65);check(2800,.12,.12,.12);
    neutralPlateau(rgb,3200,2);
    check(3800,1.55,1.55,1.55); // Clipped region with no local texture.
    assert(image[3040]>image[2440]&&std::abs(image[3040]-standard(1.56,true))<=1);
    double a=0,b=0;
    for(int j=0;j<lines*2;j++)for(int x=40;x<970;x++){
        int k=3*(j*STRIDE+x)+1;
        a+=std::pow(single[k]/8192.-.018,2);b+=std::pow(rgb[k]/8192.-.018,2);
    }
    assert(b<a*.25);
    std::printf("HDR shadow G RMSE %.5f -> %.5f, clipped green %.3f -> %.3f; counts, CFA, rotation, motion\n",
                std::sqrt(a/(lines*2*930)),std::sqrt(b/(lines*2*930)),single[9121]/8192.,rgb[9121]/8192.);
    // No phase diversity: restore exposure only. This is not SR support.
    for(int i=1;i<48;i++)for(auto& row:grid[i].cells)for(auto& m:row)m={0,0,1};
    assert(merge(frames,grid,meta,cfa,offset,lines,image.data(),memory,true,&support,48,true,rgb.data()));
    assert(support==0);check(1520,1.56,1.56,1.56);
    assert(merge_detail::linear(-.1f)==0&&merge_detail::linear(4)==32768&&merge_detail::linear(8)==65535);
}
// Register real-size pairs. The actual fusion and reference are evaluated
// on the same 96 rows, so each estimated shift has to have the correct sign.
void pair_pipeline(bool full,int num){
    bool hdr=num==48;
    constexpr int cfa=1;
    alignas(16) static unsigned char work[SCRATCH_BYTES];
    std::vector<unsigned short> target(W*H);
    std::vector<unsigned char> single(3*ROWS*STRIDE),burst(3*ROWS*STRIDE);
    int valid=0;
    std::vector<unsigned short> rgb(2*ROWS*STRIDE*3);
    for(int n=0;n<num;n++){
        float ratio=!hdr||n%3==0?1:n%3==1?2:.5f;
        double dx=n?int((n*7)%19)-9+.5*(n%2):0;
        double dy=n?int((n*5)%17)-8+.5*((n/2)%2):0;
        double xs[W],ys[H];
        for(int x=0;x<W;x++)xs[x]=horizontal(x-dx);
        for(int y=0;y<H;y++)ys[y]=vertical(y-dy);
        unsigned short* dst=n?target.data():sensor[0].data();
        for(int y=0;y<H;y++)for(int x=0;x<W;x++){
            double value=hdr&&x-dx>1880&&x-dx<2230&&y-dy<256?1.58:.36+xs[x]+ys[y];
            dst[y*W+x]=static_cast<unsigned short>(rounded(64+959*std::min(1.,value/ratio)));
        }
        float* p=meta+19*n;
        std::fill_n(p,19,0);
        std::fill_n(p,4,64);p[4]=1023;std::fill_n(p+5,4,1);
        p[9]=p[13]=p[17]=1;p[18]=ratio;
        if(!n){
            for(auto& g:grid)g.valid=0;
            assert(merge(frames,grid,meta,cfa,0,ROWS,single.data(),memory,true,nullptr,num,hdr));
        }else{
            if(hdr?align(sensor[0].data(),target.data(),cfa,work,grid[n],ratio,64,64,1023,1023):
                   align(sensor[0].data(),target.data(),cfa,work,grid[n]))++valid;
            if(full)sensor[n]=target;
            else std::copy_n(dst,(ROWS+32)*W,sensor[n].data());
            frames[n]=sensor[n].data();
        }
    }
    assert(merge(frames,grid,meta,cfa,0,ROWS,burst.data(),memory,true,nullptr,num,hdr,rgb.data()));
    double e0=0,e1=0;
    int count=0;
    for(int y=48;y<2*ROWS-12;y++)for(int x=48;x<2*W-48;x++){
        if(hdr&&x>3700&&x<4500)continue;
        double goal=standard(.36+horizontal(.5*x-.25)+vertical(.5*y-.25),hdr);
        double a=single[y*STRIDE+x]-goal,b=burst[y*STRIDE+x]-goal;
        e0+=a*a;e1+=b*b;count++;
    }
    std::printf("Estimated flow: %d/%d accepted, Y RMSE %.3f -> %.3f, center G %.3f\n",
                valid,num-1,std::sqrt(e0/count),std::sqrt(e1/count),rgb[3*(120*STRIDE+4100)+1]/8192.);
    std::fflush(stdout);
    assert(valid>=num*.75&&e1<e0*.85);
    if(hdr)assert(std::abs(rgb[3*(120*STRIDE+4100)+1]/8192.-1.58)<.01);
    if(full){
        std::vector<unsigned char> image(6*W*H);
        auto start=std::chrono::steady_clock::now();
        for(int y=0;y<H;y+=64)
            assert(merge(frames,grid,meta,cfa,y,64,image.data(),memory,false,nullptr,num,hdr,rgb.data()));
        auto elapsed=std::chrono::duration<double>(std::chrono::steady_clock::now()-start).count();
        assert(std::equal(image.begin(),image.begin()+2*ROWS*STRIDE,burst.begin()));
        assert(std::equal(image.begin()+2*H*STRIDE,image.begin()+(2*H+ROWS)*STRIDE,burst.begin()+2*ROWS*STRIDE));
        auto bounds=std::minmax_element(image.begin(),image.begin()+2*H*STRIDE);
        std::printf("8192 x 6144, %d full frames, 48 strips, Y %u..%u, desktop 1 thread %.3f s\n",
                    num,unsigned(*bounds.first),unsigned(*bounds.second),elapsed);
        assert(*bounds.first>0&&*bounds.second<255);
    }
}
}
int main(int argc,char** argv){
    std::fill_n(memory,sizeof(memory),0x5a);
    std::vector<unsigned char> burst(3*ROWS*STRIDE+32,0xfa),base(3*ROWS*STRIDE);
    using Clock=std::chrono::steady_clock;
    for(int cfa=0;cfa<4;cfa++){
        setup(cfa);
        auto start=Clock::now();
        assert(merge(frames,grid,meta,cfa,0,ROWS,burst.data(),memory,true));
        auto elapsed=std::chrono::duration<double>(Clock::now()-start).count();
        std::printf("96 RAW rows %.3f s desktop single thread, scratch %zu bytes\n",
                    elapsed,sizeof(merge_detail::Tile));
        for(int i=0;i<32;i++)assert(burst[3*ROWS*STRIDE+i]==0xfa&&memory[MERGE_BYTES+i]==0x5a);
        for(int y=0;y<ROWS;y++){
            check_neutral(burst.data(),2430,y,.12,ROWS); // 15 wrong frames
            check_neutral(burst.data(),2850,y,.18,ROWS); // bright outlier
            check_neutral(burst.data(),3510,y,.18,ROWS); // chromatic outlier
            check_neutral(burst.data(),W-1,y,.18,ROWS);
        }
        check_color(burst.data());
        for(auto& g:grid)g.valid=0;
        assert(merge(frames,grid,meta,cfa,0,ROWS,base.data(),memory,true));
        compare_detail(base.data(),burst.data(),cfa);
        if(cfa!=3)continue;
        std::vector<unsigned char> full(6*W*H,0xee);
        for(auto& g:grid)g.valid=1;
        assert(merge(frames,grid,meta,cfa,17,48,full.data(),memory));
        assert(full[34*STRIDE-1]==0xee&&full[130*STRIDE]==0xee);
        for(int y=17;y<65;y++){
            assert(std::equal(full.begin()+2*y*STRIDE,full.begin()+2*(y+1)*STRIDE,burst.begin()+2*y*STRIDE));
            assert(std::equal(full.begin()+(2*H+y)*STRIDE,full.begin()+(2*H+y+1)*STRIDE,
                              burst.begin()+(2*ROWS+y)*STRIDE));
        }
        // Zero local confidence must be equivalent to rejecting a frame.
        for(auto& g:grid)for(auto& row:g.cells)for(auto& m:row)m.confidence=0;
        assert(merge(frames,grid,meta,cfa,0,ROWS,burst.data(),memory,true));
        assert(std::equal(base.begin(),base.end(),burst.begin()));
        // Even a large stack of identical registrations cannot create
        // missing phases. A constant black response at the lower edge.
        for(int i=1;i<16;i++){
            frames[i]=frames[0];
            std::copy_n(meta,19,meta+19*i);
            for(auto& row:grid[i].cells)for(auto& m:row)m={0,0,1};
        }
        assert(merge(frames,grid,meta,cfa,0,ROWS,burst.data(),memory,true));
        assert(std::equal(base.begin(),base.end(),burst.begin()));
        for(auto& g:grid)for(auto& row:g.cells)for(auto& m:row)m={.5f,-.5f,1};
        assert(merge(frames,grid,meta,cfa,0,ROWS,burst.data(),memory,true));
        assert(std::equal(base.begin(),base.end(),burst.begin()));
        assert(merge(frames,grid,meta,cfa,H-1,1,burst.data(),memory,true));
        check_neutral(burst.data(),W-1,0,0,1);
        assert(!merge(frames,grid,meta,cfa,H-1,2,burst.data(),memory));
        assert(!merge(frames,grid,meta,cfa,-1,1,burst.data(),memory));
        assert(!merge(frames,grid,meta,cfa,0,1,burst.data(),memory+1));
        assert(!merge(frames,grid,meta,4,0,1,burst.data(),memory));
        meta[4]=meta[0];
        assert(!merge(frames,grid,meta,cfa,0,1,burst.data(),memory));
    }
    hdr_checks();
    bool all=argc>1&&std::strcmp(argv[1],"--all-full")==0;
    pair_pipeline(argc>1,16);
    if(all)pair_pipeline(true,32);
    pair_pipeline(all||(argc>1&&std::strcmp(argv[1],"--hdr-full")==0),48);
    if(all)pair_pipeline(true,64);
    std::puts("ShiftMerge passed: 4 CFAs, strip parity, exposure/CCM normalization, motion, fallback and NV21");
}
#endif
