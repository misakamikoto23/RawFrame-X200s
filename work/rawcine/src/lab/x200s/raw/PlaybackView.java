package lab.x200s.raw;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.opengl.GLSurfaceView;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;
import java.nio.ByteBuffer;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import lab.x200s.raw.PlaybackLuts.Look;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;
import static android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES;
import static android.opengl.GLES30.*;

/** The player owns the decoder; this view owns its output surface. Display
 * effects run after decoding and never change the MP4 or its metadata. */
final class PlaybackView extends GLSurfaceView implements GLSurfaceView.Renderer {
    interface Listener {
        void surfaceReady(Surface surface);
        void failure(String reason);
    }

    private static final String VS="#version 300 es\n"+
        "uniform mat4 transform;out highp vec2 uv;"+
        "void main(){vec2 p=vec2(float((gl_VertexID<<1)&2),float(gl_VertexID&2));"+
        "gl_Position=vec4(p*2.-1.,0.,1.);uv=(transform*vec4(p,0.,1.)).xy;}";
    private static final String FS="#version 300 es\n"+
        "#extension GL_OES_EGL_image_external_essl3 : require\n"+
        "precision highp float;in highp vec2 uv;uniform highp samplerExternalOES video;"+
        "uniform highp sampler3D cube;uniform bool applyLook;out vec4 outColor;"+
        "void main(){vec3 rgb=texture(video,uv).rgb;"+
        "if(applyLook){vec3 pt=(clamp(rgb,0.,1.)*(1023./32.)+.5)/33.;rgb=texture(cube,pt).rgb;}"+
        "outColor=vec4(rgb,1.);}";

    private final Handler ui=new Handler(Looper.getMainLooper());
    private final Listener listener;
    private final Object surfaceLock=new Object();
    private final PlaybackLuts luts=new PlaybackLuts(LogMonitor::playbackLut,this::requestRender,this::fail);
    private volatile boolean released,failed;
    private volatile Surface output;
    private SurfaceTexture consumer;
    private boolean newImage,hasImage;
    private final float[] transform=new float[16];
    private final int[] textures=new int[2];
    private int program,transformLoc,lookLoc;
    private Look loaded;

    PlaybackView(Context ctx,Listener listener){
        super(ctx);
        this.listener=listener;
        setEGLContextClientVersion(3);
        setEGLConfigChooser(8,8,8,8,0,0);
        setPreserveEGLContextOnPause(true);
        setRenderer(this);
        setRenderMode(RENDERMODE_WHEN_DIRTY);
    }

    void setLook(LogProfile profile,int look,int evTenths){
        if(!failed)luts.setLook(profile,look,evTenths);
    }
    /** Called on the UI thread after clearing the player's Surface. */
    void releaseVideo(){
        if(released)return;
        released=true;luts.close();
        discardSurface();
        // GL cleanup is deferred to a current context, or its destruction if paused.
        if(isAttachedToWindow())requestRender();
    }
    private void discardSurface(){
        synchronized(surfaceLock){
            if(consumer!=null)consumer.setOnFrameAvailableListener(null);
            if(output!=null){output.release();output=null;}
            if(consumer!=null){consumer.release();consumer=null;}
            newImage=false;hasImage=false;
        }
    }
    @Override protected void onDetachedFromWindow(){
        super.onDetachedFromWindow();
        discardSurface();
    }
    private void fail(Throwable e){
        if(failed||released)return;
        failed=true;
        String message=e.getMessage()==null?e.getClass().getSimpleName():e.getMessage();
        ui.post(()->{if(!released)listener.failure("回放监看失败 · "+message);});
    }
    private static void check(String op){
        int err=glGetError();
        if(err!=GL_NO_ERROR)throw new IllegalStateException(op+" 0x"+Integer.toHexString(err));
    }
    private static int compile(int type,String src){
        int id=glCreateShader(type);
        glShaderSource(id,src);glCompileShader(id);
        int[] ok={0};glGetShaderiv(id,GL_COMPILE_STATUS,ok,0);
        if(ok[0]==0){
            String message=glGetShaderInfoLog(id);glDeleteShader(id);
            throw new IllegalStateException(message);
        }
        return id;
    }
    private static void sampling(int target){
        glTexParameteri(target,GL_TEXTURE_MIN_FILTER,GL_LINEAR);
        glTexParameteri(target,GL_TEXTURE_MAG_FILTER,GL_LINEAR);
        glTexParameteri(target,GL_TEXTURE_WRAP_S,GL_CLAMP_TO_EDGE);
        glTexParameteri(target,GL_TEXTURE_WRAP_T,GL_CLAMP_TO_EDGE);
        if(target==GL_TEXTURE_3D)glTexParameteri(target,GL_TEXTURE_WRAP_R,GL_CLAMP_TO_EDGE);
    }
    @Override public void onSurfaceCreated(GL10 ignored,EGLConfig config){
        discardSurface();
        // Texture names from the previous EGL context are invalid here.
        loaded=null;program=0;textures[0]=textures[1]=0;
        if(released||failed)return;
        try{
            int vert=compile(GL_VERTEX_SHADER,VS),frag=compile(GL_FRAGMENT_SHADER,FS);
            program=glCreateProgram();
            glAttachShader(program,vert);glAttachShader(program,frag);glLinkProgram(program);
            glDeleteShader(vert);glDeleteShader(frag);
            int[] ok={0};glGetProgramiv(program,GL_LINK_STATUS,ok,0);
            if(ok[0]==0)throw new IllegalStateException(glGetProgramInfoLog(program));
            glUseProgram(program);
            glUniform1i(glGetUniformLocation(program,"video"),0);
            glUniform1i(glGetUniformLocation(program,"cube"),1);
            transformLoc=glGetUniformLocation(program,"transform");
            lookLoc=glGetUniformLocation(program,"applyLook");
            glDisable(GL_DITHER);glDisable(GL_BLEND);glClearColor(0,0,0,1);
            glGenTextures(2,textures,0);
            glActiveTexture(GL_TEXTURE1);glBindTexture(GL_TEXTURE_3D,textures[1]);
            sampling(GL_TEXTURE_3D);
            glTexStorage3D(GL_TEXTURE_3D,1,GL_RGBA8,33,33,33);
            glActiveTexture(GL_TEXTURE0);glBindTexture(GL_TEXTURE_EXTERNAL_OES,textures[0]);
            sampling(GL_TEXTURE_EXTERNAL_OES);
            check("OES / LUT");
            synchronized(surfaceLock){
                if(released)return;
                consumer=new SurfaceTexture(textures[0]);
                consumer.setOnFrameAvailableListener(this::frameAvailable,ui);
                Surface created=new Surface(consumer);
                output=created;
                ui.post(()->{
                    if(!released&&!failed&&created==output&&created.isValid())listener.surfaceReady(created);
                });
            }
        }catch(RuntimeException|LinkageError e){fail(e);}
    }
    private void frameAvailable(SurfaceTexture src){
        synchronized(surfaceLock){
            if(released||failed||src!=consumer)return;
            newImage=true;
        }
        requestRender();
    }
    @Override public void onSurfaceChanged(GL10 ignored,int w,int h){glViewport(0,0,w,h);}
    private void load(Look next){
        if(loaded==next)return;
        if(next.index!=0){
            ByteBuffer input=next.bytes.duplicate();
            input.clear();input.limit(33*33*33*4);
            glActiveTexture(GL_TEXTURE1);glBindTexture(GL_TEXTURE_3D,textures[1]);
            glTexSubImage3D(GL_TEXTURE_3D,0,0,0,0,33,33,33,GL_RGBA,GL_UNSIGNED_BYTE,input);
            glActiveTexture(GL_TEXTURE0);
        }
        glUniform1i(lookLoc,next.index==0?0:1);
        check("LUT");
        loaded=next;
    }
    @Override public void onDrawFrame(GL10 ignored){
        glClear(GL_COLOR_BUFFER_BIT);
        if(released||failed){
            if(program!=0){
                glUseProgram(0);glDeleteProgram(program);program=0;
                glDeleteTextures(2,textures,0);
            }
            return;
        }
        try{
            Look current=luts.current();
            if(current!=null)load(current);
            synchronized(surfaceLock){
                if(consumer==null||released)return;
                glActiveTexture(GL_TEXTURE0);
                glBindTexture(GL_TEXTURE_EXTERNAL_OES,textures[0]);
                if(newImage){
                    newImage=false;
                    consumer.updateTexImage();
                    consumer.getTransformMatrix(transform);
                    hasImage=true;
                }
                if(!hasImage||current==null)return;
                glUniformMatrix4fv(transformLoc,1,false,transform,0);
                glDrawArrays(GL_TRIANGLES,0,3);
                check("视频帧");
            }
        }catch(RuntimeException|LinkageError e){fail(e);}
    }
}

/** One ongoing LUT build and one replaceable request per player. Dragging
 * never queues intermediate stops. Gray and the last prepared look are instant.
 * Only the renderer uploads the selected, immutable data to its own GL context. */
final class PlaybackLuts implements AutoCloseable {
    interface Source { ByteBuffer build(LogProfile profile,int look,int evTenths); }
    static final class Look {
        final LogProfile profile;
        final int index,ev;
        final ByteBuffer bytes;
        Look(LogProfile p,int i,int ev,ByteBuffer bytes){
            profile=p;index=i;this.ev=ev;this.bytes=bytes;
        }
        boolean matches(LogProfile p,int i,int e){return p==profile&&i==index&&e==ev;}
    }
    private final ExecutorService worker=Executors.newSingleThreadExecutor(r->new Thread(r,"Playback LUT"));
    private final Source source;
    private final Runnable render;
    private final Consumer<Throwable> failure;
    private Look requested,lastLook;
    private boolean building,closed;
    private volatile Look selected;

    PlaybackLuts(Source source,Runnable render,Consumer<Throwable> failure){
        this.source=source;this.render=render;this.failure=failure;
    }
    Look current(){return selected;}
    void setLook(LogProfile profile,int look,int evTenths){
        if(profile==null)profile=LogProfile.SLOG3;
        int ev=look==0?0:LookCatalog.clampEv(evTenths);
        synchronized(this){
            if(closed||(requested!=null&&requested.matches(profile,look,ev)))return;
            if(look==0)requested=selected=new Look(profile,0,0,null);
            else if(lastLook!=null&&lastLook.matches(profile,look,ev))requested=selected=lastLook;
            else{
                requested=new Look(profile,look,ev,null);
                if(!building){building=true;worker.execute(this::buildLooks);}
                return;
            }
        }
        render.run();
    }
    private void buildLooks(){
        try{
            while(true){
                Look job;
                synchronized(this){
                    if(closed||requested==selected){building=false;return;}
                    job=requested;
                }
                ByteBuffer data=source.build(job.profile,job.index,job.ev);
                if(data==null||!data.isDirect()||data.capacity()<33*33*33*4)
                    throw new IllegalStateException("LUT 数据不完整");
                synchronized(this){
                    if(closed)return;
                    // Show progress during a continuous drag, but never restore
                    // a previous LUT over a changed style, curve or the original.
                    if(requested==selected||requested.index!=job.index||requested.profile!=job.profile)continue;
                    selected=lastLook=new Look(job.profile,job.index,job.ev,data);
                    if(requested.ev==job.ev)requested=selected;
                }
                render.run();
            }
        }catch(RuntimeException|LinkageError e){
            synchronized(this){if(closed)return;}
            close();failure.accept(e);
        }
    }
    @Override public synchronized void close(){
        closed=true;requested=selected=lastLook=null;worker.shutdownNow();
    }
}
