package lab.x200s.duet;

import android.opengl.*;
import android.view.Surface;
import java.nio.*;
import java.util.Arrays;
import static android.opengl.EGL14.*;
import static android.opengl.GLES20.*;
import static android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES;

/** Both input movies remain on the GPU. Only 384x216 luma pairs go to the CPU. */
final class FusionGL implements AutoCloseable {
    private static final String VS="attribute vec2 p; varying highp vec2 uv; void main(){uv=p*.5+.5; gl_Position=vec4(p,0.,1.);}";
    private static final String START=
        "#extension GL_OES_EGL_image_external : require\nprecision highp float;\n"+
        "varying highp vec2 uv; uniform samplerExternalOES mainTex,wideTex; uniform mat4 m,w;"+
        "float y(vec3 c){return dot(c,vec3(.2126,.7152,.0722));}"+
        "vec3 primary(vec2 u){return texture2D(mainTex,(m*vec4(u,0.,1.)).xy).rgb;}"+
        "vec3 donor(vec2 u){return texture2D(wideTex,(w*vec4((u-.5)*.65+.5,0.,1.)).xy).rgb;}";
    private static final String LOW=START+
        "vec2 luma(vec2 u){return vec2(y(primary(u)),y(donor(u)));}"+
        "void main(){vec2 d=vec2(.23/384.,.23/216.); gl_FragColor=vec4((luma(uv+d)+luma(uv-d)+luma(uv+vec2(d.x,-d.y))+luma(uv+vec2(-d.x,d.y)))*.25,0.,1.);}";
    private static final String HIGH=START+
        "uniform sampler2D grid; uniform float gain,quality,enabled;"+
        "void main(){vec3 a=primary(uv); if(enabled<.5){gl_FragColor=vec4(a,1.);return;}"+
        "vec3 f=texture2D(grid,uv).rgb;vec2 q=uv+(f.rg*255.-128.)/vec2(1536.,864.);"+
        "float x=y(a), b=y(donor(q));"+
        // Short-exposure response is estimated from matched mid-tones, not assumed linear in EV.
        "float r=b*gain;float bright=smoothstep(.67,.974,x);float validity=smoothstep(.075,.24,b)*(1.-smoothstep(.91,.993,b));"+
        "float agree=1.-smoothstep(.08,.31,abs(min(1.,r)-x));"+
        "float confidence=clamp(f.b*1.23,0.,1.);"+
        // Textureless clipped patches can borrow support from the global fit.
        "confidence=max(confidence,.77*smoothstep(.30,.80,quality)*smoothstep(.90,.996,x));"+
        "float weight=bright*validity*agree*confidence;"+
        // Compress extended highlights to SDR. Keep a shadow/midtone match and main-camera chroma.
        "float t=max(0.,r-.68);float rolled=.68+.32*t/(t+.38);"+
        "float mapped=mix(min(r,.68),rolled,step(.68,r));"+
        // Bright donor mid-tones must not wash out the primary's remaining contrast.
        "float delta=weight*clamp(mapped-x,-.19,0.);"+
        "gl_FragColor=vec4(clamp(a+delta,0.,1.),1.);}";
    private EGLDisplay display=EGL_NO_DISPLAY;
    private EGLContext context=EGL_NO_CONTEXT;
    private EGLSurface window=EGL_NO_SURFACE;
    final int[] textures=new int[4];
    private final int[] fbo=new int[1];
    private int small,full;
    private final FloatBuffer quad=ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer();
    private final ByteBuffer low=ByteBuffer.allocateDirect(384*216*4),grid=ByteBuffer.allocateDirect(24*14*4);
    private final Align align=new Align();
    private final int[] hist=new int[353];
    private float gain=1;
    private boolean estimated;
    double confidenceSum,gainSum;
    long samples,potential;
    int aligned;
    private static void require(boolean ok,String step){
        if(!ok)throw new IllegalStateException(step+" EGL "+Integer.toHexString(eglGetError()));
    }
    private static void check(String step){
        int code=glGetError();if(code!=0)throw new IllegalStateException(step+" GL "+Integer.toHexString(code));
    }
    private static int shader(int type,String text){
        int id=glCreateShader(type);glShaderSource(id,text);glCompileShader(id);
        int[] ok=new int[1];glGetShaderiv(id,GL_COMPILE_STATUS,ok,0);
        if(ok[0]==0)throw new IllegalStateException(glGetShaderInfoLog(id));
        return id;
    }
    private static int program(String fs){
        int p=glCreateProgram(),v=shader(GL_VERTEX_SHADER,VS),f=shader(GL_FRAGMENT_SHADER,fs);
        glAttachShader(p,v);glAttachShader(p,f);glBindAttribLocation(p,0,"p");glLinkProgram(p);
        int[] ok=new int[1];glGetProgramiv(p,GL_LINK_STATUS,ok,0);
        if(ok[0]==0)throw new IllegalStateException(glGetProgramInfoLog(p));
        glDeleteShader(v);glDeleteShader(f);
        glUseProgram(p);
        glUniform1i(glGetUniformLocation(p,"mainTex"),0);glUniform1i(glGetUniformLocation(p,"wideTex"),1);
        glUniform1i(glGetUniformLocation(p,"grid"),2);
        return p;
    }
    void open(Surface sink){
        display=eglGetDisplay(EGL_DEFAULT_DISPLAY);
        int[] v=new int[2];require(eglInitialize(display,v,0,v,1),"display");
        int[] params={EGL_SURFACE_TYPE,EGL_WINDOW_BIT,EGL_RENDERABLE_TYPE,EGL_OPENGL_ES2_BIT,EGL_RED_SIZE,8,
                EGL_GREEN_SIZE,8,EGL_BLUE_SIZE,8,EGL_ALPHA_SIZE,8,0x3142,1,EGL_NONE};
        EGLConfig[] cfg=new EGLConfig[1];int[] count=new int[1];
        require(eglChooseConfig(display,params,0,cfg,0,1,count,0)&&count[0]>0,"config");
        context=eglCreateContext(display,cfg[0],EGL_NO_CONTEXT,new int[]{EGL_CONTEXT_CLIENT_VERSION,2,EGL_NONE},0);
        require(context!=EGL_NO_CONTEXT,"context");
        window=eglCreateWindowSurface(display,cfg[0],sink,new int[]{EGL_NONE},0);
        require(window!=EGL_NO_SURFACE&&eglMakeCurrent(display,window,window,context),"window");
        small=program(LOW);full=program(HIGH);
        quad.put(new float[]{-1,-1,1,-1,-1,1,1,1});quad.flip();
        glEnableVertexAttribArray(0);glVertexAttribPointer(0,2,GL_FLOAT,false,0,quad);
        glGenTextures(4,textures,0);
        for(int i=0;i<4;i++){
            int t=i<2?GL_TEXTURE_EXTERNAL_OES:GL_TEXTURE_2D;
            glActiveTexture(GL_TEXTURE0+i);glBindTexture(t,textures[i]);
            glTexParameteri(t,GL_TEXTURE_MIN_FILTER,GL_LINEAR);glTexParameteri(t,GL_TEXTURE_MAG_FILTER,GL_LINEAR);
            glTexParameteri(t,GL_TEXTURE_WRAP_S,GL_CLAMP_TO_EDGE);glTexParameteri(t,GL_TEXTURE_WRAP_T,GL_CLAMP_TO_EDGE);
            if(i>1)glTexImage2D(t,0,GL_RGBA,i==2?24:384,i==2?14:216,0,GL_RGBA,GL_UNSIGNED_BYTE,null);
        }
        glGenFramebuffers(1,fbo,0);glBindFramebuffer(GL_FRAMEBUFFER,fbo[0]);
        glFramebufferTexture2D(GL_FRAMEBUFFER,GL_COLOR_ATTACHMENT0,GL_TEXTURE_2D,textures[3],0);
        if(glCheckFramebufferStatus(GL_FRAMEBUFFER)!=GL_FRAMEBUFFER_COMPLETE)throw new IllegalStateException("配准缓冲不可用");
        glBindFramebuffer(GL_FRAMEBUFFER,0);glDisable(GL_DITHER);check("open");
    }
    private void use(int p,FusionReader a,FusionReader b){
        glUseProgram(p);
        glUniformMatrix4fv(glGetUniformLocation(p,"m"),1,false,a.matrix,0);
        glUniformMatrix4fv(glGetUniformLocation(p,"w"),1,false,b.matrix,0);
    }
    private void response(){
        Arrays.fill(hist,0);int n=0;
        for(int j=5;j<216;j+=4)for(int i=5;i<384;i+=4){
            int k=4*((j*14/216)*24+i/16);
            int u=i+Math.round(((grid.get(k)&255)-128)*.25f),v=j+Math.round(((grid.get(k+1)&255)-128)*.25f);
            if(u<0||u>=384||v<0||v>=216)continue;
            int a=low.get(4*(i+j*384))&255,b=low.get(4*(u+v*384)+1)&255;
            int c=grid.get(k+2)&255;samples++;
            if(a>230&&b>35&&b<231&&c>50)potential++;
            if(a<80||a>181||b<22||b>220||c<50)continue;
            hist[Math.min(352,(100*a+b/2)/b)]++;n++;
        }
        if(n>42){
            int med=0,total=0;
            while(med<352&&(total+=hist[med])<(n+1)/2)med++;
            float g=Math.max(.86f,med*.01f);
            gain=estimated?.89f*gain+.11f*g:g;estimated=true;
        }
    }
    void draw(FusionReader a,FusionReader b,boolean pair,long pts) {
        for(int i=0;i<2;i++){glActiveTexture(GL_TEXTURE0+i);glBindTexture(GL_TEXTURE_EXTERNAL_OES,textures[i]);}
        if(pair){
            use(small,a,b);glBindFramebuffer(GL_FRAMEBUFFER,fbo[0]);glViewport(0,0,384,216);
            glDrawArrays(GL_TRIANGLE_STRIP,0,4);
            low.clear();glReadPixels(0,0,384,216,GL_RGBA,GL_UNSIGNED_BYTE,low);check("luma");
            low.rewind();grid.clear();align.estimate(low,grid);grid.rewind();
            response();aligned++;confidenceSum+=align.meanConfidence;gainSum+=gain;
            glActiveTexture(GL_TEXTURE2);glBindTexture(GL_TEXTURE_2D,textures[2]);
            glTexSubImage2D(GL_TEXTURE_2D,0,0,0,24,14,GL_RGBA,GL_UNSIGNED_BYTE,grid);
        }
        glBindFramebuffer(GL_FRAMEBUFFER,0);glViewport(0,0,3840,2160);use(full,a,b);
        glUniform1f(glGetUniformLocation(full,"gain"),gain);
        glUniform1f(glGetUniformLocation(full,"quality"),align.meanConfidence);
        glUniform1f(glGetUniformLocation(full,"enabled"),pair?1:0);
        glDrawArrays(GL_TRIANGLE_STRIP,0,4);check("fusion");
        require(EGLExt.eglPresentationTimeANDROID(display,window,pts*1000),"PTS");
        require(eglSwapBuffers(display,window),"submit");
    }
    public void close(){
        if(display==EGL_NO_DISPLAY)return;
        eglMakeCurrent(display,EGL_NO_SURFACE,EGL_NO_SURFACE,EGL_NO_CONTEXT);
        if(window!=EGL_NO_SURFACE)eglDestroySurface(display,window);
        if(context!=EGL_NO_CONTEXT)eglDestroyContext(display,context);
        eglTerminate(display);eglReleaseThread();display=EGL_NO_DISPLAY;
    }
}
