package lab.x200s.raw;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.params.BlackLevelPattern;
import android.media.Image;
import android.opengl.*;
import android.util.Size;
import android.view.Surface;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.List;
import static android.hardware.camera2.CameraCharacteristics.*;
import static android.opengl.EGL14.*;
import static android.opengl.GLES30.*;

/** One camera-worker EGL context. Both the recorder Surface and each Image are borrowed.
 * RAW plane -> integer texture -> scene-linear camera RGB -> Log RGB -> 8-bit Surface.
 * This path never receives the camera's processed SDR stream. */
final class PortableLog implements AutoCloseable {
    private final int format,width,height,bits,cfa,white;
    private final CameraCharacteristics info;
    private final PortableColor camera=new PortableColor();
    boolean usedNeutral,usedForward;
    private final PortableLogShader crop;
    private final LogProfile profile;
    private final float[] black,gain=new float[4],color=new float[9];
    private int blackLoc,gainLoc,headLoc,colorLoc;
    private long firstNs=-1,lastNs=-1,startNs;
    private EGLDisplay egl=EGL_NO_DISPLAY;
    private EGLContext context=EGL_NO_CONTEXT;
    private EGLSurface window=EGL_NO_SURFACE;
    private EGLConfig config;
    private EGLSurface preview=EGL_NO_SURFACE;
    private PortableMonitor monitor;
    private int outWidth,outHeight,divider,originLoc;
    private long lastPreview;
    private static final int EGL_RECORDABLE_ANDROID=0x3142;

    private static int depth(int format){
        switch(format){
            case ImageFormat.RAW_SENSOR:return 16;
            case ImageFormat.RAW10:return 10;
            case ImageFormat.RAW12:return 12;
            default:return 0;
        }
    }
    private static float[] levels(BlackLevelPattern pattern){
        int[] b=new int[4];pattern.copyTo(b,0);
        return new float[]{b[0],b[1],b[2],b[3]};
    }
    // Call on a format and size already present in this lens's stream map.
    static boolean supports(CameraCharacteristics info,int format,int width,int height){
        if(info==null||width<8||height<8||depth(format)==0||
            (format!=ImageFormat.RAW_SENSOR&&((width&3)!=0||(height&1)!=0)))return false;
        try{
            Integer cfa=info.get(SENSOR_INFO_COLOR_FILTER_ARRANGEMENT);
            BlackLevelPattern black=info.get(SENSOR_BLACK_LEVEL_PATTERN);
            Integer white=info.get(SENSOR_INFO_WHITE_LEVEL);
            if(cfa==null||cfa<0||cfa>3)return false;
            List<CaptureResult.Key<?>> keys=info.getAvailableCaptureResultKeys();
            if(keys==null||!PortableColor.supports(info,keys))return false;
            // Packed modes can have lower white levels than the full sensor. Admit a
            // dynamic override only when advertised; render still checks every frame.
            int max=(1<<depth(format))-1;
            if(white==null||white<1||white>max){
                if(!keys.contains(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL))return false;
            }else max=white;
            if(keys.contains(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL))return true;
            if(black==null)return false;
            PackedBayer.checkLevels(depth(format),max,levels(black));
            return true;
        }catch(RuntimeException|IOException e){return false;}
    }

    PortableLog(Surface surface,CameraCharacteristics info,int format,int width,int height,
                int outWidth,int outHeight,int profile)throws IOException{
        if(!supports(info,format,width,height))throw new IOException("当前镜头缺少 Log 所需的 Bayer、黑白电平或色彩参数");
        if(surface==null||!surface.isValid()||profile<0||profile>=LogProfile.values().length)
            throw new IOException("Log 编码表面或曲线不可用");
        this.width=width;this.height=height;this.format=format;this.profile=LogProfile.values()[profile];
        bits=depth(format);cfa=info.get(SENSOR_INFO_COLOR_FILTER_ARRANGEMENT);
        this.info=info;
        Integer declared=info.get(SENSOR_INFO_WHITE_LEVEL);
        white=declared==null?0:declared;
        BlackLevelPattern pattern=info.get(SENSOR_BLACK_LEVEL_PATTERN);
        black=pattern==null?null:levels(pattern);
        Size full=info.get(SENSOR_INFO_PIXEL_ARRAY_SIZE);
        Rect active=info.get(SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE);
        // Active coordinates are defined in the full sensor pixel array, not in binned modes.
        if(full==null||full.getWidth()!=width||full.getHeight()!=height||active==null||
                active.left<0||active.top<0||active.right>width||active.bottom>height)
            active=new Rect(0,0,width,height);
        crop=new PortableLogShader(active.left,active.top,active.right,active.bottom,outWidth,outHeight);
        boolean ok=false;
        try{open(surface,outWidth,outHeight);ok=true;}finally{if(!ok)close();}
    }
    private static void require(boolean ok,String step)throws IOException{
        if(!ok)throw new IOException("Log "+step+" · EGL 0x"+Integer.toHexString(eglGetError()));
    }
    private static void checkGL(String step)throws IOException{
        int error=glGetError();
        if(error!=GL_NO_ERROR)throw new IOException("Log "+step+" · GLES 0x"+Integer.toHexString(error));
    }
    private static int shader(int type,String source)throws IOException{
        int shader=glCreateShader(type);
        glShaderSource(shader,source);glCompileShader(shader);
        int[] status=new int[1];glGetShaderiv(shader,GL_COMPILE_STATUS,status,0);
        if(status[0]==0)throw new IOException("Log 着色器编译失败 · "+glGetShaderInfoLog(shader));
        return shader;
    }
    private int textureWidth(){return bits==16?width:width*bits/8;}
    private void open(Surface surface,int w,int h)throws IOException{
        int[] v=new int[2];
        egl=eglGetDisplay(EGL_DEFAULT_DISPLAY);
        require(egl!=EGL_NO_DISPLAY&&eglInitialize(egl,v,0,v,1),"显示初始化失败");
        int[] attrs={EGL_SURFACE_TYPE,EGL_WINDOW_BIT,EGL_RENDERABLE_TYPE,0x40,
            EGL_RED_SIZE,8,EGL_GREEN_SIZE,8,EGL_BLUE_SIZE,8,EGL_ALPHA_SIZE,8,
            EGL_RECORDABLE_ANDROID,1,EGL_NONE};
        EGLConfig[] choice=new EGLConfig[1];
        require(eglChooseConfig(egl,attrs,0,choice,0,1,v,0)&&v[0]>0,"未匹配可录制的 GLES 3 配置");
        config=choice[0];outWidth=w;outHeight=h;
        context=eglCreateContext(egl,config,EGL_NO_CONTEXT,new int[]{EGL_CONTEXT_CLIENT_VERSION,3,EGL_NONE},0);
        require(context!=EGL_NO_CONTEXT,"创建图形上下文失败");
        window=eglCreateWindowSurface(egl,choice[0],surface,new int[]{EGL_NONE},0);
        require(window!=EGL_NO_SURFACE&&eglMakeCurrent(egl,window,window,context),"连接编码器失败");
        require(eglQuerySurface(egl,window,EGL_WIDTH,v,0)&&eglQuerySurface(egl,window,EGL_HEIGHT,v,1),"读取编码尺寸失败");
        if(v[0]!=w||v[1]!=h)throw new IOException("Log 编码表面尺寸不匹配");
        glGetIntegerv(GL_MAX_TEXTURE_SIZE,v,0);
        if(textureWidth()>v[0]||crop.rows>v[0])throw new IOException("RAW 超出 GPU 纹理上限，请调低 RAW 尺寸");
        int vert=shader(GL_VERTEX_SHADER,PortableLogShader.VERTEX);
        int frag=shader(GL_FRAGMENT_SHADER,PortableLogShader.fragment(bits,cfa,profile));
        int program=glCreateProgram();
        glAttachShader(program,vert);glAttachShader(program,frag);glLinkProgram(program);
        glGetProgramiv(program,GL_LINK_STATUS,v,0);
        if(v[0]==0)throw new IOException("Log 渲染程序链接失败 · "+glGetProgramInfoLog(program));
        glDeleteShader(vert);glDeleteShader(frag);
        glUseProgram(program);glDisable(GL_DITHER);glDisable(GL_BLEND);
        blackLoc=glGetUniformLocation(program,"black");gainLoc=glGetUniformLocation(program,"gain");
        colorLoc=glGetUniformLocation(program,"color");headLoc=glGetUniformLocation(program,"head");
        originLoc=glGetUniformLocation(program,"origin");
        glUniform3f(originLoc,crop.originX,crop.originY,crop.scale);
        glUniform1i(glGetUniformLocation(program,"raw"),0);
        glGenTextures(1,v,0);glActiveTexture(GL_TEXTURE0);glBindTexture(GL_TEXTURE_2D,v[0]);
        glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MIN_FILTER,GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MAG_FILTER,GL_NEAREST);
        glTexStorage2D(GL_TEXTURE_2D,1,bits==16?GL_R16UI:GL_R8UI,textureWidth(),crop.rows);
        glPixelStorei(GL_UNPACK_ALIGNMENT,1);glViewport(0,0,w,h);
        checkGL("准备纹理失败");
    }

    // Optional, lower-resolution second draw with exactly the encoder's curve,
    // WB, color transform and crop. The LUT belongs to the consumer, never here.
    void monitor(PortableMonitor target){
        if(target==null||!target.available())return;
        monitor=target;
        divider=Math.max(1,(Math.max(outWidth,outHeight)+959)/960);
        try{
            Surface input=target.beginRaw(outWidth/divider,outHeight/divider);
            if(input!=null)preview=eglCreateWindowSurface(egl,config,input,new int[]{EGL_NONE},0);
            if(preview==EGL_NO_SURFACE)target.rawError();
        }catch(RuntimeException|LinkageError|OutOfMemoryError e){target.rawError();}
    }
    private void previewFrame(long ns)throws IOException{
        if(preview==EGL_NO_SURFACE||(lastPreview!=0&&ns-lastPreview<30_000_000L)||!monitor.canSubmitRaw(ns))return;
        lastPreview=ns;
        boolean switched=false;
        try{
            switched=eglMakeCurrent(egl,preview,preview,context);
            if(!switched){monitor.rawError();return;}
            glViewport(0,0,outWidth/divider,outHeight/divider);
            glUniform3f(originLoc,crop.originX,crop.originY,crop.scale*divider);
            glDrawArrays(GL_TRIANGLES,0,3);
            if(glGetError()!=GL_NO_ERROR||!eglSwapBuffers(egl,preview))monitor.rawError();
        }catch(RuntimeException|LinkageError|OutOfMemoryError e){monitor.rawError();}
        finally{
            if(switched){
                // Never submit a subsequent master frame to a monitor surface
                // if a driver loses the encoder's context during a transition.
                require(eglMakeCurrent(egl,window,window,context),"恢复编码表面失败");
                glViewport(0,0,outWidth,outHeight);
                glUniform3f(originLoc,crop.originX,crop.originY,crop.scale);
            }
        }
    }

    private void calibrate(CaptureResult result)throws IOException{
        float[] b=result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL);
        Integer w=result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL);
        if(b==null)b=black;
        int max=w==null?white:w;
        PackedBayer.checkLevels(bits,max,b);
        camera.read(info,cfa,result);
        usedNeutral|=camera.wbSource.equals("SENSOR_NEUTRAL_COLOR_POINT");
        usedForward|=camera.ccmSource.startsWith("SENSOR_FORWARD_MATRIX");
        float[] g=camera.gains;
        for(int i=0;i<4;i++){
            float value=g[i];
            if(!(value>0f&&value<=64f))throw new IOException("RAW 白平衡异常");
            gain[i]=value/(max-b[i]);
        }
        RawColor.linearTransform(profile.matrix,camera.matrix,1f,color);
        glUniform4fv(blackLoc,1,b,0);glUniform4fv(gainLoc,1,gain,0);
        glUniform3f(headLoc,g[cfa],.5f*(g[cfa^1]+g[cfa^2]),g[cfa^3]);
        glUniformMatrix3fv(colorLoc,1,false,color,0);
    }

    void render(Image image,CaptureResult result)throws IOException{
        if(window==EGL_NO_SURFACE||image==null||result==null||image.getFormat()!=format||
            image.getWidth()!=width||image.getHeight()!=height)throw new IOException("RAW 录像画面不匹配");
        long ns=image.getTimestamp();
        Long metadata=result.get(CaptureResult.SENSOR_TIMESTAMP);
        if(metadata==null||metadata!=ns||ns<=lastNs)throw new IOException("RAW 与拍摄参数时间戳不匹配或未递增");
        Image.Plane[] planes=image.getPlanes();
        if(planes.length!=1||bits==16&&planes[0].getPixelStride()!=2)throw new IOException("RAW 平面布局错误");
        int stride=planes[0].getRowStride();
        ByteBuffer input=planes[0].getBuffer().duplicate();
        new PackedBayer(input,width,height,stride,bits); // Includes a possibly unpadded final row.
        if(!input.isDirect()||bits==16&&(stride&1)!=0)throw new IOException("RAW 缓冲区无法直接上传");
        calibrate(result);
        input.position(input.position()+stride*crop.top);
        glPixelStorei(GL_UNPACK_ROW_LENGTH,bits==16?stride/2:stride);
        glTexSubImage2D(GL_TEXTURE_2D,0,0,0,textureWidth(),crop.rows,GL_RED_INTEGER,
                        bits==16?GL_UNSIGNED_SHORT:GL_UNSIGNED_BYTE,input);
        glDrawArrays(GL_TRIANGLES,0,3);
        checkGL("RAW 转换失败");
        // Sensor timestamps can have a different epoch. Preserve capture intervals exactly,
        // including missed frames, on the monotonic time base used by Surface encoders.
        if(firstNs<0){firstNs=ns;startNs=System.nanoTime();}
        long pts=Math.addExact(startNs,ns-firstNs);
        require(EGLExt.eglPresentationTimeANDROID(egl,window,pts),"提交时间戳失败");
        require(eglSwapBuffers(egl,window),"提交画面失败");
        lastNs=ns;
        previewFrame(ns);
    }
    @Override public void close(){
        if(egl==EGL_NO_DISPLAY)return;
        if(context!=EGL_NO_CONTEXT)eglMakeCurrent(egl,EGL_NO_SURFACE,EGL_NO_SURFACE,EGL_NO_CONTEXT);
        if(preview!=EGL_NO_SURFACE){eglDestroySurface(egl,preview);preview=EGL_NO_SURFACE;}
        if(monitor!=null){
            try{monitor.endRaw();}catch(RuntimeException|LinkageError ignored){}
            monitor=null;
        }
        if(window!=EGL_NO_SURFACE)eglDestroySurface(egl,window);
        if(context!=EGL_NO_CONTEXT)eglDestroyContext(egl,context);
        eglTerminate(egl);eglReleaseThread();
        egl=EGL_NO_DISPLAY;window=EGL_NO_SURFACE;context=EGL_NO_CONTEXT;
    }
}
