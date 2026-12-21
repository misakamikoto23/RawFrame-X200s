package lab.x200s.raw;

import android.os.SystemClock;
import org.json.JSONArray;
import org.json.JSONObject;
import static android.opengl.GLES30.*;

/** X200s Bayer sensor to selected wide gamut and 10-bit Log code units.
 * The camera CCM approximates the sensor-to-linear-sRGB transform. */
final class SLog3 {
    final LogProfile profile;
    SLog3(LogProfile profile){
        if(profile==null||profile.matrix==null||profile.matrix.length!=9)
            throw new IllegalArgumentException("缺少 Log 色域矩阵");
        this.profile=profile;
    }
    // Each transfer function accepts scene-linear data in the target gamut.
    // Avoid log(negative) even on the non-selected side of a vector mix.
    // Sony S-Gamut3.Cine/S-Log3 technical summary, pp. 5–7.
    private static final String SONY3=
        "vec3 toe=95.+v*(76.2102946929/.01125);"+
        "vec3 logPart=420.+78.71934386613108*log2((max(v,.01125)+.01)/.19);"+
        "return clamp(mix(toe,logPart,greaterThanEqual(v,vec3(.01125))),0.,1023.);}";
    // S-Log2 reflection scaling, negative slope per Colour 0.4.7.
    // Convert once from the signal to the native 10-bit code, never twice.
    private static final String SONY2=
        "vec3 x=v*(155./219./.9);"+
        "vec3 toe=x*5.+.030001222851889303;"+
        "vec3 logPart=.432699*.3010299956639812*log2(max(x,0.)+.037584)+.646596;"+
        "return clamp(64.+876.*mix(toe,logPart,greaterThanEqual(x,vec3(0.))),0.,1023.);}";
    // Panasonic V-Log/V-Gamut reference manual, section 3.1.
    private static final String PANASONIC=
        "vec3 toe=5.6*v+.125;"+
        "vec3 logPart=.241514*.3010299956639812*log2(max(v,.01)+.00873)+.598206;"+
        "return clamp(1023.*mix(toe,logPart,greaterThanEqual(v,vec3(.01))),0.,1023.);}";
    // ARRI ALEXA Log C: SUP 3.x, linear scene exposure, EI 800.
    private static final String ALEXA3=
        "vec3 toe=5.367655*v+.092809;"+
        "vec3 logPart=.247190*.3010299956639812*log2(5.555556*max(v,.010591)+.052272)+.385537;"+
        "return clamp(1023.*mix(toe,logPart,greaterThan(v,vec3(.010591))),0.,1023.);}";
    // RF-Log v1. Code 64 is optical black. 120 codes per stop asymptotically,
    // with a 0.03 offset to reduce the slope near the 10-bit sensor noise floor.
    private static final String RF1=
        "vec3 x=max(v,vec3(0.));"+
        "return clamp(64.+120.*log2(1.+x/.03)+5770.780163555854*min(v,vec3(0.)),0.,1023.);}";
    String curve(){
        switch(profile){
            case RFLOG:return RF1;
            case SLOG3:return SONY3;
            case SLOG2:return SONY2;
            case VLOG:return PANASONIC;
            case LOGC3:return ALEXA3;
            default:throw new IllegalArgumentException("未知 Log 曲线");
        }
    }
    // Each texel holds four consecutive unmodified R16 values. A single set
    // of four-wide gathers serves both adjacent Y samples, or all four RGB
    // samples in a CbCr pair. Each R/B/G site has its own black and gain.
    // Camera2's CFA number is the location of R within a physical 2x2 block.
    // Flip the local neighborhood, then return luma to physical pixel order.
    // This aligns CFA phases without moving the crop or mirroring the frame.
    private String common(boolean flipX,boolean flipY){
        String row=flipX?"row4(p).wzyx":"row4(p)";
        return
        "#version 300 es\nprecision highp float;precision highp int;precision highp usampler2D;\n"+
        "uniform usampler2D raw4;uniform vec4 black,gain;uniform mat3 color;uniform ivec2 origin;out vec4 c;"+
        // (1/R gain, Gr gain, Gb gain, 1/B gain) in canonical Bayer order.
        "uniform vec4 head;"+
        "vec4 row4(ivec2 p){"+
        "ivec2 t=ivec2((p.x-1)>>2,p.y);vec4 a=vec4(texelFetch(raw4,t,0)),b=vec4(texelFetch(raw4,t+ivec2(1,0),0));"+
        "return (p.x&2)==0?vec4(a.w,b.xyz):vec4(a.yzw,b.x);}"+
        // RGGB-normalized neighborhood: GRGR on the R row and BGBG on the B row.
        "vec4 gr(ivec2 p){return ("+row+"-black.yxyx)*gain.yxyx;}"+
        "vec4 bg(ivec2 p){return ("+row+"-black.wzwz)*gain.wzwz;}"+
        // Undo only the gain for the saturation decision. A genuine bright
        // coloured object may have one channel at white; leave it alone when
        // the surviving colours are too weak or disagree. For a bright neutral
        // ramp, follow the last channel that is still changing. All-clipped
        // areas get a neutral plateau, never invented texture.
        "vec3 protect(vec3 rgb,float greenHead){"+
        "vec2 rb=rgb.rb*head.xw;"+
        "if(max(rb.x,rb.y)<.965 && rgb.g<.965*greenHead)return rgb;"+
        "vec3 sensor=vec3(rb.x,rgb.g/greenHead,rb.y);"+
        "vec3 hit=smoothstep(vec3(.965),vec3(.999),sensor);"+
        "float peak=max(max(rgb.r,rgb.g),rgb.b);"+
        "vec3 near=mix(smoothstep(vec3(.58),vec3(.90),rgb/max(peak,.0001)),vec3(1.),hit);"+
        "float trust=min(near.r,min(near.g,near.b));"+
        "return mix(rgb,vec3(peak),hit*trust);}"+
        "vec3 code(vec3 rgb,float greenHead){vec3 v=color*protect(rgb,greenHead);"+curve()+
        (profile==LogProfile.RFLOG?
            "float luma(vec3 v){return dot(v,vec3(.2627,.6780,.0593));}":
            "float luma(vec3 v){return dot(v,vec3(.2126,.7152,.0722));}")+
        // RGBA8 is used only as four bytes of transport for two little-endian P010 words.
        "vec4 words(vec2 q){uvec2 a=uvec2(clamp(floor(q+.5),0.,1023.))<<6u;"+
        "return vec4(a.x&255u,a.x>>8u,a.y&255u,a.y>>8u)/255.;}"+
        (profile==LogProfile.RFLOG?
            "vec4 uv(vec3 v){float y=luma(v);return words(512.+vec2((v.b-y)/1.8814,(v.r-y)/1.4746));}":
            "vec4 uv(vec3 v){float y=luma(v);return words(512.+vec2((v.b-y)/1.8556,(v.r-y)/1.5748));}")+
        "const ivec2 R=ivec2(1,0),D=ivec2(0,"+(flipY?"-1":"1")+");";
    }

    String shader(boolean idle,int cfa){
        boolean flipX=(cfa&1)!=0,flipY=(cfa&2)!=0;
        return common(flipX,flipY)+(idle?preview(flipY):record(flipX,flipY));
    }

    // Directional green, then green-guided, bounded R/B interpolation. The
    // original measured component is retained. Every estimate is a convex
    // combination, with a noise floor to avoid following tiny fluctuations.
    // Uses precisely the same 3x4 neighbourhood and fetches as the old path.
    // One fragment outputs two Ys, or one UV pair averaged in log RGB.
    private static String record(boolean flipX,boolean flipY){
        String pair=flipX?".yx":"";
        return
        "vec2 greenAt(vec4 g){"+
        "float h=abs(g.x-g.y),v=abs(g.z-g.w);"+
        "float t=.5+.48*(h-v)/(h+v+.018);"+
        "return vec2(.5*mix(g.x+g.y,g.z+g.w,t),t);}"+
        "float weight(vec2 guide,float g){vec2 e=abs(guide-g);"+
        "return .5+.44*(e.x-e.y)/(e.x+e.y+.018+.02*max(0.,g));}"+
        "float diag(vec4 rb,vec4 guide,float g){"+
        "vec2 q=mix(rb.xz,rb.yw,weight(guide.xy,g));"+
        "return mix(q.x,q.y,weight(guide.zw,g));}"+
        "vec3 pxR(vec4 a,vec4 b,vec4 d){"+
        "vec4 f=vec4(b.xz,a.y,d.y);vec2 g=greenAt(f);"+
        "return code(vec3(b.y,g.x,diag(vec4(a.xz,d.xz),f,g.x)),mix(head.y,head.z,g.y));}"+
        "vec3 pxG0(vec4 a,vec4 b,vec4 d){"+
        "float x=weight((a.yw+d.yw)*.5,b.z),y=weight(vec2(a.y+a.w,d.y+d.w)*.5,b.z);"+
        "return code(vec3(mix(b.y,b.w,x),b.z,mix(a.z,d.z,y)),head.y);}"+
        "vec3 pxG1(vec4 a,vec4 b,vec4 d){"+
        "float x=weight((a.xz+d.xz)*.5,b.y),y=weight(vec2(a.x+a.z,d.x+d.z)*.5,b.y);"+
        "return code(vec3(mix(a.y,d.y,y),b.y,mix(b.x,b.z,x)),head.z);}"+
        "vec3 pxB(vec4 a,vec4 b,vec4 d){"+
        "vec4 f=vec4(b.yw,a.z,d.z);vec2 g=greenAt(f);"+
        "return code(vec3(diag(vec4(a.yw,d.yw),f,g.x),g.x,b.z),mix(head.z,head.y,g.y));}"+
        "void main(){ivec2 pos=ivec2(gl_FragCoord.xy);pos.x*=2;"+
        "if(pos.y<2160){ivec2 p=pos+origin;"+
        "if((pos.y&1)=="+(flipY?"1":"0")+"){vec4 a=bg(p-D),b=gr(p),d=bg(p+D);c=words(vec2(luma(pxR(a,b,d)),luma(pxG0(a,b,d)))"+pair+");}"+
        "else{vec4 a=gr(p-D),b=bg(p),d=gr(p+D);c=words(vec2(luma(pxG1(a,b,d)),luma(pxB(a,b,d)))"+pair+");}return;}"+
        "ivec2 p=ivec2(pos.x,2*(pos.y-2160)"+(flipY?"+1":"")+")+origin;"+
        "vec4 a=bg(p-D),b=gr(p),d=bg(p+D),e=gr(p+2*D);"+
        "c=uv((pxR(a,b,d)+pxG0(a,b,d)+pxG1(b,d,e)+pxB(b,d,e))*.25);}";
    }

    // Idle 640x360 covers exactly the same sensor crop. The central 4x4 of
    // each 6x6 footprint is binned per color before the matrix and curve.
    private static String preview(boolean flipY){
        return
        "vec3 sampleAt(ivec2 pos){ivec2 p=origin+pos*6+"+(flipY?"ivec2(2,3)":"ivec2(2)")+";"+
        "vec4 a=bg(p-D)+bg(p+D),b=gr(p)+gr(p+2*D);"+
        "return code(vec3((b.y+b.w)*.25,(b.x+b.z+a.y+a.w)*.125,(a.x+a.z)*.25),.5*(head.y+head.z));}"+
        "void main(){ivec2 p=ivec2(gl_FragCoord.xy);p.x*=2;"+
        "if(p.y<360){c=words(vec2(luma(sampleAt(p)),luma(sampleAt(p+R))));return;}"+
        // Output UV always samples the following preview row, even when
        // the Bayer gather above walks sensor rows upwards.
        "p.y=2*(p.y-360);c=uv((sampleAt(p)+sampleAt(p+R)+sampleAt(p"+(flipY?"-D":"+D")+
        ")+sampleAt(p+R"+(flipY?"-D":"+D")+"))*.25);}";
    }

    static final double[] CINE={
        .6456794776,.2591145470,.0952059754,
        .0875299915,.7596995626,.1527704459,
        .0369574199,.1292809048,.8337616753};
    private final float[] scaled=new float[4],combined=new float[9];
    private int blackLoc,gainLoc,matrixLoc,originLoc,headLoc;
    void init(int program,JSONObject stats)throws Exception{
        blackLoc=glGetUniformLocation(program,"black");
        gainLoc=glGetUniformLocation(program,"gain");
        matrixLoc=glGetUniformLocation(program,"color");
        originLoc=glGetUniformLocation(program,"origin");
        headLoc=glGetUniformLocation(program,"head");
        glUniform1i(glGetUniformLocation(program,"raw4"),0);
        if(headLoc<0||Math.min(Math.min(blackLoc,gainLoc),Math.min(matrixLoc,originLoc))<0)
            throw new IllegalStateException("Log GLSL parameters");
        int[] references;
        switch(profile){
            case RFLOG: references=new int[]{64,401,659};stats.put("rfLogVersion",1);break;
            case SLOG3: references=new int[]{95,420,598};
                stats.put("linearSrgbToSGamut3CineRowMajor",new JSONArray(profile.matrix));break;
            case SLOG2: references=new int[]{90,347,582};break;
            case VLOG: references=new int[]{128,433,602};break;
            case LOGC3: references=new int[]{95,400,572};
                stats.put("logCVersion","SUP 3.x").put("logCEI",800).put("logCMethod","linear scene exposure");break;
            default:throw new IllegalArgumentException("未知 Log 曲线");
        }
        stats.put("curve",profile.label).put("profile",profile.name()).put("gamut",profile.gamut).put("inputScale",1)
            .put("referenceCodes0_18_90",new JSONArray(references))
            .put("linearSrgbToTargetRowMajor",new JSONArray(profile.matrix))
            .put("yuvTransport",(profile==LogProfile.RFLOG?"BT.2020 NCL":"BT.709")+" matrix full range, manual "+profile.gamut+" / "+profile.label)
            .put("highlightMethod","conditional neutral reconstruction in linear sensor RGB")
            .put("clipTransition",new JSONArray(new double[]{.965,.999}))
            .put("sceneCalibrated",false);
    }
    void origin(int x,int y){glUniform2i(originLoc,x,y);}
    private final float[] alignedBlack=new float[4];
    void uniforms(float[] black,float white,float[] gains,float[] col,int cfa,float inputScale){
        for(int i=0;i<4;i++){
            if(!(white>black[i]&&gains[i]>0))throw new IllegalArgumentException("RAW 标定无效");
            // Pair-local flips move physical sample i into canonical site i XOR cfa.
            alignedBlack[i^cfa]=black[i];
            scaled[i^cfa]=gains[i]/(white-black[i]);
        }
        // color * protect(...) is the single input to every Log curve.
        // Keep the sensor saturation decision independent of gray-card EV.
        RawColor.linearTransform(profile.matrix,col,inputScale,combined);
        glUniform4fv(blackLoc,1,alignedBlack,0);
        glUniform4fv(gainLoc,1,scaled,0);
        glUniform4f(headLoc,1f/gains[cfa],gains[cfa^1],gains[cfa^2],1f/gains[cfa^3]);
        glUniformMatrix3fv(matrixLoc,1,false,combined,0);
    }
    static long now(){return SystemClock.elapsedRealtimeNanos();}
    /** Capped histogram for long recordings. 10 us resolution in the visible range. */
    static final class Samples {
        private final int[] histogram=new int[12001];
        private long sum,max;
        private int count,over;
        void add(long ns){
            count++;sum+=ns;max=Math.max(max,ns);if(ns>33333333L)over++;
            histogram[(int)Math.min(histogram.length-1,Math.max(0,(ns+5000)/10000))]++;
        }
        private double pct(double fraction){
            int threshold=(int)Math.ceil(count*fraction),n=0;
            for(int i=0;i<histogram.length;i++)if((n+=histogram[i])>=threshold)return i*.01;
            return 0;
        }
        JSONObject report()throws Exception{
            JSONObject o=new JSONObject().put("count",count);
            if(count>0)o.put("meanMs",sum/1e6/count).put("maxMs",max/1e6)
                .put("p50Ms",pct(.5)).put("p95Ms",pct(.95)).put("p99Ms",pct(.99))
                .put("over33ms",over).put("histogramCeilingMs",120);
            return o;
        }
    }
}
