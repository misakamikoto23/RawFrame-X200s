package lab.x200s.probe;

import android.os.SystemClock;
import java.nio.*;
import java.util.*;
import org.json.*;
import static android.opengl.GLES30.*;

/**
 * S-Log3 benchmark, Sony technical summary pp. 5-7.
 * Values in shader are FULL 10-bit code units, not 0-1 legal-range RGB.
 * Matrix rows are transformed on CPU once per camera frame. Per-photosite
 * denominators are folded into the four gains, leaving the GLSL hot path simple.
 */
final class SLog3 {
    static final String SHADER="#version 300 es\nprecision highp float;precision highp int;precision highp usampler2D;\n"+
        "uniform usampler2D luma;uniform vec4 blacks,gains;uniform mat3 ccm;uniform ivec2 red,delta;out vec4 c;"+
        "float site(ivec2 p){int i=(p.x&1)+2*(p.y&1);return (float(texelFetch(luma,p,0).r)-blacks[i])*gains[i];}"+
        "vec3 code(vec3 lin){vec3 toe=95.+lin*(76.2102946929/.01125);"+
        "vec3 logPart=420.+78.71934386613108*log2((max(lin,.01125)+.01)/.19);"+
        "return clamp(mix(toe,logPart,greaterThanEqual(lin,vec3(.01125))),0.,1023.);}"+
        "vec3 at(ivec2 pix){ivec2 p=pix+delta,phase=(p+red)&ivec2(1),x=ivec2(1,0),y=ivec2(0,1);"+
        "float v=site(p),h=(site(p-x)+site(p+x))*.5,t=(site(p-y)+site(p+y))*.5;vec3 rgb;"+
        "if(phase.x==phase.y){float d=(site(p-x-y)+site(p+x-y)+site(p-x+y)+site(p+x+y))*.25;"+
        "rgb=phase.x==0?vec3(v,(h+t)*.5,d):vec3(d,(h+t)*.5,v);}else rgb=phase.y==0?vec3(h,v,t):vec3(t,v,h);"+
        "return code(ccm*rgb);}"+
        "float grey(vec3 rgb){return dot(rgb,vec3(.2126,.7152,.0722));}"+
        "vec4 packPair(vec2 q){uvec2 a=uvec2(clamp(floor(q+.5),0.,1023.))<<6u;return vec4(a.x&255u,a.x>>8u,a.y&255u,a.y>>8u)/255.;}"+
        "void main(){ivec2 p=ivec2(gl_FragCoord.xy);p.x*=2;ivec2 r=ivec2(1,0),b=ivec2(0,1);"+
        "if(p.y<2160){c=packPair(vec2(grey(at(p)),grey(at(p+r))));return;}"+
        "p.y=(p.y-2160)*2;vec3 v=(at(p)+at(p+r)+at(p+b)+at(p+r+b))*.25;"+
        "float y=grey(v);c=packPair(512.+vec2((v.b-y)/1.8556,(v.r-y)/1.5748));}";

    // Row-major inverse(XYZ_from_SGamut3.Cine) x XYZ_from_linear_sRGB, D65.
    static final double[] CINE={
        .6456794776,.2591145470,.0952059754,
        .0875299915,.7596995626,.1527704459,
        .0369574199,.1292809048,.8337616753};
    private static final float[] ONE={1,0,0,0,1,0,0,0,1};
    private final float[] gainScaled=new float[4], combined=new float[9];
    private int program;
    private int uniform(String name){return glGetUniformLocation(program,name);}
    void uniforms(float[] black,float white,float[] gains,float[] col){
        for(int i=0;i<4;i++){
            if(!(white>black[i]&&gains[i]>0))throw new IllegalArgumentException("RAW 标定无效");
            gainScaled[i]=gains[i]/(white-black[i]);
        }
        for(int c=0;c<3;c++)for(int r=0;r<3;r++){
            double q=0;for(int k=0;k<3;k++)q+=CINE[3*r+k]*col[c*3+k];
            combined[3*c+r]=(float)q;
        }
        glUniform4fv(uniform("blacks"),1,black,0);glUniform4fv(uniform("gains"),1,gainScaled,0);
        glUniformMatrix3fv(uniform("ccm"),1,false,combined,0);
    }
    // Independent double precision reference, scene-linear reflection -> signal.
    static double cv(double x){
        double y=x<.01125?95+x*(171.2102946929-95)/.01125:420+261.5*Math.log10((x+.01)/.19);
        return Math.min(1023,Math.max(0,y));
    }
    static int rounded(double v){return (int)Math.min(1023,Math.max(0,Math.round(v)));}
    private static void check(String step){
        int err=glGetError();if(err!=0)throw new IllegalStateException(step+" GL "+Integer.toHexString(err));
    }
    private static int word(ByteBuffer data,int i){return (data.getShort(2*i)&65535);}
    // Probe the actual demosaic + matrix + log + P010 pipeline. Sample the
    // centre of each flat RGGB patch to avoid spatial interpolation at edges.
    private JSONObject chart(boolean anchors)throws Exception{
        int[][] patches={{0,0,0},{18,18,18},{288,288,288},{1440,1440,1440},
            {1600,1600,1600},{3200,3200,3200},{6400,6400,6400},{12800,12800,12800},
            {25600,25600,25600},{51200,51200,51200},{-8,-8,-8},{2,2,2},
            {1600,0,0},{0,1600,0},{0,0,1600},{128,384,1248}};
        int count=anchors?patches.length:1024,cols=anchors?count:256;
        int w=cols*8,h=(count/cols)*8,texWidth=w+4,texHeight=h+4;
        int offset=64,span=anchors?1600:959;
        ByteBuffer b=ByteBuffer.allocateDirect(texWidth*texHeight*2).order(ByteOrder.nativeOrder());
        for(int y=0;y<texHeight;y++)for(int x=0;x<texWidth;x++){
            int ix=Math.min(w-1,Math.max(0,x-2)),iy=Math.min(h-1,Math.max(0,y-2));
            int cell=(iy/8)*cols+ix/8;
            int channel=(x&1)+(y&1);
            b.putShort((short)(anchors?offset+patches[cell][channel]:cell));
        }
        b.flip();glActiveTexture(GL_TEXTURE0);
        glTexImage2D(GL_TEXTURE_2D,0,GL_R16UI,texWidth,texHeight,0,GL_RED_INTEGER,GL_UNSIGNED_SHORT,b);
        glUniform2i(uniform("red"),0,0);glUniform2i(uniform("delta"),2,2);
        uniforms(new float[]{offset,offset,offset,offset},span+offset,new float[]{1,1,1,1},ONE);
        ByteBuffer yCodes=ByteBuffer.allocateDirect(w*h*2).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer uvCodes=ByteBuffer.allocateDirect(w*h).order(ByteOrder.LITTLE_ENDIAN);
        glViewport(0,0,w/2,h);glDrawArrays(GL_TRIANGLES,0,3);glReadPixels(0,0,w/2,h,GL_RGBA,GL_UNSIGNED_BYTE,yCodes);
        glViewport(0,2160,w/2,h/2);glDrawArrays(GL_TRIANGLES,0,3);glReadPixels(0,2160,w/2,h/2,GL_RGBA,GL_UNSIGNED_BYTE,uvCodes);
        check("S-Log3 chart");
        int worst=0,bad=0,down=0,prev=-1;double worstContinuous=0;
        JSONArray points=new JSONArray();
        for(int i=0;i<count;i++){
            double[] rgb=new double[3];
            for(int r=0;r<3;r++){
                double lin=0;
                for(int k=0;k<3;k++)lin+=CINE[3*r+k]*(anchors?patches[i][k]:i-offset)/span;
                rgb[r]=cv(lin);
            }
            double gray=.2126*rgb[0]+.7152*rgb[1]+.0722*rgb[2];
            double[] ref={gray,512+(rgb[2]-gray)/1.8556,512+(rgb[0]-gray)/1.5748};
            int x=(i%cols)*8+4,y=(i/cols)*8+4;
            int[] actual={word(yCodes,y*w+x),word(uvCodes,(y/2)*w+x),word(uvCodes,(y/2)*w+x+1)};
            for(int ch=0;ch<3;ch++){
                if((actual[ch]&63)!=0)bad++;
                actual[ch]>>=6;
                worst=Math.max(worst,Math.abs(rounded(ref[ch])-actual[ch]));
                worstContinuous=Math.max(worstContinuous,Math.abs(Math.max(0,Math.min(1023,ref[ch]))-actual[ch]));
            }
            if(!anchors&&prev>actual[0])down++;prev=actual[0];
            if(anchors)points.put(new JSONObject().put("linearRGB",new JSONArray(new double[]{
                patches[i][0]/(double)span,patches[i][1]/(double)span,patches[i][2]/(double)span}))
                .put("expectedYUV",new JSONArray(new int[]{rounded(ref[0]),rounded(ref[1]),rounded(ref[2])}))
                .put("gpuYUV",new JSONArray(actual)));
        }
        JSONObject ret=new JSONObject().put("samples",count).put("maxRoundedErrorCodes",worst)
            .put("maxErrorIn10BitCodes",worstContinuous).put("invalidPadding",bad)
            .put("reversals",down).put("pass",worst<=1&&worstContinuous<1&&bad==0&&down==0);
        if(anchors)ret.put("points",points);
        return ret;
    }
    void init(int program,JSONObject stats)throws Exception{
        this.program=program;
        stats.put("curve","Sony S-Log3 full 10-bit code values, Technical Summary p.6")
            .put("linearInput","RAW black correction, bilinear demosaic and WB, camera CCM to linear sRGB, S-Gamut3.Cine D65")
            .put("inputScale",1).put("sceneCalibrated",false)
            .put("linearSrgbToSGamut3CineRowMajor",new JSONArray(CINE))
            .put("yuvTransport","BT.709 matrix full-range 10-bit P010; manual interpretation of S-Gamut3.Cine and S-Log3")
            .put("ramp",chart(false)).put("anchors",chart(true));
        String ext=glGetString(GL_EXTENSIONS);
        timerAvailable=ext!=null&&Arrays.asList(ext.split(" ")).contains("GL_EXT_disjoint_timer_query");
        if(timerAvailable){
            glGenQueries(1,query,0);
            timerAvailable=glGetError()==GL_NO_ERROR&&query[0]!=0;
        }
        stats.put("timerQueryAvailable",timerAvailable);
    }

    static final class Samples {
        final ArrayList<Long> ns=new ArrayList<>();
        void add(long elapsed){ns.add(elapsed);}
        JSONObject report()throws Exception{
            JSONObject out=new JSONObject().put("count",ns.size());if(ns.isEmpty())return out;
            long sum=0;for(long n:ns)sum+=n;
            int n=ns.size(),slow=0;long a=0,b=0;
            for(int i=0;i<n;i++){
                long t=ns.get(i);if(t>33333333L)slow++;
                if(i<n/3)a+=t;if(i>=n-n/3)b+=t;
            }
            if(n>=3)out.put("firstThirdMeanMs",a/1e6/(n/3)).put("lastThirdMeanMs",b/1e6/(n/3));
            ArrayList<Long> sorted=new ArrayList<>(ns);Collections.sort(sorted);
            return out.put("meanMs",sum/1e6/n).put("p50Ms",sorted.get((n-1)/2)/1e6)
                .put("p95Ms",sorted.get((int)Math.ceil(.95*n)-1)/1e6)
                .put("p99Ms",sorted.get((int)Math.ceil(.99*n)-1)/1e6)
                .put("maxMs",sorted.get(n-1)/1e6).put("over33ms",slow);
        }
    }
    private static final int ELAPSED=0x88BF,DISJOINT=0x8FBB;
    private final int[] query={0},answer={0};
    private boolean timerAvailable,running;
    private int disjoint;
    private final Samples elapsedGpu=new Samples(),upload=new Samples(),read=new Samples(),acquire=new Samples();
    private long t0,t1,t2,t3;
    static long now(){return SystemClock.elapsedRealtimeNanos();}
    void start(){t0=now();}
    void begin(){
        t1=now();upload.add(t1-t0);
        if(!timerAvailable)return;
        glBeginQuery(ELAPSED,query[0]);running=glGetError()==GL_NO_ERROR;
        if(!running)timerAvailable=false;
    }
    void afterDraw(){
        if(running){glEndQuery(ELAPSED);if(glGetError()!=GL_NO_ERROR){running=false;timerAvailable=false;}}
        t2=now();
    }
    void beforeRead(){t3=now();acquire.add(t3-t2);}
    void afterRead(){
        long t4=now();read.add(t4-t3);
        if(!running)return;
        running=false;glGetIntegerv(DISJOINT,answer,0);
        if(glGetError()!=GL_NO_ERROR){timerAvailable=false;return;}
        if(answer[0]!=0){disjoint++;return;}
        glGetQueryObjectuiv(query[0],GL_QUERY_RESULT,answer,0);
        if(glGetError()!=GL_NO_ERROR){timerAvailable=false;return;}
        long nanos=answer[0]&0xffffffffL;
        if(nanos>0&&nanos<1_000_000_000L)elapsedGpu.add(nanos);
    }
    void finish(JSONObject stats)throws Exception{
        stats.put("gpuDrawTimer",elapsedGpu.report()).put("timerDisjoint",disjoint)
            .put("timerQueryEnabled",timerAvailable).put("uploadWall",upload.report())
            .put("codecAcquireWall",acquire.report()).put("readbackWall",read.report());
    }
}
