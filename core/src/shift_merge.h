#pragma once
#include "shift_align.h"

// Forward-project measured Bayer sites onto a 2x lattice. All storage belongs
// to the caller. Strips can be computed independently, in any order.
namespace shift {
constexpr unsigned MERGE_BYTES=1024u*1024u;
namespace merge_detail {
constexpr int TW=64,TH=32,B=8,TX=TW+2*B,TY=TH+2*B;
constexpr int OX=2*TW+2*B,OY=2*TH+2*B;
struct RGB {float r,g,b;};
struct Bin {float sum,w;};
struct Support {
    float weight,cx,sx,cy,sy,power;
    float coverage()const{
        if(weight<=1.f)return 0;
        // Weighted variance of the subpixel phases on two circles. Multiple
        // copies of one fractional offset still supply just one new pose.
        float spread=power-(cx*cx+sx*sx+cy*cy+sy*sy)/weight;
        float count=(weight-1.f)*.25f;
        return spread<=0?0:(count<1?count:1.f)*(spread<2.f?.5f*spread:1.f);
    }
};
// A separate, lower-frequency exposure estimate survives when only one
// registration phase is present or a clipped color has no close 2x sample.
struct Exposure {
    Bin color[3];
    float trust;
    void add(float r,float g,float b,float wr,float wg,float wb,float q){
        color[0].sum+=r*wr;color[0].w+=wr;
        color[1].sum+=g*wg;color[1].w+=wg;
        color[2].sum+=b*wb;color[2].w+=wb;
        trust+=q;
    }
};
// Short-exposure evidence is independent of super-resolution coverage.
// Retain actual measurements separately from saturated lower bounds. In
// particular a green that recovered above reference white is NOT clipped.
struct Highlights {
    Bin observed[3];
    float lower[3],trust;
    void add(int c,float value,float clean,float weight){
        float w=clean*weight;
        observed[c].sum+=w*value;
        observed[c].w+=w;
        lower[c]+=weight*value;
    }
};
struct Tone {
    float table[2049];
    void init(){
        // Rec.709's continuous join. Newton's method for the twentieth
        // root gives x^(9/20) without a dependency on the math library.
        for(int i=0;i<=2048;i++){
            double x=i/2048.,s=4.5*x;
            if(x>=.018053968510807){
                double q=1;
                for(int j=0;j<11;j++){
                    double q2=q*q,q4=q2*q2,q8=q4*q4;
                    q=(19*q+x/(q8*q8*q2*q))*.05;
                }
                double q2=q*q,q4=q2*q2;
                s=1.09929682680944*q4*q4*q-.09929682680944;
            }
            table[i]=float(255*s);
        }
    }
    float encode(float scene,bool hdr)const{
        if(!(scene>0))return 0;
        // Keep Standard 709 midtones. In HDR start the tangent shoulder
        // at scene 0.50 to leave more display codes for recovered whites.
        float x=hdr&&scene>.5f?1.f-.4375f/(1.f+27.f*(scene-.5f)/14.f):
                scene<=.75f?1.5f*scene/(1.f+2.f*scene/3.f):1.f-.25f/(1.f+8.f*(scene-.75f)/3.f);
        float f=x*2048.f;
        int i=int(f);
        if(i>=2048)return 255;
        return table[i]+(f-i)*(table[i+1]-table[i]);
    }
};
struct Tile {
    float raw[TY][TX],green[TY][TX],greenHead[TY][TX];
    RGB base[TY][TX];
    Bin channel[3][OY*OX];
    Support support[(TH+8)*(TW+8)];
    Exposure exposure[(TH+8)*(TW+8)];
    Highlights highlights[(TH+8)*(TW+8)];
    Tone tone;
};
static_assert(sizeof(Tile)<=MERGE_BYTES,"check merge scratch size");
inline float small(float a,float b){return a<b?a:b;}
inline float large(float a,float b){return a>b?a:b;}
inline float magnitude(float a){return a<0?-a:a;}
inline float sat(float a){return small(1.f,large(a,0.f));}
inline float smooth(float x){x=sat(x);return x*x*(3-2*x);}
inline float clipped(float fraction){return smooth((fraction-.965f)/.034f);}
inline int nearest(float a){return int(a+(a<0?-.5f:.5f));}
inline int reflect(int p,int size){return p<0?-p:p>=size?2*(size-1)-p:p;}
inline float dot(const float* a,float r,float g,float b){return a[0]*r+a[1]*g+a[2]*b;}
inline float luma(const RGB& a){return .25f*(a.r+a.b)+.5f*a.g;}
inline float delta(float a,float b){return magnitude(a-b);}
struct Camera {
    float black[4],scale[4],m[9],ceiling[4],fraction[4],ratio;
    bool init(const float* md,const float* inverse){
        if(!(md[4]>0&&md[4]<=65535&&supportedRatio(md[18])))return false;
        ratio=md[18];
        for(int i=0;i<4;i++){
            if(!(md[i]>=0&&md[i]<md[4]&&md[i+5]>0&&md[i+5]<=64))return false;
            black[i]=md[i];
            ceiling[i]=md[i+5]*ratio;
            fraction[i]=1.f/ceiling[i];
            scale[i]=ceiling[i]/(md[4]-md[i]);
        }
        const float* c=md+9;
        for(int i=0;i<9;i++)if(!(magnitude(c[i])<=64))return false;
        // Normalize frame-specific CCM changes into the reference camera
        // basis, retaining the native color plane of the measured sample.
        for(int i=0;i<3;i++)for(int j=0;j<3;j++){
            const float* u=inverse+3*i;
            m[3*i+j]=dot(u,c[j],c[3+j],c[6+j]);
        }
        return true;
    }
    float value(unsigned short raw,int site)const{return (float(raw)-black[site])*scale[site];}
};
inline bool invert(const float* a,float* b){
    for(int r=0;r<3;r++)for(int c=0;c<3;c++){
        int i=3*((c+1)%3),j=3*((c+2)%3),p=(r+1)%3,q=(r+2)%3;
        b[3*r+c]=a[i+p]*a[j+q]-a[i+q]*a[j+p];
    }
    float d=dot(a,b[0],b[3],b[6]);
    if(!(magnitude(d)>.00001f))return false;
    for(int i=0;i<9;i++)b[i]/=d;
    return true;
}

// The independent reference reconstruction also supplies the motion guide.
// Interpolate green along the smoother direction, then interpolate R-G and
// B-G on their own lattices. Reflect the border without changing CFA phase.
inline void reference(Tile& t,const unsigned short* frame,const Camera& cam,int cfa,int x0,int y0,
                      int width=W,int height=H){
    for(int y=0;y<TY;y++){
        auto row=frame+reflect(y0+y-B,height)*width;
        for(int x=0;x<TX;x++){
            int k=2*(y&1)+(x&1);
            t.raw[y][x]=cam.value(row[reflect(x0+x-B,width)],k);
        }
    }
    for(int y=1;y<TY-1;y++)for(int x=1;x<TX-1;x++){
        int k=(2*(y&1)+(x&1))^cfa;
        if(k==1||k==2){
            t.green[y][x]=t.raw[y][x];
            t.greenHead[y][x]=cam.ceiling[k^cfa];
        }
        else{
            float a=t.raw[y][x-1],b=t.raw[y][x+1],c=t.raw[y-1][x],d=t.raw[y+1][x];
            float h=.005f+delta(a,b),v=.005f+delta(c,d);
            t.green[y][x]=.5f*((a+b)*v+(c+d)*h)/(h+v);
            // Gr and Gb have separate black levels and white balance gains.
            // Interpolate their white levels with the same weights as green.
            t.greenHead[y][x]=(cam.ceiling[k^cfa^1]*v+cam.ceiling[k^cfa^2]*h)/(h+v);
        }
    }
    for(int y=2;y<TY-2;y++)for(int x=2;x<TX-2;x++){
        int k=(2*(y&1)+(x&1))^cfa;
        auto chroma=[&](int i,int j){return t.raw[j][i]-t.green[j][i];};
        auto plane=[&](int component){
            int s=component^k;
            if(!s)return t.raw[y][x];
            float diff=s==1?.5f*(chroma(x-1,y)+chroma(x+1,y)):
                       s==2?.5f*(chroma(x,y-1)+chroma(x,y+1)):
                       .25f*(chroma(x-1,y-1)+chroma(x-1,y+1)+chroma(x+1,y-1)+chroma(x+1,y+1));
            return t.green[y][x]+diff;
        };
        t.base[y][x]={plane(0),t.green[y][x],plane(3)};
    }
}
inline RGB mix(const RGB& a,const RGB& b,float u){
    return {a.r+(b.r-a.r)*u,a.g+(b.g-a.g)*u,a.b+(b.b-a.b)*u};
}
inline float visible(float fraction){
    // Sensor-domain shoulder, before WB, CCM or scale. A clipped measurement
    // gives a lower bound, not a reliable estimate of the scene radiance.
    float a=sat((.985f-fraction)*12.5f);
    return a*a*(3-2*a);
}
// Compare a source 2x2 cell to its projected neighborhood. Texture increases
// tolerance for real subpixel detail. A color residual rejects isoluminant
// motion, and a separate green-site residual catches isolated bright defects.
inline float agreement(const Tile& t,int x,int y,float r,float g,float b,float split,const RGB* ceiling){
    const RGB& a=t.base[y+B][x+B];const RGB& c=t.base[y+B][x+B+1];
    const RGB& d=t.base[y+B+1][x+B];const RGB& e=t.base[y+B+1][x+B+1];
    float rr=.25f*(a.r+c.r+d.r+e.r),gg=.25f*(a.g+c.g+d.g+e.g),bb=.25f*(a.b+c.b+d.b+e.b);
    if(ceiling){
        // Compare only radiance observable in BOTH exposures. Keep the
        // unclipped original values for the actual fusion below.
        rr=small(rr,ceiling->r);gg=small(gg,ceiling->g);bb=small(bb,ceiling->b);
        r=small(r,ceiling->r);g=small(g,ceiling->g);b=small(b,ceiling->b);
    }
    float l=luma(a),m=luma(c),n=luma(d),p=luma(e);
    float span=large(large(l,m),large(n,p))-small(small(l,m),small(n,p));
    float err=delta(.25f*(r+b)+.5f*g,.25f*(rr+bb)+.5f*gg);
    float color=large(delta(r,rr),large(delta(g,gg),delta(b,bb)));
    float limit=.024f+.16f*large(gg,0.f)+1.15f*span;
    float u=large(err,large(.52f*color,.42f*split))/limit;
    float w=1.f-sat(u*u);
    return w*w;
}

// Compact positive kernel centered on the *fractional* sensor sample.
// Three taps per axis, no negative lobes or sharpening pass.
struct Footprint {
    int ix,iy;
    float taps[9],cx,sx,cy,sy,power;
    static float kernel(float d){
        float x=1.f-d*d*(4.f/9.f);
        return x*x*x;
    }
    void make(float dx,float dy){
        float x=.5f-2*dx,y=.5f-2*dy;
        ix=nearest(x);iy=nearest(y);
        x-=ix;y-=iy;
        for(int j=-1;j<=1;j++)for(int i=-1;i<=1;i++)taps[4+j*3+i]=kernel(x-i)*kernel(y-j);
        float u=dx-nearest(dx),v=dy-nearest(dy);
        // Periodic phase coordinates. Offsets -0.5 and +0.5 are identical.
        cx=1-4*magnitude(u);sx=8*u*(1-2*magnitude(u));
        cy=1-4*magnitude(v);sy=8*v*(1-2*magnitude(v));
        power=cx*cx+sx*sx+cy*cy+sy*sy;
    }
    void add(Bin* dst,float value,float confidence)const{
        for(int j=0;j<3;j++)for(int i=0;i<3;i++){
            Bin& b=dst[(j-1)*OX+i-1];
            float w=confidence*taps[j*3+i];
            b.sum+=w*value;b.w+=w;
        }
    }
};
// Both layouts share the same reconstruction and highlight logic. The fixed
// layout keeps the original 4096x3072 grid ABI and compile-time strides.
struct FixedLayout {
    using MotionGrid=Grid;
    static constexpr int width=W,height=H,gw=GW,gh=GH;
    static const Grid& at(const void* grids,int i){return static_cast<const Grid*>(grids)[i];}
    static const Motion& cell(const Grid& g,int i,int j){return g.cells[j][i];}
    static Motion motion(const Grid& g,float x,float y){return sample(g,x,y);}
};
template<class Layout>
inline Motion modelAt(const typename Layout::MotionGrid& grid,float x,float y,const Layout& layout){
    // When a saturated region has no local contrast, align() still stores
    // the fitted camera transform at the zero-confidence grid centers.
    float u=small(layout.gw-1,large(0,(x-31.5f)/STEP)),v=small(layout.gh-1,large(0,(y-31.5f)/STEP));
    int i=int(u),j=int(v);
    if(i>=layout.gw-1)--i;
    if(j>=layout.gh-1)--j;
    u-=i;v-=j;
    const Motion& a=layout.cell(grid,i,j);const Motion& b=layout.cell(grid,i+1,j);
    const Motion& c=layout.cell(grid,i,j+1);const Motion& d=layout.cell(grid,i+1,j+1);
    float wa=(1-u)*(1-v),wb=u*(1-v),wc=(1-u)*v,wd=u*v;
    return {wa*a.dx+wb*b.dx+wc*c.dx+wd*d.dx,
            wa*a.dy+wb*b.dy+wc*c.dy+wd*d.dy,.52f};
}
inline Motion modelAt(const Grid& grid,float x,float y){
    return modelAt(grid,x,y,FixedLayout{});
}
template<bool HDR,class Layout>
inline void scatter(Tile& t,const unsigned short* frame,const Camera& cam,int cfa,
                    int x0,int y0,const typename Layout::MotionGrid* grid,const Camera& ref,const Layout& layout){
    // Use globally anchored source blocks, independent of tile and strip
    // boundaries. Evaluate the inverse flow near each block's center.
    const int width=layout.width,height=layout.height;
    float minX=0,maxX=0,minY=0,maxY=0;
    // 192/3072 of the original grid. Require at least four cells on tiny sensors.
    int enough=(layout.gw*layout.gh+15)/16;
    bool allowModel=HDR&&grid&&cam.ratio>1.25f*ref.ratio&&grid->inliers>=(enough<4?4:enough)&&grid->confidence>.22f;
    bool shorter=grid&&cam.ratio>1.025f*ref.ratio;
    RGB ceiling;
    if(HDR||shorter){
        auto bound=[&](int k){return .965f*small(ref.ceiling[k],cam.ceiling[k]);};
        ceiling={bound(cfa),small(bound(cfa^1),bound(cfa^2)),bound(cfa^3)};
    }
    if(grid){
        minX=minY=1.e5f;maxX=maxY=-1.e5f;
        for(int j=y0/STEP-1;j<=y0/STEP+1;j++)for(int i=x0/STEP-1;i<=x0/STEP+1;i++){
            if(i<0||i>=layout.gw||j<0||j>=layout.gh)continue;
            const Motion& m=layout.cell(*grid,i,j);
            if(!((m.confidence>0||allowModel)&&magnitude(m.dx)<width&&magnitude(m.dy)<height))continue;
            minX=small(minX,m.dx);maxX=large(maxX,m.dx);minY=small(minY,m.dy);maxY=large(maxY,m.dy);
        }
        if(minX>maxX)return;
    }
    int left=(x0+nearest(minX)-4)&~7,top=(y0+nearest(minY)-4)&~7;
    int right=x0+TW+nearest(maxX)+4,bottom=y0+TH+nearest(maxY)+4;
    if(left<0)left=0;
    if(top<0)top=0;
    if(right>width)right=width;
    if(bottom>height)bottom=height;
    for(int by=top;by<bottom;by+=8)for(int bx=left;bx<right;bx+=8){
        Motion m={0,0,1};
        bool model=false;
        if(grid){
            m=layout.motion(*grid,bx+3.5f-grid->dx,by+3.5f-grid->dy);
            if(allowModel&&m.confidence<.3f){
                m=modelAt(*grid,bx+3.5f-grid->dx,by+3.5f-grid->dy,layout);
                model=true;
            }
            if(!(m.confidence>.04f&&magnitude(m.dx)<width&&magnitude(m.dy)<height))continue;
            m=model?modelAt(*grid,bx+3.5f-m.dx,by+3.5f-m.dy,layout):layout.motion(*grid,bx+3.5f-m.dx,by+3.5f-m.dy);
            if(!(m.confidence>.04f&&magnitude(m.dx)<width&&magnitude(m.dy)<height))continue;
        }
        Footprint f;f.make(m.dx,m.dy);
        int refX=bx-x0-nearest(m.dx),refY=by-y0-nearest(m.dy);
        for(int y=0;y<8;y+=2)for(int x=0;x<8;x+=2){
            // Partial 8x8 blocks at the right and bottom still have complete
            // Bayer cells because both input dimensions are even.
            if(bx+x>=width||by+y>=height)continue;
            int rx=refX+x,ry=refY+y;
            if(rx< -3||ry< -3||rx>TW+1||ry>TH+1)continue;
            const unsigned short* row=frame+(by+y)*width+bx+x;
            float v[4]={cam.value(row[0],0),cam.value(row[1],1),
                        cam.value(row[width],2),cam.value(row[width+1],3)};
            float r=v[cfa],b=v[cfa^3],ga=v[cfa^1],gb=v[cfa^2],g=.5f*(ga+gb);
            float q=1.f;
            float wr=1,wga=1,wgb=1,wb=1;
            bool highlight=shorter&&(r>.86f*ref.ceiling[cfa]||g>.86f*ref.ceiling[cfa^1]||
                                     b>.86f*ref.ceiling[cfa^3]);
            if constexpr(HDR){
                wr=visible(r*cam.fraction[cfa]);wb=visible(b*cam.fraction[cfa^3]);
                wga=visible(ga*cam.fraction[cfa^1]);wgb=visible(gb*cam.fraction[cfa^2]);
                if(!highlight&&wr+wga+wgb+wb<=0)continue;
                if(model){
                    const RGB& base=t.base[ry+B][rx+B];
                    if(!(base.r>.92f*ceiling.r||base.g>.92f*ceiling.g||base.b>.92f*ceiling.b))continue;
                }
            }
            if(grid){
                float red=dot(cam.m,r,g,b),blue=dot(cam.m+6,r,g,b);
                g=dot(cam.m+3,r,g,b);r=red;b=blue;
                float split=(ga-gb)*cam.m[4];
                ga=g+.5f*split;gb=g-.5f*split;
                q=m.confidence*agreement(t,rx,ry,r,g,b,magnitude(split),HDR||highlight?&ceiling:nullptr);
                if(!(q>.005f))continue;
            }
            if(highlight&&q>.05f){
                // Decide observability in the native sensor domain, before
                // white balance, CCM mixing or exposure normalization.
                float cr=1-clipped(v[cfa]*cam.fraction[cfa]);
                float cb=1-clipped(v[cfa^3]*cam.fraction[cfa^3]);
                float ca=1-clipped(v[cfa^1]*cam.fraction[cfa^1]);
                float cd=1-clipped(v[cfa^2]*cam.fraction[cfa^2]);
                float green=ca+cd>.001f?(ga*ca+gb*cd)/(ca+cd):g;
                for(int j=0;j<2;j++)for(int i=0;i<2;i++){
                    Highlights& h=t.highlights[(ry+j+4)*(TW+8)+rx+i+4];
                    h.trust+=q;
                    h.add(0,r,cr,q);h.add(1,green,large(ca,cd),q);h.add(2,b,cb,q);
                }
            }
            if constexpr(HDR){
                if(wr+wga+wgb+wb<=0)continue;
                // Relative inverse variance: shot noise scales with exposure
                // ratio, read noise with its square. Use the reference guide
                // for the estimate to avoid preferentially selecting bright noise.
                float light=large(0,t.base[ry+B][rx+B].g);
                float noise=(light+.025f)/(cam.ratio*(light+.025f*cam.ratio));
                wr*=noise;wga*=noise;wgb*=noise;wb*=noise;
                float wg=.5f*(wga+wgb);
                float mean=wg>0?.5f*(ga*wga+gb*wgb)/wg:g;
                for(int j=0;j<2;j++)for(int i=0;i<2;i++)
                    t.exposure[(ry+j+4)*(TW+8)+rx+i+4].add(r,mean,b,wr*q,wg*q,wb*q,q);
                // Global motion is suitable for filling clipped areas, never
                // evidence for local subpixel super-resolution.
                if(model)continue;
            }
            if(grid){
                // Each cell contributes to a 2x2 region of the support map.
                // Unlike kernel density, this counts distinct input frames.
                for(int j=0;j<2;j++)for(int i=0;i<2;i++){
                    Support& s=t.support[(ry+j+4)*(TW+8)+rx+i+4];
                    s.weight+=q;s.cx+=q*f.cx;s.sx+=q*f.sx;
                    s.cy+=q*f.cy;s.sy+=q*f.sy;s.power+=q*f.power;
                }
            }
            int base=(2*(by+y-y0)+f.iy+B)*OX+2*(bx+x-x0)+f.ix+B;
            int u=(cfa&1)*2,w=(cfa&2)*OX;
            f.add(t.channel[0]+base+w+u,r,q*wr);
            f.add(t.channel[1]+base+w+2-u,ga,q*wga);
            f.add(t.channel[1]+base+2*OX-w+u,gb,q*wgb);
            f.add(t.channel[2]+base+2*OX-w+2-u,b,q*wb);
        }
    }
}
inline float resolve(const Bin& bin,float base,float confidence){
    // Less than one effective footprint: fade to the independent reference.
    if(!(bin.w>.001f))return base;
    return base+(bin.sum/bin.w-base)*confidence*sat(bin.w*1.35f);
}
inline unsigned char code(float v){
    return v<=0?0:v>=255?255:static_cast<unsigned char>(v+.5f);
}
inline unsigned short linear(float v,float units=8192.f){
    float code=v*units;
    return !(code>0)?0:code>=65535.f?65535:static_cast<unsigned short>(code+.5f);
}
inline float recover(const Bin& e,float base,float fraction,float trust){
    if(!(e.w>.05f))return base;
    float bright=sat((fraction-.81f)*7.f),dark=sat((.085f-fraction)*15.f);
    return base+(e.sum/e.w-base)*large(bright,dark)*trust*sat(e.w*.4f);
}
// A sensor site reaching white after undoing WB is a censored measurement.
// Prefer a real, shorter observation, before interpolating with the dense
// grid. Otherwise a partially covered grid still blends in clipped green.
inline float restore(float& value,float fraction,const Highlights& h,int c){
    float hit=clipped(fraction);
    if(hit<=0||h.trust<=.05f)return hit;
    const Bin& obs=h.observed[c];
    float trust=sat((h.trust-.05f)/.7f);
    float known=sat(4.f*obs.w/h.trust);
    float lower=h.lower[c]/h.trust;
    float measured=obs.w>.0001f?obs.sum/obs.w:lower;
    float target=lower+known*(measured-lower);
    value+=(target-value)*hit*trust;
    return hit*(1.f-known*trust);
}
// Preserve measured chroma. Only infer a missing channel on a plausible
// neutral highlight, where the remaining channels are both bright and
// mutually consistent. A red/blue LED with weak green fails this test.
inline void protect(float& r,float& g,float& b,float hr,float hg,float hb){
    if(!(hr+hg+hb>0))return;
    float peak=large(r,large(g,b));
    if(!(peak>0))return;
    auto neutral=[&](float x,float hit){
        return hit+(1.f-hit)*smooth((x/peak-.65f)/.27f);
    };
    float trust=small(neutral(r,hr),small(neutral(g,hg),neutral(b,hb)));
    r+=(peak-r)*hr*trust;g+=(peak-g)*hg*trust;b+=(peak-b)*hb*trust;
}
inline void output(const Tile& t,int x0,int y0,int begin,int end,int height,const float* c,
                   unsigned char* out,int* supported,bool hdr,const Camera& cam,int cfa,
                    unsigned short* rgb,int rgbY,float units,int width){
    for(int y=begin;y<end;y++)for(int x=0;x<TW&&x0+x<width;x++){
        const Support& s=t.support[(y+4)*(TW+8)+x+4];
        // Repeated identical poses do not constitute subpixel coverage.
        float confidence=s.coverage();
        if(supported&&confidence>=.5f)++*supported;
        int index=2*(y0+y)*(width*2)+2*(x0+x);
        float sumY=0,sumR=0,sumB=0;
        for(int j=0;j<2;j++)for(int i=0;i<2;i++){
            // Same field of view as the original sensor. Output centers lie
            // a quarter of a sensor pitch either side of the source center.
            int u=x+B,v=y+B,a=u+2*i-1,b=v+2*j-1;
            RGB ref=mix(mix(t.base[v][u],t.base[v][a],.25f),mix(t.base[b][u],t.base[b][a],.25f),.25f);
            RGB origin=ref;
            if(hdr){
                const Exposure& e=t.exposure[(y+4)*(TW+8)+x+4];
                float trust=sat((e.trust-1.f)*.5f);
                ref.r=recover(e.color[0],ref.r,ref.r*cam.fraction[cfa],trust);
                ref.g=recover(e.color[1],ref.g,ref.g*cam.fraction[cfa^1],trust);
                ref.b=recover(e.color[2],ref.b,ref.b*cam.fraction[cfa^3],trust);
            }
            int k=(2*y+j+B)*OX+2*x+i+B;
            bool bright=origin.g>.965f*small(cam.ceiling[cfa^1],cam.ceiling[cfa^2])||
                        origin.r>.965f*cam.ceiling[cfa]||origin.b>.965f*cam.ceiling[cfa^3];
            // The HDR lattice has already excluded saturated samples. Its
            // details can be retained over the restored lower-frequency color.
            float hr=0,hg=0,hb=0;
            if(bright){
                float head=(9*t.greenHead[v][u]+3*t.greenHead[v][a]+
                            3*t.greenHead[b][u]+t.greenHead[b][a])*.0625f;
                const Highlights& h=t.highlights[(y+4)*(TW+8)+x+4];
                // Interpolating R-G and B-G across unequal green gains can
                // make a white raw cell appear slightly below the clipping
                // threshold. Even a small residual of the clipped reference
                // tints a reconstructed 3 EV highlight. Verify all four
                // original sites before preferring the shorter observation.
                bool white=hdr&&h.trust>.05f;
                for(int site=0;site<4&&white;site++)
                    white=t.raw[(v&~1)+(site>>1)][(u&~1)+(site&1)]*cam.fraction[site]>=.999f;
                hr=restore(ref.r,white?1.f:origin.r*cam.fraction[cfa],h,0);
                hg=restore(ref.g,white?1.f:origin.g/head,h,1);
                hb=restore(ref.b,white?1.f:origin.b*cam.fraction[cfa^3],h,2);
            }
            auto fine=[&](int color,float base,float before){
                // Ordinary bursts may contain a slightly shorter exposure,
                // but the normal lattice itself includes clipped values.
                if(!hdr&&base!=before)return base;
                return resolve(t.channel[color][k],base,confidence);
            };
            float r=fine(0,ref.r,origin.r);
            float g=fine(1,ref.g,origin.g);
            float z=fine(2,ref.b,origin.b);
            if(bright)protect(r,g,z,hr,hg,hb);
            float lr=dot(c,r,g,z),lg=dot(c+3,r,g,z),lb=dot(c+6,r,g,z);
            if(rgb){
                auto p=rgb+3*((2*(rgbY+y)+j)*2*width+2*(x0+x)+i);
                p[0]=linear(lr,units);p[1]=linear(lg,units);p[2]=linear(lb,units);
            }
            if(!out)continue;
            float red=t.tone.encode(lr,hdr),green=t.tone.encode(lg,hdr),blue=t.tone.encode(lb,hdr);
            float l=.299f*red+.587f*green+.114f*blue;
            out[index+j*2*width+i]=code(l);
            sumY+=l;sumR+=red;sumB+=blue;
        }
        // JPEG full-range BT.601. NV21 stores V first, then U.
        if(!out)continue;
        int uv=4*width*height+(y0+y)*2*width+2*(x0+x);
        out[uv]=code(128.f+.17831669f*(sumR-sumY));
        out[uv+1]=code(128.f+.14108352f*(sumB-sumY));
    }
}
// count contiguous grids, count x 19 floats: black[4], white, gains[4], row-major
// camera-to-linear-709[9], exposure factor. Frame zero is the reference.
// y0 and rows count original RAW rows. By default nv21 points at a full
// image. With compact=true it holds only these rows: 2*rows Y, then rows VU.
// Optional RGB always contains just the stripe: linear Rec.709 D65, interleaved
// uint16, 1.0 = 8192 >> extraStops. Wide HDR brackets keep more linear
// headroom. The JPEG shoulder always operates on the original scene values.
template<class Layout>
inline bool render(const unsigned short* const* frames,const void* grids,const float* metadata,
                   int cfa,int y0,int rows,unsigned char* nv21,void* scratch,bool compact,int* supported,
                   int count,bool hdr,unsigned short* rgb,int extraStops,const Layout& layout){
    const int width=layout.width,height=layout.height;
    if((count!=16&&count!=32&&count!=48&&count!=64)||!frames||!frames[0]||!grids||!metadata||(!nv21&&!rgb)||!scratch||
       (reinterpret_cast<__UINTPTR_TYPE__>(scratch)&15)||(reinterpret_cast<__UINTPTR_TYPE__>(rgb)&1)||
       extraStops<0||extraStops>2||(extraStops&&(!hdr||count!=48))||
       cfa<0||cfa>3||y0<0||y0>=height||rows<=0||rows>height-y0)return false;
    const float units=float(8192>>extraStops);
    if(supported)*supported=0;
    float inverse[9];
    if(!invert(metadata+9,inverse))return false;
    Camera cameras[64];bool use[64];
    const typename Layout::MotionGrid* motion[64];
    for(int i=0;i<count;i++){
        motion[i]=i?&layout.at(grids,i):nullptr;
        use[i]=frames[i]&&(!i||motion[i]->valid)&&cameras[i].init(metadata+19*i,inverse);
    }
    if(!use[0])return false;
    Tile& t=*static_cast<Tile*>(scratch);
    if(nv21)t.tone.init();
    for(int y=y0/TH*TH;y<y0+rows;y+=TH)for(int x=0;x<width;x+=TW){
        for(auto& channel:t.channel)for(Bin& v:channel){v.sum=0;v.w=0;}
        for(Support& s:t.support){s.weight=s.cx=s.sx=s.cy=s.sy=s.power=0;}
        for(Highlights& h:t.highlights){
            h.trust=0;
            for(int i=0;i<3;i++){h.lower[i]=0;h.observed[i].w=h.observed[i].sum=0;}
        }
        if(hdr)for(Exposure& e:t.exposure){
            e.trust=0;
            for(Bin& b:e.color)b.w=b.sum=0;
        }
        reference(t,frames[0],cameras[0],cfa,x,y,width,height);
        for(int i=0;i<count;i++)if(use[i]){
            if(hdr)scatter<true>(t,frames[i],cameras[i],cfa,x,y,motion[i],cameras[0],layout);
            else scatter<false>(t,frames[i],cameras[i],cfa,x,y,motion[i],cameras[0],layout);
        }
        output(t,x,compact?y-y0:y,y0>y?y0-y:0,y+TH>y0+rows?y0+rows-y:TH,
               compact?rows:height,metadata+9,nv21,supported,hdr,cameras[0],cfa,rgb,y-y0,units,width);
    }
    return true;
}
} // namespace merge_detail

inline bool merge(const unsigned short* const* frames,const Grid* grids,const float* metadata,
                  int cfa,int y0,int rows,unsigned char* nv21,void* scratch,bool compact=false,int* supported=nullptr,
                  int count=16,bool hdr=false,unsigned short* rgb=nullptr,int extraStops=0){
    if(!nv21)return false;
    return merge_detail::render(frames,grids,metadata,cfa,y0,rows,nv21,scratch,compact,supported,
                                count,hdr,rgb,extraStops,merge_detail::FixedLayout{});
}
} // namespace shift
