package lab.x200s.raw;

import android.graphics.SurfaceTexture;
import android.opengl.*;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import static android.opengl.EGL14.*;
import static android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES;
import static android.opengl.GLES30.*;

/** Separate display consumer. The camera can keep its ordinary preview stream;
 * if Log is recording, prefer a small second render of the actual Bayer signal.
 * Never pass this display's LUT or transformed pixels back to either producer. */
final class PortableMonitor implements AutoCloseable {
    private final SurfaceTexture texture; // Borrowed from the activity.
    private final Surface display; // Borrowed from PortableCamera.
    private final int angle;
    private final boolean front;
    private final LogProfile profile;
    private final Consumer<String> report;
    private final PlaybackLuts luts;
    private HandlerThread thread;
    private volatile Handler gl;
    private volatile boolean closed,failed,active,rawActive,rawFailed;
    private final AtomicBoolean pending=new AtomicBoolean();
    private long submittedAt;
    private int width,height;

    // GL looper only. The two input surfaces have independent buffer queues.
    private EGLDisplay egl=EGL_NO_DISPLAY;
    private EGLContext context=EGL_NO_CONTEXT;
    private EGLSurface window=EGL_NO_SURFACE;
    private SurfaceTexture camera,raw,last;
    private Surface cameraInput,rawInput;
    private final int[] names=new int[3];
    private final int[] viewport=new int[2];
    private final float[] transform=new float[16];
    private int matrixLoc,rawLoc,lookLoc;
    private PlaybackLuts.Look loaded;

    PortableMonitor(SurfaceTexture texture,Surface display,int angle,boolean front,
                    LogProfile profile,int look,Consumer<String> report){
        this.texture=texture;this.display=display;this.angle=angle;this.front=front;
        this.profile=profile;this.report=report;
        luts=new PlaybackLuts(LogMonitor::playbackLut,this::redraw,e->fail("LUT 生成失败"));
        look(look);
    }
    void look(int id){
        if(!closed&&!failed)luts.setLook(profile,id>=0&&id<LookCatalog.NAMES.length?id:0,0);
    }
    boolean available(){return active&&!closed&&!failed;}
    boolean rawActive(){return available()&&rawActive&&!rawFailed;}
    private void fail(String reason){
        if(closed||failed)return;
        failed=true;
        report.accept(reason+" · 下次取景将使用原色");
    }
    private void redraw(){
        Handler dest=gl;
        if(available()&&dest!=null)dest.post(()->{if(last!=null&&available())draw(last,false);});
    }
    // Only used while changing camera streams. Never wait on the UI thread.
    private void run(Runnable job){
        FutureTask<Void> task=new FutureTask<>(job,null);
        if(!gl.post(task))throw new IllegalStateException("取景线程已退出");
        boolean interrupted=false;
        try{
            for(;;)try{task.get();return;}
            catch(InterruptedException ex){interrupted=true;}
        }catch(java.util.concurrent.ExecutionException e){throw new IllegalStateException(e.getCause());}
        finally{if(interrupted)Thread.currentThread().interrupt();}
    }
    Surface prepare(int w,int h){
        if(!closed&&!failed)try{
            if(gl==null){
                thread=new HandlerThread("Portable LUT");thread.start();
                gl=new Handler(thread.getLooper());
            }
            if(!active||width!=w||height!=h){
                run(()->{
                    releaseGl();width=w;height=h;
                    texture.setDefaultBufferSize(angle%180==0?w:h,angle%180==0?h:w);
                    init();
                });
                active=true;
            }
            if(available())return cameraInput;
        }catch(RuntimeException|LinkageError|OutOfMemoryError e){fail("设备无法启动 LUT 取景");}
        close();
        texture.setDefaultBufferSize(w,h);
        return display;
    }
    boolean bypass(String reason){
        if(closed)return false;
        close();
        report.accept("镜头不接受 LUT 取景 · 改用原色 · "+reason);
        return true;
    }
    Surface beginRaw(int w,int h){
        if(profile==null||!available())return null;
        rawFailed=rawActive=false;pending.set(false);
        run(()->{
            releaseRaw();raw=input(names[1],w,h);
            rawInput=new Surface(raw);
        });
        return rawInput;
    }
    boolean canSubmitRaw(long ns){
        if(!available()||rawFailed)return false;
        if(!pending.compareAndSet(false,true)){
            // Never stall the recorder if a driver stops delivering monitor
            // callbacks. Let the independent SDR camera stream be shown again.
            if(ns-submittedAt>1_000_000_000L&&pending.get())rawError();
            return false;
        }
        submittedAt=ns;
        rawActive=true;return true;
    }
    void rawError(){
        if(closed||rawFailed)return;
        rawFailed=true;rawActive=false;
        report.accept("Log 原帧监看不可用 · 双路回到 SDR 取景，单路暂停取景");
    }
    void endRaw(){
        rawActive=false;
        if(!closed&&gl!=null)run(this::releaseRaw);
        pending.set(false);
    }
    private static void require(boolean ok){if(!ok)throw new IllegalStateException("预览图形设备异常");}
    private static int compile(int kind,String code){
        int shader=glCreateShader(kind);
        glShaderSource(shader,code);glCompileShader(shader);
        int[] value=new int[1];glGetShaderiv(shader,GL_COMPILE_STATUS,value,0);
        require(value[0]!=0);return shader;
    }
    private static void sampling(int target){
        glTexParameteri(target,GL_TEXTURE_MIN_FILTER,GL_LINEAR);
        glTexParameteri(target,GL_TEXTURE_MAG_FILTER,GL_LINEAR);
        glTexParameteri(target,GL_TEXTURE_WRAP_S,GL_CLAMP_TO_EDGE);
        glTexParameteri(target,GL_TEXTURE_WRAP_T,GL_CLAMP_TO_EDGE);
        if(target==GL_TEXTURE_3D)glTexParameteri(target,GL_TEXTURE_WRAP_R,GL_CLAMP_TO_EDGE);
    }
    private SurfaceTexture input(int name,int w,int h){
        glActiveTexture(GL_TEXTURE0);glBindTexture(GL_TEXTURE_EXTERNAL_OES,name);
        sampling(GL_TEXTURE_EXTERNAL_OES);
        SurfaceTexture source=new SurfaceTexture(name);
        source.setDefaultBufferSize(w,h);
        source.setOnFrameAvailableListener(s->{if(s==camera||s==raw)draw(s,true);},gl);
        return source;
    }
    private void init(){
        int[] v=new int[2];
        egl=eglGetDisplay(EGL_DEFAULT_DISPLAY);
        require(egl!=EGL_NO_DISPLAY&&eglInitialize(egl,v,0,v,1));
        int[] attrs={EGL_SURFACE_TYPE,EGL_WINDOW_BIT,EGL_RENDERABLE_TYPE,0x40,
            EGL_RED_SIZE,8,EGL_GREEN_SIZE,8,EGL_BLUE_SIZE,8,EGL_ALPHA_SIZE,8,EGL_NONE};
        EGLConfig[] config=new EGLConfig[1];
        require(eglChooseConfig(egl,attrs,0,config,0,1,v,0)&&v[0]>0);
        context=eglCreateContext(egl,config[0],EGL_NO_CONTEXT,new int[]{EGL_CONTEXT_CLIENT_VERSION,3,EGL_NONE},0);
        require(context!=EGL_NO_CONTEXT);
        window=eglCreateWindowSurface(egl,config[0],display,new int[]{EGL_NONE},0);
        require(window!=EGL_NO_SURFACE&&eglMakeCurrent(egl,window,window,context));
        glDisable(GL_BLEND);glDisable(GL_DITHER);
        int vs=compile(GL_VERTEX_SHADER,PortableMonitorShader.vertex(angle,front));
        int fs=compile(GL_FRAGMENT_SHADER,PortableMonitorShader.fragment(profile));
        int program=glCreateProgram();
        glAttachShader(program,vs);glAttachShader(program,fs);glLinkProgram(program);
        glGetProgramiv(program,GL_LINK_STATUS,v,0);require(v[0]!=0);
        glDeleteShader(vs);glDeleteShader(fs);glUseProgram(program);
        matrixLoc=glGetUniformLocation(program,"transform");
        rawLoc=glGetUniformLocation(program,"fromLog");
        lookLoc=glGetUniformLocation(program,"applyLook");
        glUniform1i(glGetUniformLocation(program,"video"),0);
        glUniform1i(glGetUniformLocation(program,"cube"),1);
        glGenTextures(3,names,0);
        glActiveTexture(GL_TEXTURE1);glBindTexture(GL_TEXTURE_3D,names[2]);
        sampling(GL_TEXTURE_3D);glTexStorage3D(GL_TEXTURE_3D,1,GL_RGBA8,33,33,33);
        camera=input(names[0],width,height);cameraInput=new Surface(camera);
        require(glGetError()==GL_NO_ERROR);
    }
    private void draw(SurfaceTexture src,boolean fresh){
        boolean log=src==raw;
        try{
            // Always drain both inputs. A paused/failed monitor must not cause
            // Camera2 to stall while a movie is in progress.
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_EXTERNAL_OES,names[log?1:0]);
            if(fresh)src.updateTexImage();
            if(!available()||log!=rawActive())return;
            last=src;
            PlaybackLuts.Look next=luts.current();
            if(next!=null&&next!=loaded){
                if(next.index!=0){
                    glActiveTexture(GL_TEXTURE1);
                    glTexSubImage3D(GL_TEXTURE_3D,0,0,0,0,33,33,33,GL_RGBA,GL_UNSIGNED_BYTE,next.bytes.duplicate());
                    glActiveTexture(GL_TEXTURE0);
                }
                glUniform1i(lookLoc,next.index==0?0:1);
                loaded=next;
            }
            src.getTransformMatrix(transform);
            glUniformMatrix4fv(matrixLoc,1,false,transform,0);
            glUniform1i(rawLoc,log?1:0);
            // TextureView may resize for system bars or multi-window while the
            // camera continues producing identically sized source frames.
            require(eglQuerySurface(egl,window,EGL_WIDTH,viewport,0)&&
                    eglQuerySurface(egl,window,EGL_HEIGHT,viewport,1));
            glViewport(0,0,viewport[0],viewport[1]);
            glDrawArrays(GL_TRIANGLES,0,3);
            require(glGetError()==GL_NO_ERROR&&eglSwapBuffers(egl,window));
        }catch(RuntimeException|LinkageError|OutOfMemoryError e){
            if(log)rawError();else fail("LUT 取景中断");
        }finally{if(log&&fresh)pending.set(false);}
    }
    private void releaseRaw(){
        if(last==raw)last=null;
        if(rawInput!=null){rawInput.release();rawInput=null;}
        if(raw!=null){raw.setOnFrameAvailableListener(null);raw.release();raw=null;}
    }
    private void releaseGl(){
        last=null;loaded=null;
        releaseRaw();
        if(cameraInput!=null){cameraInput.release();cameraInput=null;}
        if(camera!=null){camera.setOnFrameAvailableListener(null);camera.release();camera=null;}
        if(egl!=EGL_NO_DISPLAY){
            eglMakeCurrent(egl,EGL_NO_SURFACE,EGL_NO_SURFACE,EGL_NO_CONTEXT);
            if(window!=EGL_NO_SURFACE)eglDestroySurface(egl,window);
            if(context!=EGL_NO_CONTEXT)eglDestroyContext(egl,context);
            eglTerminate(egl);eglReleaseThread();
            egl=EGL_NO_DISPLAY;window=EGL_NO_SURFACE;context=EGL_NO_CONTEXT;
        }
    }
    @Override public void close(){
        if(closed)return;
        closed=true;active=false;rawActive=false;luts.close();
        try{if(gl!=null)run(this::releaseGl);}
        catch(RuntimeException|LinkageError ignored){}
        finally{if(thread!=null)thread.quitSafely();gl=null;thread=null;}
    }
}
