package lab.x200s.raw;

/** The camera preview already carries its orientation in SurfaceTexture's matrix.
 * The Log producer writes unrotated sensor rows, so only that source needs lens
 * rotation/mirroring before applying the texture's crop and EGL Y transform. */
final class PortableMonitorShader {
    static String vertex(int angle,boolean front){
        String orient;
        switch(angle){
            case 90:orient="vec2(1.-q.y,q.x)";break;
            case 180:orient="1.-q";break;
            case 270:orient="vec2(q.y,1.-q.x)";break;
            default:orient="q";
        }
        return "#version 300 es\n"+
            "uniform mat4 transform;uniform bool fromLog;out highp vec2 uv;"+
            "void main(){vec2 p=vec2(float((gl_VertexID<<1)&2),float(gl_VertexID&2));"+
            "gl_Position=vec4(p*2.-1.,0.,1.);"+
            "if(fromLog){vec2 q="+(front?"vec2(1.-p.x,p.y)":"p")+";p="+orient+";}"+
            "uv=(transform*vec4(p,0.,1.)).xy;}";
    }

    static String fragment(LogProfile profile){
        // Approximate the ISP preview in linear Rec.709. Project it into the
        // selected Log space *before* the same LUT used for playback. Never
        // decode the ISP's gamut/tone mapping as if it were recorded Log.
        LogProfile space=profile==null?LogProfile.SLOG3:profile;
        StringBuilder matrix=new StringBuilder("mat3(");
        for(int i=0;i<9;i++){
            if(i>0)matrix.append(',');
            matrix.append(space.matrix[i%3*3+i/3]);
        }
        return "#version 300 es\n#extension GL_OES_EGL_image_external_essl3 : require\n"+
            "precision highp float;in highp vec2 uv;uniform highp samplerExternalOES video;"+
            "uniform highp sampler3D cube;uniform bool fromLog,applyLook;out vec4 frag;"+
            "vec3 code(vec3 v){"+new SLog3(space).curve()+
            "void main(){vec3 rgb=texture(video,uv).rgb;"+
            "if(!fromLog"+(profile==null?"&&applyLook":"")+"){"+
            "vec3 s=clamp(rgb,0.,1.);"+
            "vec3 light=mix(s/4.5,pow((s+.099)/1.099,vec3(1./.45)),greaterThanEqual(s,vec3(.081)));"+
            "rgb=code("+matrix+")*light)/1023.;}"+
            "if(applyLook){vec3 pt=(clamp(rgb,0.,1.)*(1023./32.)+.5)/33.;rgb=texture(cube,pt).rgb;}"+
            "frag=vec4(rgb,1.);}";
    }
    private PortableMonitorShader(){}
}
