package lab.x200s.duet;

import java.nio.ByteBuffer;

/**
 * Maps main-camera UV to the already center-cropped ultra-wide UV. Both buffers
 * are in GL row order. One instance per stream, called from a single thread.
 */
final class Align {
    private static final int W=384,H=216,X=24,Y=14,N=X*Y,ANCHORS=11*7;
    private final int[] a=new int[W*H],b=new int[W*H];
    private final int[] halfA=new int[W*H/4],halfB=new int[W*H/4];
    private final byte[] input=new byte[W*H*4], grid=new byte[N*4];
    private final int[] patch=new int[49];
    private final float[] ax=new float[ANCHORS],ay=new float[ANCHORS],
            au=new float[ANCHORS],av=new float[ANCHORS],aw=new float[ANCHORS];
    private final float[] u=new float[N],v=new float[N],quality=new float[N],
            prevX=new float[N],prevY=new float[N],prevC=new float[N];
    private float tx,ty,scale,rot,global;
    private int refSum,refEnergy;
    private boolean initialized;
    float meanConfidence;

    Align() {}

    void estimate(ByteBuffer rg,ByteBuffer output) {
        int saved=rg.position();
        rg.position(0);
        rg.get(input);
        rg.position(saved);
        for(int i=0,k=0;i<a.length;i++,k+=4){
            a[i]=input[k]&255;
            b[i]=input[k+1]&255;
        }
        for(int y=0,k=0;y<H;y+=2)for(int x=0;x<W;x+=2,k++){
            int p=y*W+x;
            halfA[k]=(a[p]+a[p+1]+a[p+W]+a[p+W+1]+2)>>2;
            halfB[k]=(b[p]+b[p+1]+b[p+W]+b[p+W+1]+2)>>2;
        }
        fit(anchors());
        for(int j=0,k=0;j<Y;j++)for(int i=0;i<X;i++,k++){
            int x=i*16+8,y=(2*j+1)*H/(2*Y);
            float cx=x-W*.5f,cy=y-H*.5f;
            local(k,x,y,tx+scale*cx-rot*cy,ty+scale*cy+rot*cx);
        }
        smooth();
        output.clear();
        output.put(grid);
        output.flip();
        initialized=true;
    }

    private static float sat(float x){return Math.max(0f,Math.min(1f,x));}
    private static float sq(float x){return x*x;}
    private static int clip(int x,int lo,int hi){return Math.max(lo,Math.min(hi,x));}

    // Zero-mean normalized correlation cancels gain and offset. The 7x7 patch
    // uses every second sample. All integer sums fit in 32 bits for 8-bit Y.
    private void prepare(int[] src,int w,int x,int y){
        int sum=0,sq=0;
        for(int j=0,p=(y-6)*w+x-6,k=0;j<7;j++,p+=w*2){
            for(int q=p;q<=p+12;q+=2){
                int t=src[q];
                patch[k++]=t;
                sum+=t;sq+=t*t;
            }
        }
        refSum=sum;
        refEnergy=49*sq-sum*sum;
    }

    private float score(int[] dst,int w,int x,int y){
        int sum=0,sq=0,dot=0;
        int[] ref=patch;
        for(int j=0,p=(y-6)*w+x-6,k=0;j<7;j++,p+=w*2){
            for(int q=p;q<=p+12;q+=2){
                int t=dst[q];
                sum+=t;sq+=t*t;dot+=ref[k++]*t;
            }
        }
        int energy=49*sq-sum*sum;
        int cov=49*dot-refSum*sum;
        if(energy<2401||cov<=0)return 0;
        return (float)(cov/Math.sqrt((double)refEnergy*energy));
    }

    // Coarse correspondences at half resolution. Keep both the best score and
    // the strongest competing peak so repeated patterns get less influence.
    private int anchors(){
        int n=0;
        for(int y=9;y<=99;y+=15)for(int x=11;x<=181;x+=17){
            prepare(halfA,W/2,x,y);
            if(refEnergy<2401*9)continue;
            float best=0,second=0;
            int bx=0,by=0;
            for(int yy=y-14;yy<=y+14;yy+=2){
                if(yy<6||yy>=H/2-6)continue;
                for(int xx=x-14;xx<=x+14;xx+=2){
                    if(xx<6||xx>=W/2-6)continue;
                    float s=score(halfB,W/2,xx,yy);
                    if(s>best){second=best;best=s;bx=xx;by=yy;}
                    else if(s>second)second=s;
                }
            }
            if(best<.52f)continue;
            int sx=bx,sy=by;
            for(int yy=sy-1;yy<=sy+1;yy++)for(int xx=sx-1;xx<=sx+1;xx++){
                if(xx<6||xx>=W/2-6||yy<6||yy>=H/2-6)continue;
                float s=score(halfB,W/2,xx,yy);
                if(s>best){best=s;bx=xx;by=yy;}
            }
            if(best<.68f)continue;
            ax[n]=2*x+1-W/2; ay[n]=2*y+1-H/2;
            au[n]=2*(bx-x); av[n]=2*(by-y);
            aw[n]=sat((best-.63f)*3f)*(.12f+.88f*sat((best-second)*7f));
            n++;
        }
        return n;
    }

    private float support(int n,float x,float y,float s,float r){
        float total=0;
        for(int k=0;k<n;k++){
            float err=sq(au[k]-x-s*ax[k]+r*ay[k])+sq(av[k]-y-s*ay[k]-r*ax[k]);
            if(err<20)total+=aw[k]*(1-err/20);
        }
        return total;
    }

    // Fit a centered similarity displacement (translation, scale minus one,
    // rotation sine). Deterministic pair hypotheses, then robust least squares.
    private void fit(int n){
        float px=tx,py=ty,s=scale,r=rot;
        float best=support(n,px,py,s,r);
        for(int i=0;i<n;i++)for(int step=1;step<=3;step++){
            int j=(i+step*19)%n;
            float x=ax[j]-ax[i],y=ay[j]-ay[i],d=x*x+y*y;
            if(d<3600)continue;
            float xu=au[j]-au[i],yv=av[j]-av[i];
            float ss=(xu*x+yv*y)/d,rr=(yv*x-xu*y)/d;
            if(Math.abs(ss)>.16f||Math.abs(rr)>.1f)continue;
            float xx=au[i]-ss*ax[i]+rr*ay[i],yy=av[i]-rr*ax[i]-ss*ay[i];
            float weight=support(n,xx,yy,ss,rr);
            if(weight>best){best=weight;px=xx;py=yy;s=ss;r=rr;}
        }
        global=sat((best-.6f)/7f);
        if(best<1.2f)return;
        for(int pass=0;pass<3;pass++){
            float z=0,mx=0,my=0,mu=0,mv=0,rad=0,numS=0,numR=0;
            for(int i=0;i<n;i++){
                float x=ax[i],y=ay[i],du=au[i],dv=av[i];
                float err=sq(du-px-s*x+r*y)+sq(dv-py-r*x-s*y);
                float w=aw[i]*sq(Math.max(0,1-err/(pass==0?49:25)));
                z+=w;mx+=w*x;my+=w*y;mu+=w*du;mv+=w*dv;
                rad+=w*(x*x+y*y);numS+=w*(x*du+y*dv);numR+=w*(x*dv-y*du);
            }
            if(z<1)break;
            float d=rad-(mx*mx+my*my)/z;
            if(d>z*1200){
                float ss=(numS-(mx*mu+my*mv)/z)/d,rr=(numR-(mx*mv-my*mu)/z)/d;
                if(Math.abs(ss)<.16f&&Math.abs(rr)<.1f){s=ss;r=rr;}
            }
            px=(mu-s*mx+r*my)/z;py=(mv-r*mx-s*my)/z;
        }
        float alpha=!initialized||sq(px-tx)+sq(py-ty)>4?1f:.65f;
        tx+=(px-tx)*alpha;ty+=(py-ty)*alpha;
        scale+=(s-scale)*alpha;rot+=(r-rot)*alpha;
    }

    private static float peak(float left,float mid,float right){
        float d=2*mid-left-right;
        return d<.005f?0:Math.max(-.5f,Math.min(.5f,.5f*(right-left)/d));
    }

    private void local(int k,int x,int y,float gx,float gy){
        u[k]=v[k]=quality[k]=0;
        int cx=Math.round(x+gx),cy=Math.round(y+gy);
        if(cx<1||cx>=W-1||cy<1||cy>=H-1)return;
        prepare(a,W,x,y);
        if(refEnergy<2401*2)return;
        float best=-1,second=-1;
        int bx=0,by=0;
        for(int yy=cy-6;yy<=cy+6;yy+=2){
            if(yy<7||yy>=H-7)continue;
            for(int xx=cx-6;xx<=cx+6;xx+=2){
                if(xx<7||xx>=W-7)continue;
                float s=score(b,W,xx,yy)-.0015f*(sq(xx-cx)+sq(yy-cy));
                if(s>best){second=best;best=s;bx=xx;by=yy;}
                else if(s>second)second=s;
            }
        }
        if(best<.28f)return;
        int sx=bx,sy=by;
        for(int yy=sy-1;yy<=sy+1;yy++)for(int xx=sx-1;xx<=sx+1;xx++){
            if(xx<7||xx>=W-7||yy<7||yy>=H-7)continue;
            float s=score(b,W,xx,yy)-.0015f*(sq(xx-cx)+sq(yy-cy));
            if(s>best){best=s;bx=xx;by=yy;}
        }
        float mid=score(b,W,bx,by);
        if(mid<.5f)return;
        float dx=bx-x+peak(score(b,W,bx-1,by),mid,score(b,W,bx+1,by));
        float dy=by-y+peak(score(b,W,bx,by-1),mid,score(b,W,bx,by+1));
        u[k]=dx-gx;v[k]=dy-gy;
        float tex=sat((refEnergy-2401f*2)/(2401f*34));
        quality[k]=sat((mid-.50f)*2.45f)*(.38f+.62f*sat((best-second)*9f))*(.38f+.62f*tex);
    }

    private void smooth(){
        float mean=0;
        for(int j=0,k=0;j<Y;j++)for(int i=0;i<X;i++,k++){
            float x=i*16+8-W*.5f,y=(j+.5f)*H/Y-H*.5f;
            float gx=tx+scale*x-rot*y,gy=ty+rot*x+scale*y;
            float q=quality[k],sx=0,sy=0,total=.15f,near=0,agree=0;
            for(int yy=Math.max(0,j-1);yy<=Math.min(Y-1,j+1);yy++)
                for(int xx=Math.max(0,i-1);xx<=Math.min(X-1,i+1);xx++){
                    int n=yy*X+xx;
                    if(n==k)continue;
                    float d=sq(u[n]-u[k])+sq(v[n]-v[k]);
                    float weight=quality[n]/(1+.24f*d*q);
                    sx+=weight*u[n];sy+=weight*v[n];total+=weight;
                    near+=quality[n];agree+=quality[n]/(1+.24f*d);
                }
            float isolated=sat((sq(u[k]-sx/total)+sq(v[k]-sy/total)-2)/15);
            float own=3*q*(1-isolated*(1-q));
            float dx=gx+(sx+own*u[k])/(total+own);
            float dy=gy+(sy+own*v[k])/(total+own);
            float c=sat((.30f*global+.65f*q+.14f*sat(agree*.5f))*
                    (1-.65f*isolated)*(.6f+.4f*sat(near+q)));
            if(initialized){
                float h=.38f*prevC[k]/(1+.6f*(sq(dx-prevX[k])+sq(dy-prevY[k])));
                dx+=h*(prevX[k]-dx);dy+=h*(prevY[k]-dy);
                c+=.22f*(prevC[k]-c);
            }
            if(Math.abs(dx)>31||Math.abs(dy)>31||x+dx<=-W*.5f||x+dx>=W*.5f
                    ||y+dy<=-H*.5f||y+dy>=H*.5f)c=0;
            prevX[k]=dx;prevY[k]=dy;prevC[k]=c;
            grid[k*4]=(byte)clip(128+Math.round(4*dx),4,252);
            grid[k*4+1]=(byte)clip(128+Math.round(4*dy),4,252);
            grid[k*4+2]=(byte)Math.round(255*c);
            grid[k*4+3]=(byte)255;
            mean+=c;
        }
        meanConfidence=mean/N;
    }
}
