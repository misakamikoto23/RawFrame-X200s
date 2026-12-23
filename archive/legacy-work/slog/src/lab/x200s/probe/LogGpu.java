package lab.x200s.probe;
import android.hardware.camera2.*;
import android.hardware.camera2.params.*;
import android.media.Image;
import android.opengl.*;
import android.os.SystemClock;
import android.view.Surface;
import android.hardware.DataSpace;
import java.nio.*;
import org.json.*;
import java.util.*;
import static android.opengl.EGL14.*;
import static android.opengl.GLES30.*;
import static android.hardware.camera2.CameraCharacteristics.*;

final class LogGpu implements AutoCloseable {
    static final int WIDTH=3840,HEIGHT=2160;
    private EGLDisplay display=EGL_NO_DISPLAY;
    private EGLContext ctx=EGL_NO_CONTEXT;
    private EGLSurface win=EGL_NO_SURFACE;
    private int program;
    private int packedFbo;
    private LogEncoder p010;
    final int[] tex=new int[2];
    final int[] widths=new int[2],heights=new int[2];
    private long last=-1,first=-1,started=0,lastWall=0;
    private final CameraCharacteristics info;
    private int frameCount=0;
    private boolean raw;
    private final float[] black=new float[4],wb=new float[4],ccm=new float[9];
    final JSONObject stats=new JSONObject();
    int wbMeasured=0,ccmMeasured=0;
    private static final String VS="#version 300 es\n"+
      "void main(){vec2 p=vec2(float((gl_VertexID<<1)&2),float(gl_VertexID&2));gl_Position=vec4(p*2.-1.,0.,1.);}";
    private static final String HEAD="#version 300 es\nprecision highp float;precision highp int;precision highp usampler2D;\n"+
      "uniform usampler2D luma,uv;uniform int variant;out vec4 c;"+
      "vec3 encodeLog(vec3 lin){return log2(1.+255.*clamp(lin,0.,1.))*.125;}"+
      "vec3 inverseHLG(vec3 e){e=clamp(e,0.,1.);return mix(e*e/3.,(exp((e-.55991073)/.17883277)+.28466892)/12.,greaterThan(e,vec3(.5)));}";
    private static final String HLG=
      "uniform bool fullRange;vec3 scene(ivec2 pix){"+
      "uint l=texelFetch(luma,pix,0).r>>6u;uvec2 chrom=texelFetch(uv,pix/2,0).rg>>6u;"+
      "float y=fullRange?float(l)/1023.:(float(l)-64.)/876.;vec2 cbcr=(vec2(chrom)-512.)/(fullRange?1023.:896.);"+
      "return inverseHLG(vec3(y+1.4746*cbcr.y,y-.164553*cbcr.x-.571353*cbcr.y,y+1.8814*cbcr.x));}";
    // RGGB/GRBG/GBRG/BGGR. Green gain is selected by the physical Bayer row.
    private static final String RAW=
      "uniform vec4 blacks,gains;uniform float white;uniform mat3 ccm;uniform ivec2 red,delta;"+
      "float readRaw(ivec2 p){int i=(p.x&1)+2*(p.y&1);"+
      "return max(0.,(float(texelFetch(luma,p,0).r)-blacks[i])/(white-blacks[i]))*gains[i];}"+
      "vec3 scene(ivec2 pix){ivec2 p=pix+delta,phase=(p+red)&ivec2(1),x=ivec2(1,0),y=ivec2(0,1);"+
      "float v=readRaw(p),h=(readRaw(p-x)+readRaw(p+x))*.5,t=(readRaw(p-y)+readRaw(p+y))*.5;vec3 rgb;"+
      "if(phase.x==phase.y){float d=(readRaw(p-x-y)+readRaw(p+x-y)+readRaw(p-x+y)+readRaw(p+x+y))*.25;"+
      "rgb=phase.x==0?vec3(v,(h+t)*.5,d):vec3(d,(h+t)*.5,v);}else rgb=phase.y==0?vec3(h,v,t):vec3(t,v,h);"+
      "vec3 srgb=ccm*rgb;return .25*mat3(.627404,.069097,.016391,.329283,.91954,.088013,.043313,.011362,.895595)*srgb;}";
    private static final String BODY=
      "void main(){ivec2 p=ivec2(gl_FragCoord.xy);"+
      "if(variant==1){float t=float(p.x/4)/959.;float val=p.y<720?t:(p.y<1440?encodeLog(inverseHLG(vec3(t))).r:encodeLog(vec3(t*.25)).r);c=vec4(vec3(val),1.);return;}"+
      "if(variant>1){float t=float(p.x)/1023.;float val=variant==2?encodeLog(inverseHLG(vec3(t))).r:encodeLog(vec3(t*.25)).r;"+
      "float v=floor(val*65535.+.5);c=vec4(floor(v/256.)/255.,mod(v,256.)/255.,0.,1.);return;}"+
      "c=vec4(encodeLog(scene(ivec2(p.x,2159-p.y))),1.);}";
    // Each fragment writes two 16-bit P010 words as four independent bytes. The
    // framebuffer is a byte transport, not a quantization of RGB to 8 bits.
    private static final String PACK=
      "vec3 pointAt(ivec2 p){if(variant==1){float t=float(p.x/4)/959.;return vec3(p.y<720?t:(p.y<1440?encodeLog(inverseHLG(vec3(t))).r:encodeLog(vec3(t*.25)).r));}return encodeLog(scene(p));}"+
      "float grey(vec3 rgb){return dot(rgb,vec3(.2627,.6780,.0593));}"+
      "vec4 bytes(vec2 q){uvec2 a=uvec2(clamp(floor(q+.5),0.,1023.))<<6u;return vec4(a.x&255u,a.x>>8u,a.y&255u,a.y>>8u)/255.;}"+
      "void main(){ivec2 p=ivec2(gl_FragCoord.xy);"+
      "if(variant>1){float t=float(p.x)/1023.;float val=variant==2?encodeLog(inverseHLG(vec3(t))).r:encodeLog(vec3(t*.25)).r;"+
      "float v=floor(val*65535.+.5);c=vec4(floor(v/256.)/255.,mod(v,256.)/255.,0.,1.);return;}"+
      "p.x*=2;ivec2 r=ivec2(1,0),b=ivec2(0,1);"+
      "if(p.y<2160){c=bytes(64.+876.*vec2(grey(pointAt(p)),grey(pointAt(p+r))));return;}"+
      "p.y=(p.y-2160)*2;vec3 v=(pointAt(p)+pointAt(p+r)+pointAt(p+b)+pointAt(p+r+b))*.25;"+
      "float y=grey(v);c=bytes(512.+896.*vec2((v.b-y)/1.8814,(v.r-y)/1.4746));}";
    private final SLog3 slog;
    LogGpu(CameraCharacteristics info){this(info,false);}
    LogGpu(CameraCharacteristics info,boolean sony){this.info=info;slog=sony?new SLog3():null;}
    void openP010(LogEncoder sink,boolean raw)throws Exception{p010=sink;open(null,raw);}
    private void req(boolean ok,String step){if(!ok)throw new IllegalStateException(step+" EGL "+Integer.toHexString(eglGetError()));}
    private void check(String s){int n=glGetError();if(n!=0)throw new IllegalStateException(s+" GL "+Integer.toHexString(n));}
    private int shader(int type,String s){
        int id=glCreateShader(type);glShaderSource(id,s);glCompileShader(id);
        int[] ok=new int[1];glGetShaderiv(id,GL_COMPILE_STATUS,ok,0);
        if(ok[0]==0)throw new IllegalStateException(glGetShaderInfoLog(id));return id;
    }
    private int uniform(String name){return glGetUniformLocation(program,name);}
    private EGLConfig choose(int bits,int alpha,boolean rec){
        int[] a={EGL_SURFACE_TYPE,EGL_WINDOW_BIT,EGL_RENDERABLE_TYPE,0x40,EGL_RED_SIZE,bits,EGL_GREEN_SIZE,bits,
            EGL_BLUE_SIZE,bits,EGL_ALPHA_SIZE,alpha,rec?0x3142:EGL_NONE,1,EGL_NONE};
        EGLConfig[] list=new EGLConfig[64];int[] count=new int[1];
        if(!eglChooseConfig(display,a,0,list,0,list.length,count,0))return null;
        for(int i=0;i<count[0];i++){
            int[] value={0};
            if(eglGetConfigAttrib(display,list[i],EGL_RED_SIZE,value,0)&&value[0]==bits)return list[i];
        }
        return null;
    }
    void open(Surface surface,boolean raw)throws Exception{
        this.raw=raw;
        display=eglGetDisplay(EGL_DEFAULT_DISPLAY);
        int[] v=new int[2];req(eglInitialize(display,v,0,v,1),"display");
        EGLConfig conf;
        if(p010!=null){
            EGLConfig[] options=new EGLConfig[1];
            int[] attrs={EGL_SURFACE_TYPE,EGL_PBUFFER_BIT,EGL_RENDERABLE_TYPE,0x40,EGL_RED_SIZE,8,EGL_GREEN_SIZE,8,EGL_BLUE_SIZE,8,EGL_NONE};
            req(eglChooseConfig(display,attrs,0,options,0,1,v,0)&&v[0]>0,"offscreenConfig");conf=options[0];
        }else{
            conf=choose(10,2,true);
            if(conf==null)conf=choose(10,0,true);
            if(conf==null)conf=choose(10,2,false);
            if(conf==null)conf=choose(8,8,true);
        }
        req(conf!=null,"config");
        ctx=eglCreateContext(display,conf,EGL_NO_CONTEXT,new int[]{EGL_CONTEXT_CLIENT_VERSION,3,EGL_NONE},0);
        req(ctx!=EGL_NO_CONTEXT,"context");
        win=p010==null?eglCreateWindowSurface(display,conf,surface,new int[]{EGL_NONE},0):
            eglCreatePbufferSurface(display,conf,new int[]{EGL_WIDTH,1,EGL_HEIGHT,1,EGL_NONE},0);
        req(win!=EGL_NO_SURFACE&&eglMakeCurrent(display,win,win,ctx),"encoderWindow");
        if(p010==null){
            glGetIntegerv(GL_RED_BITS,v,0);stats.put("redBits",v[0]);
            glGetIntegerv(GL_GREEN_BITS,v,0);stats.put("greenBits",v[0]);
            glGetIntegerv(GL_BLUE_BITS,v,0);stats.put("blueBits",v[0]);
        }else{
            stats.put("transport","P010 LE packed RGBA8 byte pairs").put("sampleBits",10);
        }
        stats.put("gpu",glGetString(GL_RENDERER)).put("curve","log2(1+255*clamp(x,0,1))/8")
            .put("linearInput",raw?"RAW black corrected, demosaic, WB + CCM, linear BT.2020 / 4":"BT.2020 nonconstant luminance, inverse HLG OETF");
        int vert=shader(GL_VERTEX_SHADER,VS),frag=shader(GL_FRAGMENT_SHADER,slog!=null?SLog3.SHADER:HEAD+(raw?RAW:HLG)+(p010==null?BODY:PACK));
        program=glCreateProgram();glAttachShader(program,vert);glAttachShader(program,frag);glLinkProgram(program);
        glGetProgramiv(program,GL_LINK_STATUS,v,0);if(v[0]==0)throw new IllegalStateException(glGetProgramInfoLog(program));
        glDeleteShader(vert);glDeleteShader(frag);glUseProgram(program);
        glUniform1i(uniform("luma"),0);glUniform1i(uniform("uv"),1);glDisable(GL_DITHER);
        glGenTextures(2,tex,0);
        for(int i=0;i<2;i++){
            glActiveTexture(GL_TEXTURE0+i);glBindTexture(GL_TEXTURE_2D,tex[i]);
            glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MIN_FILTER,GL_NEAREST);
            glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MAG_FILTER,GL_NEAREST);
            glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_WRAP_S,GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_WRAP_T,GL_CLAMP_TO_EDGE);
            glTexImage2D(GL_TEXTURE_2D,0,GL_R16UI,1,1,0,GL_RED_INTEGER,GL_UNSIGNED_SHORT,null);
        }
        glPixelStorei(GL_UNPACK_ALIGNMENT,2);
        if(p010!=null){
            int[] fb=new int[1],tx=new int[1];glGenTextures(1,tx,0);
            glActiveTexture(GL_TEXTURE2);glBindTexture(GL_TEXTURE_2D,tx[0]);
            glTexImage2D(GL_TEXTURE_2D,0,GL_RGBA8,WIDTH/2,HEIGHT*3/2,0,GL_RGBA,GL_UNSIGNED_BYTE,null);
            glGenFramebuffers(1,fb,0);packedFbo=fb[0];glBindFramebuffer(GL_FRAMEBUFFER,packedFbo);
            glFramebufferTexture2D(GL_FRAMEBUFFER,GL_COLOR_ATTACHMENT0,GL_TEXTURE_2D,tx[0],0);
            if(glCheckFramebufferStatus(GL_FRAMEBUFFER)!=GL_FRAMEBUFFER_COMPLETE)throw new IllegalStateException("P010 FBO");
        }
        glViewport(0,0,WIDTH,HEIGHT);check("init");
        if(slog!=null){
            if(!raw||p010==null)throw new IllegalStateException("S-Log3 requires direct RAW and P010");
            slog.init(program,stats);check("S-Log3 init");
        }
    }
    // Compare GPU transfer functions against a double precision reference at all 1024 input codes.
    void testCurves()throws Exception{
        int[] t={0},fbo={0};glGenTextures(1,t,0);
        glActiveTexture(GL_TEXTURE2);glBindTexture(GL_TEXTURE_2D,t[0]);
        glTexImage2D(GL_TEXTURE_2D,0,GL_RGBA8,1024,1,0,GL_RGBA,GL_UNSIGNED_BYTE,null);
        glGenFramebuffers(1,fbo,0);glBindFramebuffer(GL_FRAMEBUFFER,fbo[0]);
        glFramebufferTexture2D(GL_FRAMEBUFFER,GL_COLOR_ATTACHMENT0,GL_TEXTURE_2D,t[0],0);
        if(glCheckFramebufferStatus(GL_FRAMEBUFFER)!=GL_FRAMEBUFFER_COMPLETE)throw new IllegalStateException("FBO");
        glViewport(0,0,1024,1);
        for(int mode=2;mode<=3;mode++){
            glUniform1i(uniform("variant"),mode);glDrawArrays(GL_TRIANGLES,0,3);
            ByteBuffer buf=ByteBuffer.allocateDirect(4096);
            glReadPixels(0,0,1024,1,GL_RGBA,GL_UNSIGNED_BYTE,buf);check("ramp");
            double worst=0;int prev=-1,down=0;
            for(int i=0;i<1024;i++){
                double e=i/1023.,lin=mode==3?e*.25:e<=.5?e*e/3.:(Math.exp((e-.55991073)/.17883277)+.28466892)/12.;
                double ref=Math.log1p(255*Math.min(1,lin))/Math.log(256);
                int q=(buf.get(i*4)&255)*256+(buf.get(i*4+1)&255);
                worst=Math.max(worst,Math.abs(q/65535.-ref)*1023.);
                if(q<prev)down++;prev=q;
            }
            stats.put(mode==2?"hlgRamp":"rawRamp",new JSONObject().put("samples",1024).put("maxErrorIn10BitCodes",worst).put("reversals",down));
        }
        glBindFramebuffer(GL_FRAMEBUFFER,0);glDeleteFramebuffers(1,fbo,0);glDeleteTextures(1,t,0);glViewport(0,0,WIDTH,HEIGHT);
    }
    void synthetic(int i)throws Exception{glUniform1i(uniform("variant"),1);draw(1000000000L+33333333L*i);}
    private void upload(int i,Image.Plane plane,int w,int h){
        int bpp=i==0?2:4;
        if(plane.getPixelStride()!=bpp||plane.getRowStride()%bpp!=0)throw new IllegalStateException("Unexpected plane stride "+plane.getPixelStride());
        ByteBuffer buffer=plane.getBuffer().duplicate();
        glActiveTexture(GL_TEXTURE0+i);glBindTexture(GL_TEXTURE_2D,tex[i]);
        int fmt=i==0?GL_RED_INTEGER:GL_RG_INTEGER;
        if(widths[i]!=w||heights[i]!=h){
            glTexImage2D(GL_TEXTURE_2D,0,i==0?GL_R16UI:GL_RG16UI,w,h,0,fmt,GL_UNSIGNED_SHORT,null);
            widths[i]=w;heights[i]=h;
        }
        int rows=buffer.remaining()<(h-1)*plane.getRowStride()+w*bpp?h-1:h;
        if(rows<h-1||rows<1||buffer.remaining()<(rows-1)*plane.getRowStride()+w*bpp)throw new IllegalStateException("Plane too small");
        glPixelStorei(GL_UNPACK_ROW_LENGTH,plane.getRowStride()/bpp);
        glTexSubImage2D(GL_TEXTURE_2D,0,0,0,w,rows,fmt,GL_UNSIGNED_SHORT,buffer);
        if(rows!=h){
            buffer.position(buffer.position()+(h-2)*plane.getRowStride());
            glTexSubImage2D(GL_TEXTURE_2D,0,0,h-1,w,1,fmt,GL_UNSIGNED_SHORT,buffer);
        }
        glPixelStorei(GL_UNPACK_ROW_LENGTH,0);check("texture"+i);
    }
    void hlg(Image image)throws Exception{
        Image.Plane[] ps=image.getPlanes();
        if(image.getWidth()!=WIDTH||image.getHeight()!=HEIGHT||ps.length<2)throw new IllegalStateException("HLG dimensions");
        int ds=image.getDataSpace();
        if(frameCount==0){
            stats.put("dataspace",ds).put("transfer",DataSpace.getTransfer(ds)).put("standard",DataSpace.getStandard(ds))
                .put("range",DataSpace.getRange(ds)).put("verifiedHLGDataSpace",DataSpace.getTransfer(ds)==DataSpace.TRANSFER_HLG)
                .put("uvRowStride",ps[1].getRowStride()).put("planes",ps.length);
        }
        glUniform1i(uniform("fullRange"),DataSpace.getRange(ds)==DataSpace.RANGE_FULL?1:0);
        upload(0,ps[0],WIDTH,HEIGHT);upload(1,ps[1],WIDTH/2,HEIGHT/2);
        sample(image,true,ps[0]);glUniform1i(uniform("variant"),0);draw(image.getTimestamp());
    }
    void sensor(Image image,TotalCaptureResult result)throws Exception{
        int w=image.getWidth(),h=image.getHeight();
        if(w<WIDTH+2||h<HEIGHT+2)throw new IllegalStateException("RAW crop too small");
        Integer cfa=info.get(SENSOR_INFO_COLOR_FILTER_ARRANGEMENT);
        if(cfa==null||cfa<0||cfa>3)throw new IllegalStateException("Unsupported Bayer "+cfa);
        BlackLevelPattern fixed=info.get(SENSOR_BLACK_LEVEL_PATTERN);
        float[] dyn=result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL);
        Integer white=result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL);
        if(white==null)white=info.get(SENSOR_INFO_WHITE_LEVEL);
        RggbChannelVector gains=result.get(CaptureResult.COLOR_CORRECTION_GAINS);
        ColorSpaceTransform matrix=result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM);
        if(gains!=null)wbMeasured++;
        if(matrix!=null)ccmMeasured++;
        for(int i=0;i<4;i++){
            black[i]=dyn!=null?dyn[i]:fixed.getOffsetForIndex(i%2,i/2);
            wb[i]=gains==null?1:i==cfa?gains.getRed():i==3-cfa?gains.getBlue():i<2?gains.getGreenEven():gains.getGreenOdd();
        }
        for(int i=0;i<9;i++)ccm[i]=matrix==null?(i%4==0?1:0):matrix.getElement(i/3,i%3).floatValue();
        if(frameCount==0)stats.put("cfa",cfa).put("black",new JSONArray(black)).put("white",white).put("siteGains",new JSONArray(wb))
            .put("matrixColumnMajor",new JSONArray(ccm)).put("cropX",(w-WIDTH)/2).put("cropY",(h-HEIGHT)/2);
        glUniform2i(uniform("red"),cfa%2,cfa/2);glUniform2i(uniform("delta"),(w-WIDTH)/2,(h-HEIGHT)/2);
        if(slog!=null){
            if(matrix==null||gains==null)throw new IllegalArgumentException("相机未回传色彩校正矩阵或白平衡");
            slog.uniforms(black,white,wb,ccm);
            slog.start();
        }else{
            glUniform4fv(uniform("gains"),1,wb,0);glUniform4fv(uniform("blacks"),1,black,0);
            glUniform1f(uniform("white"),white);glUniformMatrix3fv(uniform("ccm"),1,false,ccm,0);
        }
        Image.Plane y=image.getPlanes()[0];upload(0,y,w,h);sample(image,false,y);glUniform1i(uniform("variant"),0);draw(image.getTimestamp());
    }
    private void sample(Image img,boolean p010,Image.Plane plane)throws Exception{
        if(frameCount!=0&&frameCount!=16)return;
        ByteBuffer buf=plane.getBuffer().duplicate().order(ByteOrder.LITTLE_ENDIAN);
        int n=0,min=65536,max=0,low=0,nonzero=0;
        boolean[] seen=new boolean[1024];int uniq=0;
        for(int y=9;y<img.getHeight();y+=23)for(int x=11;x<img.getWidth();x+=23){
            int v=buf.getShort(buf.position()+plane.getRowStride()*y+x*2)&65535;
            if(p010)v>>=6;
            if((v&3)!=0)low++;if(v>0)nonzero++;
            min=Math.min(v,min);max=Math.max(v,max);n++;
            if(v<1024&&!seen[v]){seen[v]=true;uniq++;}
        }
        stats.put("inputSample"+frameCount,new JSONObject().put("n",n).put("min",min).put("max",max).put("nonzero",nonzero)
            .put("lowTwoBitsNonzero",low).put("unique10",uniq));
    }
    private void draw(long stamp)throws Exception{
        if(frameCount==0){first=stamp;started=SystemClock.elapsedRealtimeNanos();}
        if(frameCount>0&&stamp<=last)throw new IllegalStateException("Nonmonotonic input timestamp "+stamp);
        if(p010!=null){
            glBindFramebuffer(GL_FRAMEBUFFER,packedFbo);glViewport(0,0,WIDTH/2,HEIGHT*3/2);
            if(slog!=null)slog.begin();
            glDrawArrays(GL_TRIANGLES,0,3);check("draw");
            if(slog!=null)slog.afterDraw();
            ByteBuffer buf=p010.acquireP010();
            if(slog!=null)slog.beforeRead();
            glReadPixels(0,0,WIDTH/2,HEIGHT*3/2,GL_RGBA,GL_UNSIGNED_BYTE,buf);check("pack");
            if(slog!=null)slog.afterRead();
            if(frameCount==0||frameCount==16){
                ByteBuffer rb=buf.duplicate().order(ByteOrder.LITTLE_ENDIAN);
                boolean[] used=new boolean[1024];int unique=0,bad=0,min=1024,max=-1,low=0;
                for(int y=0;y<HEIGHT;y+=19)for(int x=0;x<WIDTH;x+=17){
                    int val=rb.getShort((y*WIDTH+x)*2)&65535;
                    if((val&63)!=0)bad++;val>>=6;
                    if((val&3)!=0)low++;if(!used[val]){unique++;used[val]=true;}
                    min=Math.min(min,val);max=Math.max(max,val);
                }
                stats.put("outputSample"+frameCount,new JSONObject().put("min",min).put("max",max)
                    .put("unique10",unique).put("invalidPadding",bad).put("lowTwoBitsNonzero",low));
            }
            p010.submitP010((1000000000L+stamp-first)/1000L);
        }else{
            glDrawArrays(GL_TRIANGLES,0,3);check("draw");
            req(EGLExt.eglPresentationTimeANDROID(display,win,1000000000L+stamp-first),"time");
            req(eglSwapBuffers(display,win),"swap");
        }
        last=stamp;frameCount++;lastWall=SystemClock.elapsedRealtimeNanos();
    }
    JSONObject report()throws Exception{
        stats.put("frames",frameCount).put("wallFps",lastWall>started?(frameCount-1)*1e9/(lastWall-started):0);
        if(slog!=null)slog.finish(stats);
        if(raw)stats.put("wbFrames",wbMeasured).put("matrixFrames",ccmMeasured);
        return stats;
    }
    public void close(){
        if(display==EGL_NO_DISPLAY)return;
        eglMakeCurrent(display,EGL_NO_SURFACE,EGL_NO_SURFACE,EGL_NO_CONTEXT);
        if(win!=EGL_NO_SURFACE)eglDestroySurface(display,win);
        if(ctx!=EGL_NO_CONTEXT)eglDestroyContext(display,ctx);
        eglTerminate(display);eglReleaseThread();display=EGL_NO_DISPLAY;
    }
}
