package lab.x200s.raw;

/** Pure layout and GLSL generation. Sensor coordinates are top-left, before MP4 rotation. */
final class PortableLogShader {
    final float scale,originX,originY;
    final int top,rows;

    PortableLogShader(int left,int upper,int right,int bottom,int outWidth,int outHeight){
        // Keep the entire 4x4 interpolation footprint inside active photosites.
        // Use an even row offset so clipping the upload preserves Bayer phase.
        if(left<0||upper<0||right-left<8||bottom-upper<8||outWidth<=0||outHeight<=0)
            throw new IllegalArgumentException("Log 画面尺寸无效");
        scale=Math.min((right-left-4f)/outWidth,(bottom-upper-4f)/outHeight);
        float y=(upper+bottom-outHeight*scale)*.5f;
        top=Math.max(0,(int)y-2)&~1;
        rows=Math.min(bottom,(int)Math.ceil(y+outHeight*scale)+2)-top;
        originX=(left+right-outWidth*scale)*.5f-.5f;
        // EGL's first scan line is at the bottom. No horizontal mirroring, including front lenses.
        originY=y+outHeight*scale-.5f-top;
    }

    static final String VERTEX="#version 300 es\n"+
        "void main(){vec2 p=vec2(float((gl_VertexID<<1)&2),float(gl_VertexID&2));"+
        "gl_Position=vec4(p*2.-1.,0.,1.);}";

    private static String sample(int bits){
        switch(bits){
        case 16:
            return "float site(int x,int y){return float(texelFetch(raw,ivec2(x,y),0).r);}\n";
        case 10:
            return "float site(int x,int y){int a=(x>>2)*5,k=x&3;"+
                "return float((fetchByte(a+k,y)<<2)|((fetchByte(a+4,y)>>(k*2))&3));}\n";
        case 12:
            return "float site(int x,int y){int a=(x>>1)*3,k=x&1;"+
                "return float((fetchByte(a+k,y)<<4)|((fetchByte(a+2,y)>>(k*4))&15));}\n";
        default:throw new IllegalArgumentException("不支持该 RAW 格式");
        }
    }

    static String fragment(int bits,int cfa,LogProfile profile){
        if(cfa<0||cfa>3)throw new IllegalArgumentException("需要 Bayer 彩色阵列");
        return "#version 300 es\n"+
            "precision highp float;precision highp int;precision highp usampler2D;\n"+
            "uniform usampler2D raw;uniform vec4 black,gain;uniform mat3 color;"+
            "uniform vec3 origin,head;out vec4 frag;\n"+
            "int fetchByte(int x,int y){return int(texelFetch(raw,ivec2(x,y),0).r);}\n"+
            sample(bits)+
            // Interpolate each of the four CFA sub-lattices at the same optical position.
            // Odd/even green pixels retain independent black levels and channel gains.
            "vec2 rowAt(int x,int y,vec2 f){return mix(vec2(site(x,y),site(x+1,y)),"+
            "vec2(site(x+2,y),site(x+3,y)),f);}\n"+
            "vec4 bayer(vec2 p){ivec2 q=ivec2(floor(p))-1;vec2 f=.5*fract(p);"+
            "vec2 fx=vec2(.5+f.x,f.x);"+
            "vec4 a=vec4(rowAt(q.x,q.y,fx),rowAt(q.x,q.y+1,fx));"+
            "vec4 b=vec4(rowAt(q.x,q.y+2,fx),rowAt(q.x,q.y+3,fx));"+
            "vec4 s=mix(a,b,vec4(.5,.5,0.,0.)+f.y);"+
            "if((q.x&1)!=0)s=s.yxwz;if((q.y&1)!=0)s=s.zwxy;"+
            "return (s-black)*gain;}\n"+
            // Same conservative sensor-space neutral reconstruction as the P010 path.
            "vec3 protect(vec3 rgb){vec3 sensor=rgb/head;"+
            "vec3 hit=smoothstep(vec3(.965),vec3(.999),sensor);"+
            "float peak=max(max(rgb.r,rgb.g),rgb.b);"+
            "vec3 near=mix(smoothstep(vec3(.58),vec3(.90),rgb/max(peak,.0001)),vec3(1.),hit);"+
            "return mix(rgb,vec3(peak),hit*min(min(near.r,near.g),near.b));}\n"+
            "vec3 code(vec3 v){"+new SLog3(profile).curve()+"\n"+
            "void main(){vec2 p=origin.xy+gl_FragCoord.xy*vec2(origin.z,-origin.z);"+
            "vec4 s=bayer(p);vec3 rgb=vec3(s["+cfa+"],.5*(s["+(cfa^1)+"]+s["+(cfa^2)+"]),s["+(cfa^3)+"]);"+
            // Surface encoders own the RGB -> YUV conversion, including range compression.
            // Normalize the same 10-bit curve codes once, with no display transfer or LUT.
            "frag=vec4(code(color*protect(rgb))/1023.,1.);}";
    }
}
