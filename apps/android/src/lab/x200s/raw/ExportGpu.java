package lab.x200s.raw;

import android.graphics.SurfaceTexture;
import android.hardware.DataSpace;
import android.opengl.*;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;
import java.nio.*;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import static android.opengl.EGL14.*;
import static android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES;
import static android.opengl.GLES30.*;

/** Offscreen export. One serial worker owns EGL, uploads, readback and close.
 * Decoder output is unrotated; the original rotation belongs in the MP4 track.
 * The direct path never uses an 8-bit color texture. The output FBO is byte
 * storage for pairs of P010 words, packed after the final 10-bit rounding. */
final class ExportGpu implements AutoCloseable {
    private static final String VS="#version 300 es\n"+
        "void main(){vec2 p=vec2(float((gl_VertexID<<1)&2),float(gl_VertexID&2));"+
        "gl_Position=vec4(p*2.-1.,0.,1.);}";
    private static final String HEAD="precision highp float;precision highp int;"+
        "uniform highp sampler3D cube;uniform int rows;out vec4 c;"+
        "const ivec2 R=ivec2(1,0),D=ivec2(0,1);"+
        "vec4 words(vec2 q){uvec2 a=uvec2(clamp(floor(q+.5),0.,1023.))<<6u;"+
        "return vec4(a.x&255u,a.x>>8u,a.y&255u,a.y>>8u)/255.;}";
    private static final String DIRECT=
        "uniform highp usampler2D planeY,planeUV;"+
        "float yAt(ivec2 p){return float(texelFetch(planeY,p,0).r>>6u);}"+
        "vec2 uvAt(ivec2 p){return vec2(texelFetch(planeUV,p/2,0).rg>>6u);}"+
        "vec3 sourceRGB(ivec2 p){float y=yAt(p);vec2 uv=uvAt(p)-512.;";
    private static final String DIRECT_709=
        "return vec3(y+1.5748*uv.y,y-.1873242729306488*uv.x-.4681242729306488*uv.y,y+1.8556*uv.x)/1023.;}";
    // BT.2020 non-constant luminance (matrix_coefficients 9). This only
    // unpacks Log RGB; the LUT handles RF-Log decoding + gamut conversion.
    private static final String DIRECT_2020=
        "return vec3(y+1.4746*uv.y,y-.1645531268436578*uv.x-.5713531268436577*uv.y,y+1.8814*uv.x)/1023.;}";
    // glReadPixels row zero becomes the top scan line of the output codec
    // buffer. Start from the top of GL's image, then apply the producer's
    // complete crop/flip transform. MediaCodec handles YUV to RGB for OES.
    private static final String OES=
        "uniform highp samplerExternalOES video;uniform mat4 transform;uniform vec2 invSize;"+
        "vec3 sourceRGB(ivec2 p){vec2 q=(vec2(p)+.5)*invSize;q.y=1.-q.y;"+
        "return texture(video,(transform*vec4(q,0.,1.)).xy).rgb;}";
    private static final String APPLY=
        "vec3 resultAt(ivec2 p){vec3 rgb=clamp(sourceRGB(p),0.,1.);"+
        "return texture(cube,(rgb*(1023./32.)+.5)/33.).rgb;}";
    // Every baked LUT deliverable uses full-range BT.709 SDR, including RF-Log sources.
    private static final String PACK=
        "float luma(vec3 v){return dot(v,vec3(.2126,.7152,.0722));}"+
        "void main(){ivec2 p=ivec2(gl_FragCoord.xy);p.x*=2;"+
        "if(p.y<rows){c=words(1023.*vec2(luma(resultAt(p)),luma(resultAt(p+R))));return;}"+
        "p.y=2*(p.y-rows);vec3 v=(resultAt(p)+resultAt(p+R)+resultAt(p+D)+resultAt(p+R+D))*.25;"+
        "float y=luma(v);c=words(512.+1023.*vec2((v.b-y)/1.8556,(v.r-y)/1.5748));}";
    private static final String COPY=
        "void main(){ivec2 p=ivec2(gl_FragCoord.xy);p.x*=2;"+
        "if(p.y<rows){c=words(vec2(yAt(p),yAt(p+R)));return;}"+
        "p.y=2*(p.y-rows);c=words(uvAt(p));}";

    private final Thread owner=Thread.currentThread();
    private final int w,h,frameBytes;
    private final boolean apply,bt2020;
    private final int[] tex=new int[5],fb=new int[1];
    private final float[] matrix=new float[16];
    private final Semaphore available=new Semaphore(0);
    private EGLDisplay display=EGL_NO_DISPLAY;
    private EGLContext context=EGL_NO_CONTEXT;
    private EGLSurface scratch=EGL_NO_SURFACE;
    private int directProgram,externalProgram,transformLoc;
    private HandlerThread callbacks;
    private SurfaceTexture texture;
    private Surface decoderSurface;
    private volatile boolean closed;
    private long frameTime;
    private int color;

    ExportGpu(int width,int height,LogProfile profile,int look,int evTenths,boolean bt2020)throws Exception{
        if(width<2||height<2||((width|height)&1)!=0||
            (long)width*height>Integer.MAX_VALUE/3||ByteOrder.nativeOrder()!=ByteOrder.LITTLE_ENDIAN)
            throw new IllegalArgumentException("无效的 P010 尺寸或字节序");
        w=width;h=height;frameBytes=w*h*3;apply=look!=0;this.bt2020=bt2020;
        try{
            initEgl();
            glGenTextures(tex.length,tex,0);
            bind(4,GL_TEXTURE_2D,GL_NEAREST);
            glTexStorage2D(GL_TEXTURE_2D,1,GL_RGBA8,w/2,h*3/2);
            glGenFramebuffers(1,fb,0);glBindFramebuffer(GL_FRAMEBUFFER,fb[0]);
            glFramebufferTexture2D(GL_FRAMEBUFFER,GL_COLOR_ATTACHMENT0,GL_TEXTURE_2D,tex[4],0);
            if(glCheckFramebufferStatus(GL_FRAMEBUFFER)!=GL_FRAMEBUFFER_COMPLETE)
                throw new IllegalStateException("无法创建 10 位输出缓冲");
            glViewport(0,0,w/2,h*3/2);glDisable(GL_BLEND);glDisable(GL_DITHER);
            if(apply){
                FloatBuffer lut=LogMonitor.exportLut(profile,look,evTenths);
                if(lut==null||!lut.isDirect()||lut.order()!=ByteOrder.nativeOrder()||lut.remaining()<33*33*33*4)
                    throw new IllegalArgumentException("缺少浮点 LUT 数据");
                // Half-float textures support linear filtering in core ES 3.0.
                // Use a single level with linear filtering along all three axes.
                bind(2,GL_TEXTURE_3D,GL_LINEAR);
                glTexStorage3D(GL_TEXTURE_3D,1,GL_RGBA16F,33,33,33);
                glTexSubImage3D(GL_TEXTURE_3D,0,0,0,0,33,33,33,GL_RGBA,GL_FLOAT,lut.duplicate());
                check("上传浮点 LUT");
            }
            glPixelStorei(GL_UNPACK_ALIGNMENT,2);
            glPixelStorei(GL_PACK_ALIGNMENT,4);
            check("初始化导出");
        }catch(Exception|Error e){close();throw e;}
    }
    private void initEgl(){
        display=eglGetDisplay(EGL_DEFAULT_DISPLAY);
        int[] v=new int[2];
        require(display!=EGL_NO_DISPLAY&&eglInitialize(display,v,0,v,1),"display");
        EGLConfig[] configs=new EGLConfig[1];
        int[] attrs={EGL_SURFACE_TYPE,EGL_PBUFFER_BIT,EGL_RENDERABLE_TYPE,0x40,
            EGL_RED_SIZE,8,EGL_GREEN_SIZE,8,EGL_BLUE_SIZE,8,EGL_NONE};
        require(eglChooseConfig(display,attrs,0,configs,0,1,v,0)&&v[0]>0,"config");
        context=eglCreateContext(display,configs[0],EGL_NO_CONTEXT,new int[]{EGL_CONTEXT_CLIENT_VERSION,3,EGL_NONE},0);
        require(context!=EGL_NO_CONTEXT,"context");
        scratch=eglCreatePbufferSurface(display,configs[0],new int[]{EGL_WIDTH,1,EGL_HEIGHT,1,EGL_NONE},0);
        require(scratch!=EGL_NO_SURFACE&&eglMakeCurrent(display,scratch,scratch,context),"offscreen");
    }
    private static void require(boolean ok,String where){
        if(!ok)throw new IllegalStateException(where+" EGL 0x"+Integer.toHexString(eglGetError()));
    }
    private static void check(String where){
        int e=glGetError();
        if(e!=0)throw new IllegalStateException(where+" GL 0x"+Integer.toHexString(e));
    }
    private void thread(){
        if(owner!=Thread.currentThread()||closed)throw new IllegalStateException("导出线程已切换或结束");
    }
    private void bind(int unit,int target,int filter){
        glActiveTexture(GL_TEXTURE0+unit);glBindTexture(target,tex[unit]);
        glTexParameteri(target,GL_TEXTURE_MIN_FILTER,filter);glTexParameteri(target,GL_TEXTURE_MAG_FILTER,filter);
        glTexParameteri(target,GL_TEXTURE_WRAP_S,GL_CLAMP_TO_EDGE);glTexParameteri(target,GL_TEXTURE_WRAP_T,GL_CLAMP_TO_EDGE);
        if(target==GL_TEXTURE_3D)glTexParameteri(target,GL_TEXTURE_WRAP_R,GL_CLAMP_TO_EDGE);
    }
    private static int shader(int type,String text){
        int id=glCreateShader(type);glShaderSource(id,text);glCompileShader(id);
        int[] ok={0};glGetShaderiv(id,GL_COMPILE_STATUS,ok,0);
        if(ok[0]==0)throw new IllegalStateException("导出着色器 "+glGetShaderInfoLog(id));
        return id;
    }
    private int createProgram(boolean external){
        String src="#version 300 es\n"+(external?"#extension GL_OES_EGL_image_external_essl3 : require\n":"")+
            HEAD+(external?OES:DIRECT+(bt2020?DIRECT_2020:DIRECT_709))+(apply?APPLY+PACK:external?
                "vec3 resultAt(ivec2 p){return sourceRGB(p);}"+PACK:COPY);
        int vs=shader(GL_VERTEX_SHADER,VS),fs=shader(GL_FRAGMENT_SHADER,src);
        int pr=glCreateProgram();glAttachShader(pr,vs);glAttachShader(pr,fs);glLinkProgram(pr);
        glDeleteShader(vs);glDeleteShader(fs);
        int[] ok={0};glGetProgramiv(pr,GL_LINK_STATUS,ok,0);
        if(ok[0]==0)throw new IllegalStateException(glGetProgramInfoLog(pr));
        glUseProgram(pr);
        glUniform1i(glGetUniformLocation(pr,"rows"),h);
        if(apply)glUniform1i(glGetUniformLocation(pr,"cube"),2);
        if(external){
            glUniform1i(glGetUniformLocation(pr,"video"),3);
            glUniform2f(glGetUniformLocation(pr,"invSize"),1f/w,1f/h);
            transformLoc=glGetUniformLocation(pr,"transform");
        }else{
            glUniform1i(glGetUniformLocation(pr,"planeY"),0);
            glUniform1i(glGetUniformLocation(pr,"planeUV"),1);
        }
        check("配置导出着色器");
        return pr;
    }
    private void plane(ByteBuffer src,int stride,int unit){
        int bytes=unit==0?2:4,cols=w>>unit,rows=h>>unit;
        if(src==null||!src.isDirect()||stride<cols*bytes||stride%bytes!=0||
            src.remaining()<(long)(rows-1)*stride+cols*bytes)
            throw new IllegalArgumentException((unit==0?"Y":"CbCr")+" 平面尺寸或跨度异常");
        glActiveTexture(GL_TEXTURE0+unit);
        glPixelStorei(GL_UNPACK_ROW_LENGTH,stride/bytes);
        glTexSubImage2D(GL_TEXTURE_2D,0,0,0,cols,rows,unit==0?GL_RED_INTEGER:GL_RG_INTEGER,
            GL_UNSIGNED_SHORT,src.duplicate());
    }
    void render(ByteBuffer y,int yStride,ByteBuffer uv,int uvStride,ByteBuffer dst)throws Exception{
        thread();
        if(directProgram==0){
            bind(0,GL_TEXTURE_2D,GL_NEAREST);glTexStorage2D(GL_TEXTURE_2D,1,GL_R16UI,w,h);
            bind(1,GL_TEXTURE_2D,GL_NEAREST);glTexStorage2D(GL_TEXTURE_2D,1,GL_RG16UI,w/2,h/2);
            directProgram=createProgram(false);
        }
        glUseProgram(directProgram);
        try{plane(y,yStride,0);plane(uv,uvStride,1);}
        finally{glPixelStorei(GL_UNPACK_ROW_LENGTH,0);}
        check("上传 P010");
        read(dst);
    }
    Surface surface()throws Exception{
        thread();
        if(decoderSurface==null){
            bind(3,GL_TEXTURE_EXTERNAL_OES,GL_NEAREST);
            externalProgram=createProgram(true);
            texture=new SurfaceTexture(tex[3]);texture.setDefaultBufferSize(w,h);
            callbacks=new HandlerThread("Export frame ready");callbacks.start();
            texture.setOnFrameAvailableListener(t->{if(!closed)available.release();},new Handler(callbacks.getLooper()));
            decoderSurface=new Surface(texture);
        }
        return decoderSurface;
    }
    /** One releaseOutputBuffer(index,true) followed by one read. Never reuse
     * an earlier frame on timeout or silently drop coalesced notifications. */
    void renderSurface(ByteBuffer dst)throws Exception{
        thread();
        if(Build.VERSION.SDK_INT<33)throw new IllegalStateException("此系统无法核验解码 Surface 色彩空间");
        if(texture==null)throw new IllegalStateException("解码 Surface 尚未创建");
        if(!available.tryAcquire(2500,TimeUnit.MILLISECONDS))throw new TimeoutException("等待解码画面超时");
        if(available.drainPermits()!=0)throw new IllegalStateException("解码画面未逐帧交付");
        glUseProgram(externalProgram);glActiveTexture(GL_TEXTURE3);
        glBindTexture(GL_TEXTURE_EXTERNAL_OES,tex[3]);
        texture.updateTexImage();texture.getTransformMatrix(matrix);
        frameTime=texture.getTimestamp();color=texture.getDataSpace();
        int standard=DataSpace.getStandard(color),range=DataSpace.getRange(color);
        // OES has already performed Y'CbCr conversion. RF-Log needs an explicit
        // BT.2020 full-range Surface here; guessing 709 would leave a color cast.
        if(bt2020?(standard!=DataSpace.STANDARD_BT2020||range!=DataSpace.RANGE_FULL):
                ((standard!=0&&standard!=DataSpace.STANDARD_BT709)||(range!=0&&range!=DataSpace.RANGE_FULL)))
            throw new IllegalStateException("解码 Surface 未确认全范围 "+(bt2020?"BT.2020":"BT.709")+"，DataSpace="+color);
        glUniformMatrix4fv(transformLoc,1,false,matrix,0);check("更新解码帧");
        read(dst);
    }
    long lastSurfaceTimestampNs(){return frameTime;}
    int lastSurfaceDataSpace(){return color;}
    private void read(ByteBuffer dst){
        if(dst==null||!dst.isDirect()||dst.isReadOnly()||dst.capacity()<frameBytes)
            throw new IllegalArgumentException("P010 输出缓冲区不可写或长度不足");
        dst.clear();dst.limit(frameBytes);
        glDrawArrays(GL_TRIANGLES,0,3);
        glReadPixels(0,0,w/2,h*3/2,GL_RGBA,GL_UNSIGNED_BYTE,dst);
        check("读取导出画面");
        dst.position(0);
    }
    @Override public void close(){
        if(closed)return;
        closed=true;
        if(texture!=null)texture.setOnFrameAvailableListener(null);
        if(decoderSurface!=null){decoderSurface.release();decoderSurface=null;}
        if(texture!=null){texture.release();texture=null;}
        if(callbacks!=null){callbacks.quitSafely();callbacks=null;}
        if(display!=EGL_NO_DISPLAY){
            if(context!=EGL_NO_CONTEXT&&context.equals(eglGetCurrentContext()))
                eglMakeCurrent(display,EGL_NO_SURFACE,EGL_NO_SURFACE,EGL_NO_CONTEXT);
            if(scratch!=EGL_NO_SURFACE)eglDestroySurface(display,scratch);
            if(context!=EGL_NO_CONTEXT)eglDestroyContext(display,context);
            eglTerminate(display);eglReleaseThread();
            display=EGL_NO_DISPLAY;context=EGL_NO_CONTEXT;scratch=EGL_NO_SURFACE;
        }
    }
}
