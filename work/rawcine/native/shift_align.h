#pragma once

// Freestanding Bayer burst registration. Raw coordinates are pixel centers.
// A trusted reference site (x,y) samples the other frame at (x+dx,y+dy).
namespace shift {
constexpr int W=4096,H=3072,STEP=64,GW=W/STEP,GH=H/STEP;
constexpr unsigned SCRATCH_BYTES=24u*1024u*1024u;
// Measured ratios include both frames' quantization errors. A 3 EV
// bracket plus the Java matcher tolerance (0.321 EV) fits inside 10:1.
inline bool supportedRatio(float ratio){return ratio>=.1f&&ratio<=10.f;}

struct Motion { float dx,dy,confidence; };
struct Grid {
    Motion cells[GH][GW];
    float dx,dy,confidence;
    int inliers,valid;
};
static_assert(sizeof(Motion)==12 && sizeof(Grid)==GW*GH*12+20,"shift grid ABI");

// Cell centers are (31.5 + 64*i, 31.5 + 64*j). Never mix a rejected
// displacement into the returned coordinates, even along a moving edge.
inline Motion sample(const Grid& grid,float x,float y){
    if(!grid.valid)return {0,0,0};
    float u=(x-31.5f)/STEP,v=(y-31.5f)/STEP;
    u=!(u>0)?0:u>=GW-1?GW-1:u;
    v=!(v>0)?0:v>=GH-1?GH-1:v;
    int i=(int)u,j=(int)v;
    if(i==GW-1)--i;
    if(j==GH-1)--j;
    u-=i;v-=j;
    const Motion& a=grid.cells[j][i];const Motion& b=grid.cells[j][i+1];
    const Motion& c=grid.cells[j+1][i];const Motion& d=grid.cells[j+1][i+1];
    float wa=(1-u)*(1-v)*a.confidence,wb=u*(1-v)*b.confidence;
    float wc=(1-u)*v*c.confidence,wd=u*v*d.confidence;
    float s=wa+wb+wc+wd;
    if(!(s>1.e-6f))return {grid.dx,grid.dy,0};
    return {(wa*a.dx+wb*b.dx+wc*c.dx+wd*d.dx)/s,
            (wa*a.dy+wb*b.dy+wc*c.dy+wd*d.dy)/s,s>1.f?1.f:s};
}

namespace align_detail {
using Pixel=unsigned short;
static_assert(sizeof(Pixel)==2,"Bayer unpacking requires 16-bit samples");
constexpr int AX=8,AY=6,N=AX*AY;
constexpr int PAIRS=(W*H/4)+(W*H/16)+(W*H/64)+(W*H/256);
struct Anchor {float x,y,dx,dy,gain,weight;};
struct Work {
    Pixel ref[PAIRS],src[PAIRS];
    Anchor anchors[N];
    Motion raw[GH][GW];
    float scores[17*17];
};
static_assert(sizeof(Work)<=SCRATCH_BYTES,"Insufficient registration scratch");

inline float absf(float x){return x<0?-x:x;}
inline float sat(float x){return !(x>0.f)?0.f:x<1.f?x:1.f;}
inline int nearest(float x){return (int)(x+(x<0?-.5f:.5f));}
inline float norm(float x,float y){return x*x+y*y;}
inline float center(int i,int count){return (2.f*i+1-count)/count;}
inline void clear(Grid& out){
    out.valid=out.inliers=0;
    out.dx=out.dy=out.confidence=0;
    for(int j=0;j<GH;j++)for(int i=0;i<GW;i++){
        Motion& p=out.cells[j][i];
        p.confidence=p.dx=p.dy=0;
    }
}

// Bounds in the native RAW domain. Project both exposures onto their shared
// linear interval *before* any spatial averaging. Otherwise an overexposed
// side of a bright edge changes its apparent position in the coarser levels.
// This affects registration only. Keep the extra highlight data for fusion.
struct Window { Pixel lo,hi;float scale; };
inline bool window(float black,float white,float lo,float hi,Window& out){
    if(!(black>=0 && white>=black+32 && white<=65535))return false;
    int a=nearest(black+(white-black)*lo);
    int b=nearest(black+(white-black)*hi);
    if(b-a<16)return false;
    out.lo=(Pixel)a;out.hi=(Pixel)b;
    out.scale=(4095.f/32.f)/(b-a);
    return true;
}

// [1 3 3 1] x [1 3 3 1], restricted to green, centered on the 2x2
// Bayer group. Band-limit the registration signal before subsampling so
// that super-Nyquist fabric or grating detail cannot drive the motion.
// Reflect at boundaries without changing CFA phase. Constant black offsets
// disappear in local mean subtraction. Each green phase has weight 16/32.
template<bool bracket=false>
inline void pyramid(Pixel* dst,const Pixel* raw,int cfa,Window range={0,0,0}){
    int ge=(cfa==0||cfa==3)?1:0,go=1-ge;
    int se=ge?-1:2,so=go?-1:2;
    auto code=[&](Pixel v){
        if constexpr(bracket)return v<range.lo?range.lo:v>range.hi?range.hi:v;
        return v;
    };
    for(int y=0;y<H;y+=2){
        const Pixel* row=raw+y*W;
        const Pixel* top=y?row-W:row+W;
        const Pixel* bot=y<H-2?row+2*W:row;
        Pixel* out=dst+(y/2)*(W/2);
        auto green=[&](int x,int e,int o){
            int core=code(row[x+ge])+code(row[W+x+go]);
            int inner=code(row[e])+code(row[W+o])+code(top[x+go])+code(bot[x+ge]);
            int sum=9*core+3*inner+code(top[o])+code(bot[e]);
            if constexpr(bracket)return (Pixel)((sum-32*range.lo)*range.scale+.5f);
            return (Pixel)((sum+16)>>5);
        };
        out[0]=green(0,se<0?1:se,so<0?1:so);
        for(int x=2;x<W-2;x+=2)out[x/2]=green(x,x+se,x+so);
        out[W/2-1]=green(W-2,se==2?W-2:W-3,so==2?W-2:W-3);
    }
    int w=W/2,h=H/2;
    for(int level=0;level<3;level++,w/=2,h/=2){
        const Pixel* src=dst;
        dst+=w*h;
        for(int y=0;y<h;y+=2){
            const Pixel* row=src+y*w;
            Pixel* out=dst+(y/2)*(w/2);
            for(int x=0;x<w;x+=2)
                out[x/2]=(Pixel)((row[x]+row[x+1]+row[x+w]+row[x+w+1]+2)>>2);
        }
    }
}

// Positive zero-mean normalized correlation, squared. Keep the accumulators
// exact at 16 bits and use no sqrt or other runtime math entry points.
template<int SIDE>
inline float corr(const Pixel* a,const Pixel* b,int pitch,float& gain){
    unsigned long long aa=0,ab=0,bb=0;
    unsigned sa=0,sb=0;
    for(int j=0;j<SIDE;j++){
        for(int i=0;i<SIDE;i++){
            unsigned p=a[j*pitch+i],q=b[j*pitch+i];
            sa+=p;sb+=q;aa+=p*p;ab+=p*q;bb+=q*q;
        }
    }
    const unsigned n=SIDE*SIDE;
    float va=(float)(aa*n-(unsigned long long)sa*sa);
    float vb=(float)(bb*n-(unsigned long long)sb*sb);
    long long cv=(long long)ab*n-(long long)sa*sb;
    if(cv<=0||va<n*n||vb<n*n){gain=0;return 0;}
    gain=(float)cv/va;
    return sat(((float)cv*(float)cv)/(va*vb));
}

// Independent coarse anchors keep a small moving object or local parallax
// from setting the only search center for the whole image. Reject alternate
// peaks on isolated edges and repeated patterns at the widest search level.
template<int SIDE,int RADIUS>
inline bool search(const Pixel* ref,const Pixel* src,int pitch,int cx,int cy,
                   int& dx,int& dy,float& score,float& gain,float* scores){
    constexpr int D=RADIUS*2+1;
    const int base=(cy-SIDE/2)*pitch+cx-SIDE/2;
    int bx=0,by=0;
    score=0;
    for(int y=-RADIUS;y<=RADIUS;y++)for(int x=-RADIUS;x<=RADIUS;x++){
        float k;
        float q=corr<SIDE>(ref+base,src+base+(dy+y)*pitch+dx+x,pitch,k);
        scores[(y+RADIUS)*D+x+RADIUS]=q;
        if(q>score){score=q;gain=k;bx=x;by=y;}
    }
    if(score<.29f||gain<.12f||gain>4.5f)return false;
    if(RADIUS==8){
        float other=0;
        for(int y=-RADIUS;y<=RADIUS;y++)for(int x=-RADIUS;x<=RADIUS;x++){
            int i=x-bx,j=y-by;
            if(i*i+j*j<=2)continue;
            float q=scores[(y+RADIUS)*D+x+RADIUS];
            if(q>other)other=q;
        }
        if(other>score-.015f)return false;
    }
    dx+=bx;dy+=by;
    return true;
}

inline bool anchor(Work& work,int i,int j,Anchor& a){
    int dx=0,dy=0;
    float gain=1,score=0;
    int offset=PAIRS-W*H/256;
    if(!search<16,8>(work.ref+offset,work.src+offset,W/16,16+i*32,16+j*32,
                     dx,dy,score,gain,work.scores))return false;
    // At 1/8 resolution the coarse +/-8 plus another +/-2 leaves a
    // 14-pixel border. A 24-wide block fits at every search position.
    float coarse=score,exposure=gain;
    for(int step=8;step>=2;step/=2){
        offset-=W*H/(step*step);
        dx*=2;dy*=2;
        if(!search<24,2>(work.ref+offset,work.src+offset,W/step,
                         (256+512*i)/step,(256+512*j)/step,
                         dx,dy,score,gain,work.scores))return false;
    }
    a.x=center(i,AX);a.y=center(j,AY);
    a.dx=2.f*dx;a.dy=2.f*dy;
    a.gain=exposure;
    a.weight=coarse*score;
    return true;
}

// Affine displacement at normalized coordinates [-1,1]^2.
struct Model {
    float x0,y0,xx,xy,yx,yy;
    float x(float u,float v)const{return x0+u*xx+v*xy;}
    float y(float u,float v)const{return y0+u*yx+v*yy;}
    bool bounded(float limit=106.f)const{
        return norm(x0,y0)<limit*limit && norm(xx,yx)<64.f*64.f &&
               norm(xy,yy)<48.f*48.f;
    }
};
inline bool hypothesis(const Anchor& a,const Anchor& b,const Anchor& c,Model& m,float limit=106.f){
    float u=b.x-a.x,v=b.y-a.y,r=c.x-a.x,s=c.y-a.y;
    float d=u*s-r*v;
    if(absf(d)<.12f)return false;
    m.xx=((b.dx-a.dx)*s-(c.dx-a.dx)*v)/d;
    m.xy=((c.dx-a.dx)*u-(b.dx-a.dx)*r)/d;
    m.yx=((b.dy-a.dy)*s-(c.dy-a.dy)*v)/d;
    m.yy=((c.dy-a.dy)*u-(b.dy-a.dy)*r)/d;
    m.x0=a.dx-a.x*m.xx-a.y*m.xy;
    m.y0=a.dy-a.x*m.yx-a.y*m.yy;
    return m.bounded(limit);
}

// Weighted least squares in centered coordinates. Supports both the sparse
// anchors and the robust subpixel pass over the full grid.
struct Fit {
    double w,x,y,xx,xy,yy,dx,dy,xxd,xyd,yxd,yyd;
    void reset(){w=x=y=xx=xy=yy=dx=dy=xxd=xyd=yxd=yyd=0;}
    void add(float u,float v,float a,float b,float q){
        double wx=q*u,wy=q*v;
        w+=q;x+=wx;y+=wy;xx+=wx*u;xy+=wx*v;yy+=wy*v;
        dx+=q*a;dy+=q*b;xxd+=wx*a;xyd+=wy*a;yxd+=wx*b;yyd+=wy*b;
    }
    bool model(Model& m,float limit=106.f)const{
        if(w<=0)return false;
        double a=xx-x*x/w,b=yy-y*y/w,c=xy-x*y/w,d=a*b-c*c;
        if(d<.0005*w*w)return false;
        double ex=xxd-x*dx/w,ey=xyd-y*dx/w,fx=yxd-x*dy/w,fy=yyd-y*dy/w;
        m.xx=(float)((b*ex-c*ey)/d);m.xy=(float)((a*ey-c*ex)/d);
        m.yx=(float)((b*fx-c*fy)/d);m.yy=(float)((a*fy-c*fx)/d);
        m.x0=(float)((dx-x*m.xx-y*m.xy)/w);m.y0=(float)((dy-x*m.yx-y*m.yy)/w);
        return m.bounded(limit);
    }
};
inline float residual(const Model& m,const Anchor& a){
    return norm(a.dx-m.x(a.x,a.y),a.dy-m.y(a.x,a.y));
}

inline bool coarse(Work& work,Model& result,float& exposure){
    int n=0;
    Anchor* p=work.anchors;
    for(int j=0;j<AY;j++)for(int i=0;i<AX;i++)
        if(anchor(work,i,j,p[n]))n++;
    if(n<5)return false;
    float best=0;
    Model test;
    // At most 17,296 triples. Deterministic, including tie-breaking.
    for(int a=0;a<n;a++)for(int b=a+1;b<n;b++)for(int c=b+1;c<n;c++){
        if(!hypothesis(p[a],p[b],p[c],test))continue;
        float score=0;
        for(int k=0;k<n;k++)
            score+=p[k].weight*sat(1-residual(test,p[k])/25.f);
        if(score>best){best=score;result=test;}
    }
    if(best<=0)return false;
    for(int pass=0;pass<2;pass++){
        Fit fit;fit.reset();
        int hits=0;
        double g=0;
        for(int k=0;k<n;k++){
            float w=sat(1-residual(result,p[k])/(pass?12.25f:25.f));
            if(w<=0)continue;
            w*=p[k].weight;
            fit.add(p[k].x,p[k].y,p[k].dx,p[k].dy,w);
            g+=w*p[k].gain;hits++;
        }
        if(hits<5||hits*2<n||!fit.model(result))return false;
        exposure=(float)(g/fit.w);
    }
    return exposure>.16f&&exposure<4.25f;
}
// Symmetric sampling puts the same blur on both patches. Correct each
// axis for the phase bias of linear interpolation using the two outside
// samples of a cubic Lagrange interpolant. The gradient stays low-pass.
inline float tap(const Pixel* p,float x,float y,float& gx,float& gy,int pitch=W/2){
    float a=p[0],b=p[1]-a,c=p[pitch]-a,d=p[pitch+1]-p[pitch]-b;
    gx=b+y*d;gy=c+x*d;
    float left=p[-1]+y*(p[pitch-1]-p[-1]);
    float right=p[2]+y*(p[pitch+2]-p[2]);
    float top=p[-pitch]+x*(p[-pitch+1]-p[-pitch]);
    float bottom=p[2*pitch]+x*(p[2*pitch+1]-p[2*pitch]);
    float x0=a+y*c,y0=a+x*b;
    float qx=(x-2)*(left-x0+gx)-(x+1)*(right-x0-2*gx);
    float qy=(y-2)*(top-y0+gy)-(y+1)*(bottom-y0-2*gy);
    float intensity=x0+x*gx+(x*(1-x)*qx+y*(1-y)*qy)*(1.f/6.f);
    // Interpolated centered differences suppress phase-dependent noise
    // correlation, especially when the physical shift is close to one pixel.
    gx=.5f*((1-x)*(x0+gx-left)+x*(right-x0));
    gy=.5f*((1-y)*(y0+gy-top)+y*(bottom-y0));
    return intensity;
}

// ESM-style translation refinement in the green pyramid. Center both
// intensities and gradients, and fit a local affine photometric response.
// Centering on the first pair avoids cancellation for high-DC 16-bit input.
inline float refinePair(const Pixel* ref,const Pixel* src,int pitch,int rows,int cx,int cy,
                        float exposure,float& dx,float& dy,float& change,
                        float* measured=nullptr,float pedestal=0.f){
    constexpr int R=12;
    int ix=nearest(dx*.5f),iy=nearest(dy*.5f);
    if(cx+ix-R<1||cx+ix+R+2>=pitch||cy+iy-R<1||cy+iy+R+2>=rows)return 0;
    float ax=.5f-.5f*(dx*.5f-ix),ay=.5f-.5f*(dy*.5f-iy);
    float bx=1-ax,by=1-ay;
    const Pixel* p=ref+cy*pitch+cx;
    const Pixel* q=src+(cy+iy)*pitch+cx+ix;
    float sa=0,sb=0,sx=0,sy=0,aa=0,bb=0,ab=0,xx=0,yy=0,xy=0;
    float xa=0,xb=0,ya=0,yb=0;
    float a0=p[0],b0=q[0];
    for(int j=-R;j<=R;j+=2)for(int i=-R;i<=R;i+=2){
        int offset=j*pitch+i;
        float ga,ha,gb,hb;
        float a=tap(p+offset,ax,ay,ga,ha,pitch)-a0;
        float b=tap(q+offset,bx,by,gb,hb,pitch)-b0;
        float x=.5f*(ga*exposure+gb),y=.5f*(ha*exposure+hb);
        sa+=a;sb+=b;sx+=x;sy+=y;
        aa+=a*a;bb+=b*b;ab+=a*b;
        xa+=x*a;xb+=x*b;ya+=y*a;yb+=y*b;
        xx+=x*x;yy+=y*y;xy+=x*y;
    }
    constexpr int count=(R+1)*(R+1);
    constexpr float inv=1.f/count;
    aa-=sa*sa*inv;bb-=sb*sb*inv;ab-=sa*sb*inv;
    if(aa<count*4||bb<count*4||ab<=0)return 0;
    float quality=sat((ab*ab)/(aa*bb));
    if(quality<.22f)return 0;
    float ratio=ab/aa;
    float variation=ratio/exposure;
    if(variation<.38f||variation>2.3f)return 0;
    xx-=sx*sx*inv;xy-=sx*sy*inv;yy-=sy*sy*inv;
    float det=xx*yy-xy*xy,trace=xx+yy;
    // A featureless block or a lone edge cannot constrain two axes.
    if(trace<=0||det<.0015f*trace*trace||det<.25f*count*trace)return 0;
    float ex=ratio*(xa-sx*sa*inv)-(xb-sx*sb*inv);
    float ey=ratio*(ya-sy*sa*inv)-(yb-sy*sb*inv);
    float du=2*(yy*ex-xy*ey)/det,dv=2*(xx*ey-xy*ex)/det;
    change=norm(du,dv);
    if(!(change<12.25f))return 0;
    dx+=du;dy+=dv;
    if(measured){
        float a=sa*inv+a0,b=sb*inv+b0;
        *measured=a>64.f&&b>64.f&&a<3610.f&&b<3610.f?(a+pedestal)/(b+pedestal):0.f;
    }
    float structure=sat(det/(.035f*trace*trace))*sat(det/(5*count*trace));
    return structure*quality;
}
inline float refine(const Work& work,int cx,int cy,float exposure,float& dx,float& dy,float& change){
    return refinePair(work.ref,work.src,W/2,H/2,cx,cy,exposure,dx,dy,change);
}

inline bool fine(Work& work,Grid& grid,const Model& initial,float exposure){
    Fit fit;fit.reset();
    for(int j=0;j<GH;j++)for(int i=0;i<GW;i++){
        float u=center(i,GW),v=center(j,GH);
        float ox=initial.x(u,v),oy=initial.y(u,v),dx=ox,dy=oy;
        int cx=i*32+15,cy=j*32+15;
        float change=0,w=0;
        for(int pass=0;pass<3;pass++){
            w=refine(work,cx,cy,exposure,dx,dy,change);
            if(w<=0||change<.0009f)break;
        }
        float distance=norm(dx-ox,dy-oy);
        w*=sat(1-change/.36f)*sat(1-distance/12.25f);
        if(norm(dx,dy)>126.f*126.f)w=0;
        if(w<.30f){w=0;dx=ox;dy=oy;}
        Motion& cell=work.raw[j][i];
        cell.dx=dx;cell.dy=dy;cell.confidence=w;
        if(w>0)fit.add(u,v,dx,dy,w*w);
    }
    Model model;
    if(fit.w<18||!fit.model(model))return false;
    grid.dx=model.x0;grid.dy=model.y0;
    int count=0;
    float quality=0;
    // Smooth only residuals, retaining camera rotation and slight scale changes.
    // Do not propagate a trusted shift through an unobservable/moving block.
    for(int j=0;j<GH;j++)for(int i=0;i<GW;i++){
        float u=center(i,GW),v=center(j,GH);
        float ox=model.x(u,v),oy=model.y(u,v);
        Motion& out=grid.cells[j][i];
        const Motion& m=work.raw[j][i];
        out.dx=ox;out.dy=oy;out.confidence=0;
        if(m.confidence<=0)continue;
        float dx=m.dx-ox,dy=m.dy-oy;
        float sx=0,sy=0,weight=0;
        for(int y=j-1;y<=j+1;y++)for(int x=i-1;x<=i+1;x++){
            if(x<0||y<0||x>=GW||y>=GH||(x==i&&y==j))continue;
            const Motion& n=work.raw[y][x];
            float qx=n.dx-model.x(center(x,GW),center(y,GH));
            float qy=n.dy-model.y(center(x,GW),center(y,GH));
            float near=n.confidence*sat(1-norm(qx-dx,qy-dy)/1.44f);
            sx+=qx*near;sy+=qy*near;weight+=near;
        }
        float err=norm(dx,dy);
        float support=sat(weight*.5f);
        float trust=m.confidence*(.55f+.45f*support);
        trust*=sat(1-err/(.81f+5.44f*support));
        if(trust<.25f)continue;
        float denom=1.f/(2.5f+weight);
        out.dx=ox+(2.f*dx+sx)*denom;
        out.dy=oy+(2.f*dy+sy)*denom;
        out.confidence=trust;
        count++;quality+=trust;
    }
    if(count<48||quality<25.f)return false;
    grid.inliers=count;
    grid.confidence=quality/(GW*GH);
    grid.valid=1;
    return true;
}
} // namespace align_detail

// scratch must be at least SCRATCH_BYTES, 16-byte aligned and disjoint
// from both read-only images and the output grid. Reuse it between pairs.
// For an HDR bracket, exposureRatio = reference exposure / frame exposure.
// Blacks are the averages of the two green black levels, whites are absolute
// saturation codes. Omit both white levels for the original automatic fit.
inline bool align(const unsigned short* reference,const unsigned short* frame,
                  int cfa,void* scratch,Grid& grid,float exposureRatio=1.f,
                  float refBlack=0.f,float srcBlack=0.f,
                  float refWhite=0.f,float srcWhite=0.f){
    using namespace align_detail;
    clear(grid);
    if(!reference||!frame||!scratch||cfa<0||cfa>3||
       !supportedRatio(exposureRatio)||
       (reinterpret_cast<unsigned long long>(scratch)&15u))return false;
    Work& work=*static_cast<Work*>(scratch);
    if(refWhite==0&&srcWhite==0){
        pyramid(work.ref,reference,cfa);
        pyramid(work.src,frame,cfa);
    }else{
        // A small margin at either rail excludes black-level noise and the
        // knee of a clipped channel. Source limits are in source exposure.
        float lo=.005f*(exposureRatio>1?exposureRatio:1);
        float hi=.975f*(exposureRatio<1?exposureRatio:1);
        Window a,b;
        if(!window(refBlack,refWhite,lo,hi,a)||
           !window(srcBlack,srcWhite,lo/exposureRatio,hi/exposureRatio,b))return false;
        pyramid<true>(work.ref,reference,cfa,a);
        pyramid<true>(work.src,frame,cfa,b);
    }
    Model model;
    float exposure=1;
    if(!coarse(work,model,exposure))return false;
    if(fine(work,grid,model,exposure))return true;
    clear(grid);return false;
}
} // namespace shift
