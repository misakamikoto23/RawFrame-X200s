#pragma once
#include "shift_align.h"

// Dynamic Camera2 Bayer pairs. The X200s-specific ABI stays in shift_align.h.
// As in the original matcher, coordinates refer to RAW pixel centres and
// source(x + dx, y + dy) corresponds to reference(x, y).
namespace shift_dynamic {
using shift::Motion;
struct Grid {
    float dx,dy,confidence;
    float gain; // Absolute reference/source exposure factor for linear fusion.
    int inliers,valid;
    Motion cells[]; // Row-major. One centre per 64x64 block including partial edges.
};
static_assert(sizeof(Grid)==24&&sizeof(Motion)==12,"dynamic motion ABI");
inline bool dimensions(int w,int h){
    return w>=128&&h>=128&&w<=32767&&h<=32767&&!((w|h)&1)&&w*h<=26000000;
}
inline unsigned pad16(unsigned n){return (n+15u)&~15u;}
inline unsigned gridBytes(int w,int h){
    return dimensions(w,h)?pad16(sizeof(Grid)+sizeof(Motion)*((w+63)/64)*((h+63)/64)):0;
}
inline Grid& gridAt(void* grids,int slot,int w,int h){
    return *reinterpret_cast<Grid*>(static_cast<unsigned char*>(grids)+slot*gridBytes(w,h));
}
inline const Grid& gridAt(const void* grids,int slot,int w,int h){
    return *reinterpret_cast<const Grid*>(static_cast<const unsigned char*>(grids)+slot*gridBytes(w,h));
}
inline unsigned scratchBytes(int w,int h){
    if(!dimensions(w,h))return 0;
    unsigned size=0;
    for(int i=1;i<=4;i++)size+=4u*(w>>i)*(h>>i);
    return pad16(size)+pad16((sizeof(Motion)+sizeof(float))*((w+63)/64)*((h+63)/64));
}
inline Motion sample(const Grid& grid,float x,float y,int w,int h){
    if(!grid.valid)return {0,0,0};
    int gw=(w+63)/64,gh=(h+63)/64;
    float u=(x-31.5f)/64,v=(y-31.5f)/64;
    u=!(u>0)?0:u>=gw-1?gw-1:u;
    v=!(v>0)?0:v>=gh-1?gh-1:v;
    int i=(int)u,j=(int)v;
    if(i==gw-1)--i;
    if(j==gh-1)--j;
    u-=i;v-=j;
    const Motion* p=grid.cells+j*gw+i;
    const Motion& a=p[0];const Motion& b=p[1];
    const Motion& c=p[gw];const Motion& d=p[gw+1];
    float wa=(1-u)*(1-v)*a.confidence,wb=u*(1-v)*b.confidence;
    float wc=(1-u)*v*c.confidence,wd=u*v*d.confidence;
    float sum=wa+wb+wc+wd;
    if(!(sum>1.e-6f))return {grid.dx,grid.dy,0};
    return {(wa*a.dx+wb*b.dx+wc*c.dx+wd*d.dx)/sum,
            (wa*a.dy+wb*b.dy+wc*c.dy+wd*d.dy)/sum,sum>1.f?1.f:sum};
}

namespace align_impl {
using namespace shift::align_detail;
constexpr float LIMIT=320.f; // RAW pixels, covers simultaneous +/- 160 on both axes.
struct Pyramid {
    Pixel* p[5];
    Pixel* bind(Pixel* start,int w,int h){
        for(int i=1;i<=4;i++){
            p[i]=start;
            start+=(w>>i)*(h>>i);
        }
        return start;
    }
    // Clip in the *same scene interval* before subsampling, preserving the
    // actual two green black levels and full scale of each input. The 4x4
    // kernel is the old [1 3 3 1] filter split by Bayer green phase.
    static int clamped(Pixel v,const Window& s){
        return v<s.lo?s.lo:v>s.hi?s.hi:v;
    }
    bool build(const Pixel* raw,int w,int h,int cfa,const float* md,float lo,float hi,bool coarse){
        int ge=(cfa==0||cfa==3)?1:0,go=1-ge;
        int se=ge?-1:2,so=go?-1:2;
        Window even,odd;
        if(!window(md[ge],md[4],lo,hi,even)||!window(md[go+2],md[4],lo,hi,odd))return false;
        for(int y=0;y<h;y+=2){
            const Pixel* row=raw+y*w;
            const Pixel* top=y?row-w:row+w;
            const Pixel* bot=y<h-2?row+2*w:row;
            Pixel* out=p[1]+(y/2)*(w/2);
            auto filter=[&](int x,int e,int o){
                int a=9*clamped(row[x+ge],even)+3*(clamped(row[e],even)+clamped(bot[x+ge],even))
                        +clamped(bot[e],even)-16*even.lo;
                int b=9*clamped(row[w+x+go],odd)+3*(clamped(row[w+o],odd)+clamped(top[x+go],odd))
                        +clamped(top[o],odd)-16*odd.lo;
                return Pixel(a*even.scale+b*odd.scale+.5f);
            };
            out[0]=filter(0,se<0?1:se,so<0?1:so);
            for(int x=2;x<w-2;x+=2)out[x/2]=filter(x,x+se,x+so);
            out[w/2-1]=filter(w-2,se==2?w-2:w-3,so==2?w-2:w-3);
        }
        if(coarse)for(int level=2;level<=4;level++){
            int pitch=w>>(level-1),cols=w>>level,rows=h>>level;
            for(int y=0;y<rows;y++){
                const Pixel* row=p[level-1]+y*2*pitch;
                Pixel* out=p[level]+y*cols;
                for(int x=0;x<cols;x++){
                    int j=2*x;
                    out[x]=Pixel((row[j]+row[j+1]+row[pitch+j]+row[pitch+j+1]+2)>>2);
                }
            }
        }
        return true;
    }
};
inline int low(int a,int b){return a<b?a:b;}
inline int high(int a,int b){return a>b?a:b;}

// Dynamic bounds apply to the source patch as well as the anchor. Cropping
// the search at each edge avoids losing a full row of wide-search anchors.
template<int SIDE,int RADIUS>
inline bool search(const Pixel* ref,const Pixel* src,int w,int h,int cx,int cy,
                   int& dx,int& dy,float& score,float& gain){
    constexpr int D=2*RADIUS+1;
    float scores[D*D];
    int x0=cx-SIDE/2,y0=cy-SIDE/2;
    if(x0<0||y0<0||x0+SIDE>w||y0+SIDE>h)return false;
    int x1=high(-RADIUS,-x0-dx),x2=low(RADIUS,w-SIDE-x0-dx);
    int y1=high(-RADIUS,-y0-dy),y2=low(RADIUS,h-SIDE-y0-dy);
    int bx=0,by=0,pos=y0*w+x0;
    score=0;
    for(int y=y1;y<=y2;y++)for(int x=x1;x<=x2;x++){
        float g;
        float q=corr<SIDE>(ref+pos,src+(pos+(dy+y)*w+dx+x),w,g);
        if constexpr(RADIUS>2)scores[(y+RADIUS)*D+x+RADIUS]=q;
        if(q>score){score=q;gain=g;bx=x;by=y;}
    }
    if(score<.29f||gain<.12f||gain>4.5f)return false;
    if constexpr(RADIUS>2){
        for(int y=y1;y<=y2;y++)for(int x=x1;x<=x2;x++){
            int i=x-bx,j=y-by;
            if(i*i+j*j>2&&scores[(y+RADIUS)*D+x+RADIUS]>score-.015f)return false;
        }
    }
    dx+=bx;dy+=by;
    return true;
}
inline bool anchor(const Pyramid& ref,const Pyramid& src,int w,int h,int start,int i,int j,Anchor& a){
    int cols=w>>start,rows=h>>start;
    int x=8+(cols-16)*(2*i+1)/(2*AX),y=8+(rows-16)*(2*j+1)/(2*AY);
    int dx=0,dy=0;
    float score=0,gain=1;
    if(!search<16,14>(ref.p[start],src.p[start],cols,rows,x,y,dx,dy,score,gain))return false;
    float weight=score,exposure=gain;
    for(int level=start-1;level>=1;level--){
        x*=2;y*=2;dx*=2;dy*=2;
        if(!search<24,2>(ref.p[level],src.p[level],w>>level,h>>level,x,y,dx,dy,score,gain))return false;
    }
    a.x=4.f*x/w-1;a.y=4.f*y/h-1;
    a.dx=2.f*dx;a.dy=2.f*dy;a.gain=exposure;a.weight=weight*score;
    return true;
}
inline bool coarsePair(const Pyramid& ref,const Pyramid& src,int w,int h,int level,Model& result,float& exposure){
    Anchor p[N];
    int n=0;
    for(int j=0;j<AY;j++)for(int i=0;i<AX;i++)
        if(anchor(ref,src,w,h,level,i,j,p[n]))n++;
    if(n<5)return false;
    float best=0;
    Model trial;
    for(int a=0;a<n;a++)for(int b=a+1;b<n;b++)for(int c=b+1;c<n;c++){
        if(!hypothesis(p[a],p[b],p[c],trial,LIMIT))continue;
        float score=0;
        for(int k=0;k<n;k++)score+=p[k].weight*sat(1-residual(trial,p[k])/25.f);
        if(score>best){best=score;result=trial;}
    }
    if(best<=0)return false;
    for(int pass=0;pass<2;pass++){
        Fit fit;fit.reset();
        int hits=0;
        double g=0;
        for(int k=0;k<n;k++){
            float q=sat(1-residual(result,p[k])/(pass?12.25f:25.f));
            if(q<=0)continue;
            q*=p[k].weight;
            fit.add(p[k].x,p[k].y,p[k].dx,p[k].dy,q);
            g+=q*p[k].gain;hits++;
        }
        if(hits<5||hits*2<n||!fit.model(result,LIMIT))return false;
        exposure=(float)(g/fit.w);
    }
    return exposure>.16f&&exposure<4.25f;
}
} // namespace align_impl

namespace align_impl {
inline float centre(int i,int extent){return (128.f*i+64.f)/extent-1.f;}
// Robust residual photometry. Ratios come from unsaturated local means at
// the final correspondence. Only inliers with spatial support are eligible.
// Both input pyramids are already in the same scene units, so a measured
// ratio near one means the supplied exposure metadata was accurate.
inline float gain(const Grid& grid,const float* measured,int n,float requested,bool hdr){
    float histogram[49];
    for(float& z:histogram)z=0;
    float total=0;
    for(int i=0;i<n;i++){
        float g=measured[i],q=grid.cells[i].confidence;
        if(!(q>0&&g>=.5f&&g<=2.f))continue;
        histogram[nearest((g-.5f)*32)]+=q;total+=q;
    }
    if(total<2||total<grid.confidence*n*.12f)return requested;
    float mid=.5f*total,median=1;
    for(int k=0;k<=48;k++){
        mid-=histogram[k];
        if(mid<=0){median=.5f+k/32.f;break;}
    }
    // One stationary subject can change brightness independently of the
    // background. Require a clear majority and taper isolated measurements
    // within the median band. Include half a histogram bin for quantization.
    float sum=0,weight=0,support=0;
    for(int i=0;i<n;i++){
        float g=measured[i],q=grid.cells[i].confidence;
        float z=(g-median)/(.045f*median+.015625f);
        if(!(q>0&&absf(z)<1.f))continue;
        support+=q;
        float t=1-z*z;
        sum+=q*t*t*g;weight+=q*t*t;
    }
    if(support<.62f*total||weight<.25f*total)return requested;
    float correction=sum/weight;
    // Large deviations in a bracket may be clipping, not a gain error.
    float result=requested*correction;
    // A +20% reference against a -20% source requires 1.5x. Allow a
    // symmetric margin in stops without weakening bracket safeguards.
    if(!shift::supportedRatio(result))return requested;
    if(hdr?absf(correction-1)>.12f:(correction<.625f||correction>1.6f))return requested;
    return result;
}
inline bool finePair(const Pixel* ref,const Pixel* src,int w,int h,Motion* raw,Grid& grid,
                     const Model& initial,float exposure,float pedestal,float ratio,bool hdr){
    int gw=(w+63)/64,gh=(h+63)/64,n=gw*gh;
    float* measured=reinterpret_cast<float*>(raw+n);
    Fit fit;fit.reset();
    for(int j=0;j<gh;j++)for(int i=0;i<gw;i++){
        int k=j*gw+i,cx=i*32+15,cy=j*32+15;
        float u=centre(i,w),v=centre(j,h);
        float ox=initial.x(u,v),oy=initial.y(u,v),dx=ox,dy=oy;
        float change=0,q=0;
        measured[k]=0;
        // A partial final cell can have its centre beyond the active array.
        // Never read a refinement neighbourhood outside either pyramid.
        if(cx+14<w/2&&cy+14<h/2)for(int pass=0;pass<3;pass++){
            q=refinePair(ref,src,w/2,h/2,cx,cy,exposure,dx,dy,change,measured+k,pedestal);
            if(q<=0||change<.0009f)break;
        }
        q*=sat(1-change/.36f)*sat(1-norm(dx-ox,dy-oy)/12.25f);
        if(q<.30f||norm(dx,dy)>LIMIT*LIMIT){q=0;dx=ox;dy=oy;}
        raw[k]={dx,dy,q};
        if(q>0)fit.add(u,v,dx,dy,q*q);
    }
    // Preserve X200s thresholds for large images. A 128x128 test frame has
    // just four cells, so the minimum also scales down for tiny RAW streams.
    int need=low(48,high(3,n/8));
    Model model;
    if(fit.w<need*.375||!fit.model(model,LIMIT))return false;
    int count=0;
    float quality=0;
    for(int j=0;j<gh;j++)for(int i=0;i<gw;i++){
        int k=j*gw+i;
        float u=centre(i,w),v=centre(j,h);
        float ox=model.x(u,v),oy=model.y(u,v);
        Motion& out=grid.cells[k];
        const Motion& m=raw[k];
        out={ox,oy,0};
        if(m.confidence<=0)continue;
        float dx=m.dx-ox,dy=m.dy-oy;
        float sx=0,sy=0,weight=0;
        for(int y=j-1;y<=j+1;y++)for(int x=i-1;x<=i+1;x++){
            if(x<0||y<0||x>=gw||y>=gh||(x==i&&y==j))continue;
            const Motion& other=raw[y*gw+x];
            float qx=other.dx-model.x(centre(x,w),centre(y,h));
            float qy=other.dy-model.y(centre(x,w),centre(y,h));
            float near=other.confidence*sat(1-norm(qx-dx,qy-dy)/1.44f);
            sx+=qx*near;sy+=qy*near;weight+=near;
        }
        float support=sat(weight*.5f);
        float trust=m.confidence*(.55f+.45f*support);
        trust*=sat(1-norm(dx,dy)/(.81f+5.44f*support));
        if(trust<.25f)continue;
        float denom=1.f/(2.5f+weight);
        out={ox+(2*dx+sx)*denom,oy+(2*dy+sy)*denom,trust};
        count++;quality+=trust;
    }
    if(count<need||quality<25.f/48.f*need)return false;
    grid.dx=model.x0;grid.dy=model.y0;
    grid.inliers=count;grid.confidence=quality/n;
    grid.gain=gain(grid,measured,n,ratio,hdr);
    grid.valid=1;
    return true;
}
inline void clear(Grid& grid,int n){
    grid.valid=grid.inliers=0;
    grid.dx=grid.dy=grid.confidence=0;
    grid.gain=1;
    for(int i=0;i<n;i++)grid.cells[i]={0,0,0};
}
} // namespace align_impl

// The caller owns disjoint 16-byte-aligned grid and scratch buffers sized
// by gridBytes() and scratchBytes(). Seed is an optional [dx,dy,xx,xy,yx,yy]
// reference-to-source affine in RAW pixels about (W-1,H-1)/2, as in Java.
// A seed bypasses the anchor search only. Every local test still applies.
inline bool align(const unsigned short* ref,const unsigned short* frame,int w,int h,int cfa,
                  void* scratch,Grid& grid,const float* refMd,const float* srcMd,bool hdr,
                  const float* seed=nullptr){
    using namespace align_impl;
    if(!dimensions(w,h)||(reinterpret_cast<__UINTPTR_TYPE__>(&grid)&15u))return false;
    int n=((w+63)/64)*((h+63)/64);
    clear(grid,n);
    if(!ref||!frame||cfa<0||cfa>3||!refMd||!srcMd||!scratch||
       (reinterpret_cast<__UINTPTR_TYPE__>(scratch)&15u))return false;
    float ratio=srcMd[18];
    if(!shift::supportedRatio(ratio))return false;
    Model model;
    if(seed){
        model={seed[0],seed[1],seed[2]*w*.5f,seed[3]*h*.5f,seed[4]*w*.5f,seed[5]*h*.5f};
        if(!model.bounded(LIMIT))return false;
    }
    Pyramid a,b;
    Pixel* start=static_cast<Pixel*>(scratch);
    Pixel* end=b.bind(a.bind(start,w,h),w,h);
    Motion* raw=reinterpret_cast<Motion*>(static_cast<unsigned char*>(scratch)+pad16(unsigned(end-start)*2u));
    float lo=.005f*(ratio>1?ratio:1);
    float hi=.975f*(ratio<1?ratio:1);
    if(!a.build(ref,w,h,cfa,refMd,lo,hi,!seed)||
       !b.build(frame,w,h,cfa,srcMd,lo/ratio,hi/ratio,!seed))return false;
    float pedestal=4095.f*lo/(hi-lo);
    if(seed){
        if(finePair(a.p[1],b.p[1],w,h,raw,grid,model,1.f,pedestal,ratio,hdr))return true;
    }else{
        int level=4;
        while(level>1&&(low(w,h)>>level)<40)--level;
        int last=level>1?level-1:1;
        for(;level>=last;level--){
            float exposure=1.f;
            if(coarsePair(a,b,w,h,level,model,exposure)&&
               finePair(a.p[1],b.p[1],w,h,raw,grid,model,exposure,pedestal,ratio,hdr))return true;
        }
    }
    clear(grid,n);
    return false;
}
} // namespace shift_dynamic
