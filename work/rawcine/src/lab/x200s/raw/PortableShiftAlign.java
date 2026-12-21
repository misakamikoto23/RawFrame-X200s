package lab.x200s.raw;

import java.io.IOException;
import java.util.Arrays;
import lab.x200s.raw.PortableHdrMerge.Frame;
import lab.x200s.raw.PortableHdrMerge.Guard;

/** Sparse registration in the green plane. All returned displacements are in
 * sensor pixels: a point at (x,y) in frame 0 lies at (x+dx,y+dy) in the source.
 * Each source is matched directly to frame 0, never by chaining displacements. */
final class PortableShiftAlign {
    private static final int NX=6,NY=5,N=NX*NY,HALF=8,SIDE=2*HALF;
    private final int w,h,g,radius,pitch,stops;
    private final Frame[] frames;
    final float[] dx,dy,error;
    final boolean[] valid;
    int used;
    float coverage;
    String status="准备配准";
    private final float[] px=new float[N],py=new float[N],quality=new float[N];
    private final float[] source,ref=new float[N*SIDE*SIDE];
    private final float[] v=new float[6];
    private final int[] origin=new int[N],samples=new int[12*N];
    private final float[] levels=new float[12*N],weight=new float[12*N];

    PortableShiftAlign(int w,int h,int cfa,Frame[] frames)throws IOException{
        this(w,h,cfa,frames,1);
    }
    PortableShiftAlign(int w,int h,int cfa,Frame[] frames,int stops)throws IOException{
        if(w<32||h<32||((w|h)&1)!=0||(long)w*h>26_000_000L||cfa<0||cfa>3||
                frames==null||!ShiftBracket.valid(frames.length)||stops<1||stops>3)
            throw new IOException("超分配准参数无效");
        this.w=w;this.h=h;this.frames=frames;this.stops=stops;g=cfa^1;
        int n=frames.length;
        dx=new float[n];dy=new float[n];valid=new boolean[n];error=new float[n];
        // One green average per Bayer cell. A full search up to ±64 raw pixels
        // needs under 800 KiB, independent of image resolution and burst length.
        radius=Math.min(32,(Math.min(w,h)/2-SIDE)/4);
        pitch=SIDE+2*radius;
        source=new float[N*pitch*pitch];
        for(int b=0;b<N;b++){
            int x=radius+(w/2-pitch)*(2*(b%NX)+1)/(2*NX);
            int y=radius+(h/2-pitch)*(2*(b/NX)+1)/(2*NY);
            origin[b]=2*(y*w+x);
        }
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

    // Search the entire translation window at Bayer-cell pitch. Dithered
    // probes avoid locking onto the period of a regular sampling grid.
    private boolean coarse(float cap,float relative){
        // In reference exposure units the noise floor of a -3 EV source
        // increases eightfold. Discard probes in either frame's black floor;
        // normalized noise in those regions must not dominate the search.
        float floor=.008f*Math.max(1f,relative);
        int n=0,seed=37;
        for(int b=0;b<N;b++)for(int j=0;j<12;j++){
            seed=1664525*seed+1013904223;
            int x=1+((seed>>>16)%(SIDE-2)),y=1+((seed&65535)%(SIDE-2));
            float r=ref[(b*SIDE+y)*SIDE+x];
            if(r<floor||r>=cap*.99f)continue;
            samples[n]=(b*pitch+radius+y)*pitch+radius+x;
            levels[n]=r;
            weight[n++]=1f/(.06f+r);
        }
        if(n<20)return false;
        float best=Float.MAX_VALUE;
        int bx=0,by=0;
        for(int y=-radius;y<=radius;y++)for(int x=-radius;x<=radius;x++){
            int offset=y*pitch+x;
            float cost=.00004f*n*(Math.abs(x)+Math.abs(y));
            for(int i=0;i<n;i++){
                cost+=Math.min(.32f,Math.abs(source[samples[i]+offset]-levels[i])*weight[i]);
                if(cost>=best)break;
            }
            if(cost<best){best=cost;bx=x;by=y;}
        }
        Arrays.fill(px,bx);Arrays.fill(py,by);
        return best<.20f*n;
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
            if(aa<.000004*n||bb<.000004*n||ab<=0||det<=.003*trace*trace||
                    det<.0000004*n*trace||Math.abs(a-b)>.10*(.04*n+a))return 0;
            float du=(float)((yy*xe-xy*ye)/det),dv=(float)((xx*ye-xy*xe)/det);
            float step=du*du+dv*dv;
            if(!(step<1.6f))return 0;
            if(step<.000025f||iteration==4){
                double corr=ab/Math.sqrt(aa*bb);
                if(step>.01f||corr<.80||ab<.55*Math.max(aa,bb))return 0;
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
    private boolean consensus(int index){
        int best=-1,reliable=0;
        float score=0;
        for(int i=0;i<N;i++)if(quality[i]>0){
            reliable++;
            float sum=0;
            for(int j=0;j<N;j++)sum+=quality[j]*Math.max(0,1-distance(j,px[i],py[i])/.20f);
            if(sum>score){score=sum;best=i;}
        }
        if(best<0)return false;
        float sx=0,sy=0,sw=0,q=0;
        int inliers=0,columns=0,rows=0;
        for(int i=0;i<N;i++)if(quality[i]>0){
            float d=distance(i,px[best],py[best]);
            if(d>.16f)continue;
            float f=quality[i]/(1+22*d);
            sx+=f*px[i];sy+=f*py[i];sw+=f;q+=quality[i];
            inliers++;columns|=1<<(i%NX);rows|=1<<(i/NX);
        }
        if(inliers<5||2*inliers<reliable||Integer.bitCount(columns)<2||Integer.bitCount(rows)<2)return false;
        dx[index]=sx/sw;dy[index]=sy/sw;
        error[index]=1-q/inliers;
        return true;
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
    void run(Guard guard)throws IOException{
        Arrays.fill(valid,false);Arrays.fill(error,1);
        used=0;coverage=0;
        int[] lanes=new int[3];
        boolean hdr=frames.length==ShiftBracket.HDR;
        Frame base=frames[0];
        float previousCap=-1;
        for(int i=0;i<frames.length;i++){
            status="配准 "+(i+1)+" / "+frames.length;
            guard.check();
            Frame f=frames[i];
            if(f==null||f.pixels.limit()!=(long)w*h||i>0&&f.stamp<=frames[i-1].stamp)
                throw new IOException("超分原片尺寸、顺序或时间戳异常");
            double ratio=(base.time*(double)base.iso)/(f.time*(double)f.iso);
            int lane=hdr?i%3:0;
            if(hdr?!ShiftBracket.matchesReference(ratio,i,stops):!ShiftPlan.compatible(ratio))continue;
            f.relative=(float)ratio;
            if(i==0)error[0]=0;
            else{
                // Clip both images at the same scene radiance. At +3 EV the
                // common upper bound falls to only 1/8 of the base exposure.
                float cap=.97f*Math.min(1,f.relative);
                if(cap!=previousCap){read(base,ref,SIDE,cap);previousCap=cap;}
                read(f,source,pitch,cap);
                if(!coarse(cap,f.relative))continue;
                for(int b=0;b<N;b++)quality[b]=refine(b);
                if(!consensus(i))continue;
            }
            valid[i]=true;used++;lanes[lane]++;
        }
        if(used<Math.max(4,frames.length/4))throw new IOException("可配准帧过少，请持稳并选择有纹理的静止场景");
        if(hdr&&(lanes[0]<2||lanes[1]<2||lanes[2]<2))throw new IOException("HDR 超分缺少可靠的包围曝光帧");
        coverage=Math.min(spread(dx),spread(dy));
        if(coverage<.16f)throw new IOException("亚像素位移不足，请手持相机轻微自然移动");
    }
}
