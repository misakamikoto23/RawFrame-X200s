package lab.x200s.raw;

import java.io.IOException;
import java.util.Arrays;
import lab.x200s.raw.PortableHdrMerge.Frame;
import lab.x200s.raw.PortableHdrMerge.Guard;

/** Sparse registration of each green plane directly to the selected reference.
 * A reference pixel (x,y), relative to the image centre, lies at
 * (x+dx+xx*x+xy*y, y+dy+yx*x+yy*y) in the source. Units are sensor pixels. */
final class PortableShiftAlign {
    private static final int NX=6,NY=5,N=NX*NY,HALF=8,SIDE=2*HALF;
    private final int w,h,g,near,wide,stops;
    private int radius,pitch;
    private final Frame[] frames;
    final int reference;
    final float[] dx,dy,xx,xy,yx,yy,error;
    final String[] reason;
    final boolean[] valid;
    int used;
    float coverage;
    String status="准备配准";
    private final float[] px=new float[N],py=new float[N],quality=new float[N];
    private final float[] ux=new float[N],uy=new float[N];
    private float[] source;
    private final float[] ref=new float[N*SIDE*SIDE];
    private final float[] v=new float[6];
    private static final int PICKS=10;
    private final int[] xs=new int[PICKS],ys=new int[PICKS];
    private final float[] costs=new float[PICKS];
    private int selections;
    private static final float RETRY_LOSS=.055f;
    private final int[] origin=new int[N],samples=new int[12*N];
    private final float[] levels=new float[12*N],weight=new float[12*N];

    PortableShiftAlign(int w,int h,int cfa,Frame[] frames)throws IOException{
        this(w,h,cfa,frames,1);
    }
    PortableShiftAlign(int w,int h,int cfa,Frame[] frames,int stops)throws IOException{
        this(w,h,cfa,frames,stops,-1);
    }
    PortableShiftAlign(int w,int h,int cfa,Frame[] frames,int stops,int preferred)throws IOException{
        if(w<32||h<32||((w|h)&1)!=0||(long)w*h>26_000_000L||cfa<0||cfa>3||
                frames==null||!ShiftBracket.valid(frames.length)||stops<1||stops>3)
            throw new IOException("超分配准参数无效");
        this.w=w;this.h=h;this.frames=frames;this.stops=stops;g=cfa^1;
        int n=frames.length;
        dx=new float[n];dy=new float[n];valid=new boolean[n];error=new float[n];
        xx=new float[n];xy=new float[n];yx=new float[n];yy=new float[n];
        reason=new String[n];Arrays.fill(reason,"pending");
        for(int i=0;i<n;i++){
            Frame f=frames[i];
            if(f==null||f.pixels.limit()!=(long)w*h||i>0&&f.stamp<=frames[i-1].stamp)
                throw new IOException("超分原片尺寸、顺序或时间戳异常");
        }
        // Reuse the small scratch buffer while handheld drift is modest.
        // A second pass can widen the search to 160 sensor pixels per axis.
        wide=Math.min(80,(Math.min(w,h)/2-SIDE)/4);
        near=Math.min(32,wide);
        window(near);
        if(preferred>=n||preferred>=0&&n==ShiftBracket.HDR&&preferred%3!=0)
            throw new IOException("参考帧档位无效");
        reference=preferred>=0?preferred:chooseReference();
    }
    private void window(int cells){
        radius=cells;
        pitch=SIDE+2*radius;
        // Even the wide path needs under 3.6 MiB, independent of frame count.
        if(source==null||source.length<N*pitch*pitch)source=new float[N*pitch*pitch];
        for(int b=0;b<N;b++){
            int x=radius+(w/2-pitch)*(2*(b%NX)+1)/(2*NX);
            int y=radius+(h/2-pitch)*(2*(b/NX)+1)/(2*NY);
            origin[b]=2*(y*w+x);
            // Centre of the 11x11 refined probes in RAW pixel coordinates.
            ux[b]=(2*x+SIDE-w*.5f)/w;
            uy[b]=(2*y+SIDE-h*.5f)/h;
        }
    }

    // A transient AF/AE frame at shutter press must not veto the whole stack.
    // Prefer the original framing when it is sharp and agrees with the group.
    // Restrict candidates to the 0 EV lane, including in a ±3 EV sequence.
    private int chooseReference(){
        boolean hdr=frames.length==ShiftBracket.HDR;
        int best=0,most=0,firstSupport=0;
        double first=0,score=-1;
        for(int i=0;i<frames.length;i+=hdr?3:1){
            Frame f=frames[i];
            int support=0;
            for(int j=0;j<frames.length;j++)if(compatible(f,frames[j],j,hdr,stops))support++;
            if(i==0)firstSupport=support;
            if(support<most)continue;
            // Sample short runs so a file-backed burst touches only a few
            // rows per region. Bound strong edges before summing the gradients.
            double detail=0;
            int offset=(g>>1)*w+(g&1);
            for(int pos:origin)for(int r=1;r<SIDE-2;r+=4){
                int row=pos+offset+2*r*w;
                for(int c=1;c<SIDE-2;c+=2){
                    int p=row+2*c;
                    float v=f.value(p,g);
                    if(v>=.97f)continue;
                    float x=f.value(p+4,g)-v,y=f.value(p+4*w,g)-v;
                    detail+=Math.min(.005f,(x*x+y*y)/(.05f+v*v));
                }
            }
            if(i==0)first=detail;
            if(support>most||detail>score){best=i;most=support;score=detail;}
        }
        return firstSupport==most&&first>=.65*score?0:best;
    }
    private void read(Frame frame,float[] data,int stride,float cap){
        int margin=(stride-SIDE)/2;
        int a=g,b=g^3,da=(a>>1)*w+(a&1),db=(b>>1)*w+(b&1);
        float sa=frame.scale[a]*frame.relative,sb=frame.scale[b]*frame.relative;
        float ba=frame.black[a],bb=frame.black[b];
        int at=0;
        for(int block:origin){
            int start=block-2*margin*(w+1);
            for(int y=0;y<stride;y++,start+=2*w){
                int p=start;
                for(int x=0;x<stride;x++,p+=2){
                    float x0=((frame.pixels.get(p+da)&65535)-ba)*sa;
                    float x1=((frame.pixels.get(p+db)&65535)-bb)*sb;
                    data[at++]=.5f*(Math.min(cap,x0)+Math.min(cap,x1));
                }
            }
        }
    }

    // Dithered probes avoid locking onto the period of a regular sampling grid.
    // Cap each block's influence by normalizing against its own contrast, so a
    // moving, high-contrast foreground does not dominate a textured background.
    private boolean coarse(int index,float cap,float relative){
        // In reference exposure units the noise floor of a -3 EV source
        // increases eightfold. Discard probes in either frame's black floor;
        // normalized noise in those regions must not dominate the search.
        float floor=.008f*Math.max(1f,relative);
        int n=0,seed=37;
        for(int b=0;b<N;b++){
            int pos=b*SIDE*SIDE;
            double a=0,aa=0;
            for(int i=0;i<SIDE*SIDE;i++){
                float v=ref[pos+i];
                a+=v;aa+=v*v;
            }
            double variance=(aa-a*a/(SIDE*SIDE))/(SIDE*SIDE);
            if(variance<.00000016)continue;
            float scale=1f/(.003f*Math.max(1,relative)+2.8f*(float)Math.sqrt(variance));
            for(int j=0;j<12;j++){
                seed=1664525*seed+1013904223;
                int x=1+((seed>>>16)%(SIDE-2)),y=1+((seed&65535)%(SIDE-2));
                float r=ref[pos+y*SIDE+x];
                if(r<floor||r>=cap*.99f)continue;
                samples[n]=(b*pitch+radius+y)*pitch+radius+x;
                levels[n]=r;
                weight[n++]=scale;
            }
        }
        if(n<20){reason[index]="texture";return false;}
        // Use a two-cell grid only on the extended pass. Refine several
        // minima at full cell pitch, since a thin edge can lie between samples.
        int step=radius>near?2:1;
        Arrays.fill(costs,Float.MAX_VALUE);
        int last=costs.length-1;
        for(int y=-radius;y<=radius;y+=step)for(int x=-radius;x<=radius;x+=step){
            float cost=cost(n,x,y,costs[last]);
            if(cost>=costs[last])continue;
            int j=last;
            while(j>0&&costs[j-1]>cost){
                costs[j]=costs[j-1];xs[j]=xs[j-1];ys[j]=ys[j-1];j--;
            }
            costs[j]=cost;xs[j]=x;ys[j]=y;
        }
        if(step>1)for(int i=0;i<=last;i++){
            if(costs[i]==Float.MAX_VALUE)break;
            int cx=xs[i],cy=ys[i];
            for(int y=cy-1;y<=cy+1;y++)for(int x=cx-1;x<=cx+1;x++){
                if(Math.abs(x)>radius||Math.abs(y)>radius)continue;
                float loss=cost(n,x,y,costs[i]);
                if(loss<costs[i]){costs[i]=loss;xs[i]=x;ys[i]=y;}
            }
        }
        selections=last+1;
        boolean found=false;
        for(int i=0;i<selections;i++){
            if(costs[i]<.52f*n)found=true;
            else costs[i]=Float.MAX_VALUE;
        }
        if(!found)reason[index]="search";
        return found;
    }
    private float cost(int n,int x,int y,float best){
        int offset=y*pitch+x;
        float cost=.00001f*n*(Math.abs(x)+Math.abs(y));
        for(int i=0;i<n;i++){
            cost+=Math.min(.70f,Math.abs(source[samples[i]+offset]-levels[i])*weight[i]);
            if(cost>=best)break;
        }
        return cost;
    }

    // Same symmetric interpolation principle as the native Shift matcher.
    // Cubic corrections on both axes reduce the fractional bias of bilinear
    // intensities. Gradients use centered differences at the same locations.
    private void tap(float[] p,int pos,int stride,float x,float y,int k){
        float a=p[pos],b=p[pos+1],c=p[pos+stride],d=p[pos+stride+1];
        float left=p[pos-1]*(1-y)+p[pos+stride-1]*y;
        float right=p[pos+2]*(1-y)+p[pos+stride+2]*y;
        float top=p[pos-stride]*(1-x)+p[pos-stride+1]*x;
        float bottom=p[pos+2*stride]*(1-x)+p[pos+2*stride+1]*x;
        float a0=a+(c-a)*y,a1=b+(d-b)*y,b0=a+(b-a)*x,b1=c+(d-c)*x;
        float ex=(x-2)*(left-2*a0+a1)-(x+1)*(right-2*a1+a0);
        float ey=(y-2)*(top-2*b0+b1)-(y+1)*(bottom-2*b1+b0);
        v[k]=a0+(a1-a0)*x+(x*(1-x)*ex+y*(1-y)*ey)/6;
        v[k+1]=.5f*((1-x)*(a1-left)+x*(right-a0));
        v[k+2]=.5f*((1-y)*(b1-top)+y*(bottom-b0));
    }
    private float refine(int block){
        float u=px[block],t=py[block];
        for(int iteration=0;iteration<5;iteration++){
            int ix=Math.round(u),iy=Math.round(t);
            if(Math.abs(ix)>radius+1||Math.abs(iy)>radius+1)return 0;
            float ax=.5f-.5f*(u-ix),ay=.5f-.5f*(t-iy);
            int r=block*SIDE*SIDE,s=(block*pitch+radius+iy)*pitch+radius+ix;
            double a=0,b=0,x=0,y=0,aa=0,bb=0,ab=0,xx=0,xy=0,yy=0,xe=0,ye=0;
            int n=0;
            for(int j=2;j<SIDE-3;j++)for(int i=2;i<SIDE-3;i++){
                tap(ref,r+j*SIDE+i,SIDE,ax,ay,0);
                tap(source,s+j*pitch+i,pitch,1-ax,1-ay,3);
                double p=v[0],q=v[3],gx=.5*(v[1]+v[4]),gy=.5*(v[2]+v[5]);
                a+=p;b+=q;aa+=p*p;bb+=q*q;ab+=p*q;
                x+=gx;y+=gy;xx+=gx*gx;xy+=gx*gy;yy+=gy*gy;
                xe+=gx*(p-q);ye+=gy*(p-q);n++;
            }
            aa-=a*a/n;bb-=b*b/n;ab-=a*b/n;
            xx-=x*x/n;xy-=x*y/n;yy-=y*y/n;xe-=x*(a-b)/n;ye-=y*(a-b)/n;
            double det=xx*yy-xy*xy,trace=xx+yy;
            boolean weak=aa<.000004*n||bb<.000004*n||det<.0000004*n*trace;
            if(aa<.00000016*n||bb<.00000016*n||ab<=0||det<=.003*trace*trace||
                    det<.000000012*n*trace||Math.abs(a-b)>.10*(.04*n+a))return 0;
            float du=(float)((yy*xe-xy*ye)/det),dv=(float)((xx*ye-xy*xe)/det);
            float step=du*du+dv*dv;
            if(!(step<1.6f))return 0;
            if(step<.000025f||iteration==4){
                double corr=ab/Math.sqrt(aa*bb);
                // Low-contrast patches are useful when the gradients agree
                // accurately in both frames. Flat or noisy patches still fail.
                if(step>.01f||corr<(weak?.93:.80)||ab<.55*Math.max(aa,bb))return 0;
                px[block]=2*(u+du*.5f);py[block]=2*(t+dv*.5f);
                return (float)Math.min(1,corr);
            }
            // A damped update also converges on detail close to the cell Nyquist frequency.
            u+=.78f*du;t+=.78f*dv;
        }
        return 0;
    }

    private float distance(int i,float x,float y){
        float a=px[i]-x,b=py[i]-y;
        return a*a+b*b;
    }
    // A rigid shift is a fast path only. At 4K, just 0.05 degrees of roll
    // separates opposite corners by over four pixels. Never widen the inlier
    // radius to accept it: fit and use the spatially varying shift instead.
    private final class Model {
        float x,y,a,b,c,d;
        void set(Model m){x=m.x;y=m.y;a=m.a;b=m.b;c=m.c;d=m.d;}
        void translation(float tx,float ty){x=tx;y=ty;a=b=c=d=0;}
        float residual(int i){return distance(i,x+a*ux[i]+b*uy[i],y+c*ux[i]+d*uy[i]);}
        boolean bounded(){
            // Slopes are in pixels per whole image width or height. Bound
            // both lens breathing / shear and displacement extrapolation.
            float shear=b/h+c/w,stretch=a/w-d/h;
            return a*a+c*c<Math.min(.0009f*w*w,36*36)&&b*b+d*d<Math.min(.0009f*h*h,36*36)
                    &&shear*shear+stretch*stretch<.00002025f;
        }
        boolean through(int i,int j,int k){
            float l=ux[j]-ux[i],m=uy[j]-uy[i],r=ux[k]-ux[i],s=uy[k]-uy[i];
            float det=l*s-m*r;
            if(Math.abs(det)<.022f)return false;
            a=((px[j]-px[i])*s-(px[k]-px[i])*m)/det;
            b=((px[k]-px[i])*l-(px[j]-px[i])*r)/det;
            c=((py[j]-py[i])*s-(py[k]-py[i])*m)/det;
            d=((py[k]-py[i])*l-(py[j]-py[i])*r)/det;
            x=px[i]-a*ux[i]-b*uy[i];
            y=py[i]-c*ux[i]-d*uy[i];
            return bounded();
        }
        float score(){
            float sum=0;
            for(int i=0;i<N;i++)if(quality[i]>0)
                sum+=quality[i]*Math.max(0,1-residual(i)/.20f);
            return sum;
        }
        // Fit only to spatially distributed inliers. Enforce the consensus
        // again after refining, including independent support on both axes.
        boolean fit(int reliable){
            double s=0,u=0,v=0,uu=0,uv=0,vv=0,p=0,q=0,up=0,uq=0,vp=0,vq=0;
            int count=0;
            for(int i=0;i<N;i++)if(quality[i]>0){
                float z=residual(i);
                if(z>.16f)continue;
                double t=quality[i]/(1+8*z),l=ux[i],m=uy[i];
                s+=t;u+=t*l;v+=t*m;uu+=t*l*l;uv+=t*l*m;vv+=t*m*m;
                p+=t*px[i];q+=t*py[i];up+=t*l*px[i];uq+=t*l*py[i];vp+=t*m*px[i];vq+=t*m*py[i];
                count++;
            }
            if(count<6||2*count<reliable)return false;
            uu-=u*u/s;uv-=u*v/s;vv-=v*v/s;
            double det=uu*vv-uv*uv;
            if(det<.00010*s*s||u*u>1.5*uu*s||v*v>1.5*vv*s)return false;
            up-=u*p/s;uq-=u*q/s;vp-=v*p/s;vq-=v*q/s;
            a=(float)((up*vv-vp*uv)/det);b=(float)((vp*uu-up*uv)/det);
            c=(float)((uq*vv-vq*uv)/det);d=(float)((vq*uu-uq*uv)/det);
            x=(float)((p-a*u-b*v)/s);y=(float)((q-c*u-d*v)/s);
            return bounded();
        }
        void save(int index){
            dx[index]=x;dy[index]=y;xx[index]=a/w;xy[index]=b/h;yx[index]=c/w;yy[index]=d/h;
        }
    }
    private final Model candidate=new Model(),fit=new Model(),motion=new Model(),winner=new Model(),local=new Model();
    private float consensus(){
        int best=-1,reliable=0;
        float score=0;
        for(int i=0;i<N;i++)if(quality[i]>0){
            reliable++;
            float sum=0;
            for(int j=0;j<N;j++)sum+=quality[j]*Math.max(0,1-distance(j,px[i],py[i])/.20f);
            if(sum>score){score=sum;best=i;}
        }
        if(best<0)return Float.MAX_VALUE;
        float sx=0,sy=0,sw=0,q=0;
        int inliers=0,columns=0,rows=0;
        for(int i=0;i<N;i++)if(quality[i]>0){
            float d=distance(i,px[best],py[best]);
            if(d>.16f)continue;
            float f=quality[i]/(1+22*d);
            sx+=f*px[i];sy+=f*py[i];sw+=f;q+=quality[i];
            inliers++;columns|=1<<(i%NX);rows|=1<<(i/NX);
        }
        boolean shift=inliers>=5&&2*inliers>=reliable&&Integer.bitCount(columns)>=2&&Integer.bitCount(rows)>=2;
        motion.translation(sx/sw,sy/sw);
        float baseline=shift?motion.score():0;
        if(reliable>=6&&baseline<reliable*.92f){
            float top=baseline;
            for(int i=0;i<N;i++)if(quality[i]>0)
                for(int j=i+1;j<N;j++)if(quality[j]>0)
                    for(int k=j+1;k<N;k++)if(quality[k]>0&&candidate.through(i,j,k)){
                        float value=candidate.score();
                        if(value>top){top=value;fit.set(candidate);}
                    }
            // Extra degrees of freedom must materially improve support over
            // translation and win more than a marginal half of the votes.
            if(top>baseline&&fit.fit(reliable)&&fit.fit(reliable)&&fit.score()>baseline+Math.max(1.4f,.25f*baseline)){
                int count=0;float total=0;
                for(int i=0;i<N;i++)if(quality[i]>0&&fit.residual(i)<=.16f){count++;total+=quality[i];}
                if(count>=6&&5*count>=3*reliable){
                    motion.set(fit);
                    return 1-total/count;
                }
            }
        }
        return shift?1-q/inliers:Float.MAX_VALUE;
    }
    private float spread(float[] offsets){
        double x=0,y=0;
        for(int i=0;i<offsets.length;i++)if(valid[i]){
            double angle=offsets[i]*2*Math.PI;
            x+=Math.cos(angle);y+=Math.sin(angle);
        }
        // Circular variance ignores whole-pixel shifts. Measure it again
        // without the most influential pose: one misregistered frame cannot
        // turn an otherwise stationary sequence into a super-resolution shot.
        double longest=0;
        for(int i=0;i<offsets.length;i++)if(valid[i]){
            double angle=offsets[i]*2*Math.PI;
            double cx=x-Math.cos(angle),cy=y-Math.sin(angle);
            longest=Math.max(longest,cx*cx+cy*cy);
        }
        return (float)Math.max(0,1-longest/((used-1)*(used-1)));
    }
    private static boolean compatible(Frame base,Frame f,int index,boolean hdr,int stops){
        double ratio=(base.time*(double)base.iso)/(f.time*(double)f.iso);
        return hdr?Math.abs(ShiftBracket.stops(f.iso/(double)base.iso))<=.161&&
                ShiftBracket.matchesReference(ratio,index,stops):ShiftPlan.compatible(ratio);
    }
    static boolean exposure(Frame base,Frame f,int index,boolean hdr,int stops){
        f.relative=(float)((base.time*(double)base.iso)/(f.time*(double)f.iso));
        return compatible(base,f,index,hdr,stops);
    }
    private boolean register(int index,float cap){
        Frame f=frames[index];
        read(f,source,pitch,cap);
        if(!coarse(index,cap,f.relative))return false;
        float best=Float.MAX_VALUE;
        int first=0;
        for(int j=1;j<selections;j++)if(costs[j]<costs[first])first=j;
        // A repetitive texture can match the wrong period, particularly
        // in a heavily clipped long exposure. Test distinct minima until
        // block-wise refinement finds a high-correlation consensus.
        for(int trial=0;trial<selections;trial++){
            int k=0;
            for(int j=1;j<selections;j++)if(costs[j]<costs[k])k=j;
            if(costs[k]==Float.MAX_VALUE)break;
            for(int j=0;j<selections;j++)if(Math.abs(xs[j]-xs[k])<=1&&Math.abs(ys[j]-ys[k])<=1)
                costs[j]=Float.MAX_VALUE;
            Arrays.fill(px,xs[k]);Arrays.fill(py,ys[k]);
            for(int b=0;b<N;b++)quality[b]=refine(b);
            float loss=consensus();
            if(loss<best){
                winner.set(motion);best=loss;
                if(best<.0008f)break;
            }
        }
        if(best==Float.MAX_VALUE){
            best=localSearch(xs[first],ys[first]);
            if(best==Float.MAX_VALUE){reason[index]="consensus";return false;}
            winner.set(motion);
        }
        winner.save(index);error[index]=best;
        return true;
    }
    // Roll can place the correct match several green pixels away from the
    // global search result. Retry the strongest candidate locally, then use
    // the same subpixel refinement and spatial agreement tests as before.
    private float localSearch(int cx,int cy){
        for(int b=0;b<N;b++){
            int r=b*SIDE*SIDE,s=(b*pitch+radius)*pitch+radius;
            float best=Float.MAX_VALUE;
            for(int j=Math.max(-radius,cy-6);j<=Math.min(radius,cy+6);j++)
                for(int i=Math.max(-radius,cx-6);i<=Math.min(radius,cx+6);i++){
                    int p=s+j*pitch+i;
                    float loss=0;
                    for(int y=2;y<SIDE-2&&loss<best;y+=2)
                        for(int x=2;x<SIDE-2;x+=2)
                            loss+=Math.abs(source[p+y*pitch+x]-ref[r+y*SIDE+x]);
                    if(loss<best){best=loss;px[b]=i;py[b]=j;}
                }
            quality[b]=refine(b);
        }
        return consensus();
    }
    void run(Guard guard)throws IOException{
        estimate(guard);
        verify();
    }
    // A second matcher can supply independently verified local correspondences
    // before applying the same whole-sequence quality checks.
    void estimate(Guard guard)throws IOException{
        Arrays.fill(valid,false);Arrays.fill(error,1);
        used=0;coverage=0;
        Arrays.fill(reason,"pending");
        boolean hdr=frames.length==ShiftBracket.HDR;
        Frame base=frames[reference];
        base.relative=1;
        float previousCap=-1;
        window(near);
        for(int i=0;i<frames.length;i++){
            status="配准 "+(i+1)+" / "+frames.length;
            guard.check();
            Frame f=frames[i];
            if(!exposure(base,f,i,hdr,stops)){reason[i]="exposure";continue;}
            if(i==reference)error[i]=0;
            else{
                // Clip both images at the same scene radiance. At +3 EV the
                // common upper bound falls to only 1/8 of the base exposure.
                float cap=.97f*Math.min(1,f.relative);
                if(cap!=previousCap){read(base,ref,SIDE,cap);previousCap=cap;}
                boolean nearby=register(i,cap);
                if(near<wide&&(!nearby||error[i]>RETRY_LOSS)){
                    // Repeating textures can form a spurious local consensus.
                    // Challenge uncertain local matches against a broader area.
                    float loss=error[i];
                    if(nearby)local.set(winner);
                    window(wide);
                    read(base,ref,SIDE,cap);
                    boolean ok=register(i,cap);
                    window(near);
                    previousCap=-1;
                    if(nearby&&ok&&Math.abs(error[i]-loss)<.015f&&
                            (Math.abs(local.x-dx[i])>1||Math.abs(local.y-dy[i])>1)){
                        reason[i]="ambiguous";continue;
                    }
                    if(nearby&&(!ok||loss<error[i])){
                        local.save(i);error[i]=loss;
                    }else if(!ok)continue;
                }else if(!nearby)continue;
            }
            reason[i]=i==reference?"reference":"accepted";
            valid[i]=true;used++;
        }
    }
    static final class Rejected extends IOException {
        final String advice;
        Rejected(String detail, String advice) {
            super(detail);
            this.advice = advice;
        }
    }
    void verify()throws IOException{
        boolean hdr=frames.length==ShiftBracket.HDR;
        int[] lanes=new int[3];
        used=0;coverage=0;
        for(int i=0;i<frames.length;i++)if(valid[i]){used++;lanes[hdr?i%3:0]++;}
        if(used<Math.max(4,frames.length/4)){
            String[] code={"exposure","texture","search","consensus","local","ambiguous","outlier"};
            String[] label={"曝光异常","细节不足","粗搜无候选","位移证据不足","局部支持不足","位移冲突","孤立位移"};
            StringBuilder message=new StringBuilder("配准 "+used+"/"+frames.length);
            for(int k=0;k<code.length;k++){
                int n=0;
                for(String r:reason)if(code[k].equals(r))n++;
                if(n>0)message.append(" · ").append(label[k]).append(" ").append(n);
            }
            throw new Rejected(message+"。至少需 "+Math.max(4,frames.length/4)+" 张可靠帧",
                    "仅 "+used+"/"+frames.length+" 张可靠，未合成。请对准有纹理的静物，稳住手机再拍");
        }
        if(hdr&&(lanes[0]<2||lanes[1]<2||lanes[2]<2))
            throw new Rejected("HDR 超分缺少可靠的包围曝光帧","包围曝光的可靠帧不足，请减小 EV 范围或换到明亮处");
        coverage=Math.min(spread(dx),spread(dy));
        if(coverage<.16f)throw new Rejected("亚像素位移不足，请手持相机轻微自然移动",
                "画面几乎没有位移，改用自然手持，不必刻意摇晃");
    }
}
