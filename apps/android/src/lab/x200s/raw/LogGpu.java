package lab.x200s.raw;

import android.hardware.camera2.*;
import android.hardware.camera2.params.*;
import android.media.Image;
import android.opengl.*;
import java.nio.*;
import org.json.*;
import static android.opengl.EGL14.*;
import static android.opengl.GLES30.*;
import static android.hardware.camera2.CameraCharacteristics.*;

/** Serial-worker EGL pipeline. Preview is a read-only tap, before submit;
 * a LUT or an overlay can never affect the encoded samples. */
final class LogGpu implements AutoCloseable {
    static final int WIDTH=3840,HEIGHT=2160;
    private static final int HALO=2,ROWS=HEIGHT+2*HALO;
    // At 30/24 Hz this selects every other sensor frame, with jitter tolerance.
    private static final long MONITOR_GAP_NS=52_000_000L;
    private static final String VS="#version 300 es\n"+
        "void main(){vec2 p=vec2(float((gl_VertexID<<1)&2),float(gl_VertexID&2));gl_Position=vec4(p*2.-1.,0.,1.);}";
    private EGLDisplay display=EGL_NO_DISPLAY;
    private EGLContext ctx=EGL_NO_CONTEXT;
    private EGLSurface surface=EGL_NO_SURFACE;
    private final int[] texture=new int[2],fbo=new int[1];
    private int program;
    private final int[] fixedBlack=new int[4];
    private final int fixedWhite,cfa;
    private static final String[] PATTERNS={"RGGB","GRBG","GBRG","BGGR"};
    private final SLog3 slog;
    private final float[] black=new float[4],wb=new float[4],ccm=new float[9];
    private final SLog3.Samples upload=new SLog3.Samples(),acquire=new SLog3.Samples(),
        read=new SLog3.Samples(),monitorTime=new SLog3.Samples();
    private int width,height,srcWidth,srcHeight,srcStride,skipBytes;
    private LogEncoder p010;
    private LogMonitor monitor;
    private RawBalance.Lock fixedBalance;
    private float[] fixedTrim;
    // Written by the same serial worker before each admitted frame.
    float manualEv=0f;
    boolean applyCard=true;
    float appliedCardEv;
    private float lastManualEv,lastEffectiveScale=1f;
    private ByteBuffer preview;
    private long last=-1,first=-1,lastMonitor=-1,started,lastWall;
    private long firstPresentationUs=-1,lastPresentationUs=-1;
    private int scheduledFrames;
    private int frames,previewCount,logicalWbFrames,logicalMatrixFrames,logicalColorFallbackFrames;
    final JSONObject stats=new JSONObject();

    LogGpu(CameraCharacteristics info,boolean sony){
        this(info,sony,LogProfile.SLOG3);
    }
    LogGpu(CameraCharacteristics info,boolean sony,LogProfile profile){
        slog=new SLog3(profile);
        Integer patternId=info.get(SENSOR_INFO_COLOR_FILTER_ARRANGEMENT);
        if(!sony||patternId==null||patternId<0||patternId>=PATTERNS.length)
            throw new IllegalArgumentException("Log 需要标准 Bayer 传感器，当前 CFA="+patternId);
        cfa=patternId;
        BlackLevelPattern pattern=info.get(SENSOR_BLACK_LEVEL_PATTERN);
        Integer white=info.get(SENSOR_INFO_WHITE_LEVEL);
        if(pattern==null||white==null)throw new IllegalArgumentException("缺少 RAW 黑白电平");
        pattern.copyTo(fixedBlack,0);fixedWhite=white;
    }
    void setMonitor(LogMonitor m){monitor=m;}
    void openP010(LogEncoder sink,boolean raw)throws Exception{
        if(!raw||sink==null)throw new IllegalArgumentException("Log 需要 RAW 和 10 位 P010 编码器");
        p010=sink;open(WIDTH,HEIGHT);
    }
    void openPreview()throws Exception{
        preview=ByteBuffer.allocateDirect(640*360*3).order(ByteOrder.LITTLE_ENDIAN);
        open(640,360);
    }
    private static void req(boolean ok,String step){
        if(!ok)throw new IllegalStateException(step+" EGL 0x"+Integer.toHexString(eglGetError()));
    }
    private static void check(String where){
        int e=glGetError();
        if(e!=GL_NO_ERROR)throw new IllegalStateException(where+" GL 0x"+Integer.toHexString(e));
    }
    private static int shader(int type,String source){
        int handle=glCreateShader(type);
        glShaderSource(handle,source);glCompileShader(handle);
        int[] success={0};glGetShaderiv(handle,GL_COMPILE_STATUS,success,0);
        if(success[0]==0)throw new IllegalStateException("Log GLSL "+glGetShaderInfoLog(handle));
        return handle;
    }
    private void open(int w,int h)throws Exception{
        if(display!=EGL_NO_DISPLAY)throw new IllegalStateException("EGL already open");
        width=w;height=h;
        int[] v=new int[2];
        display=eglGetDisplay(EGL_DEFAULT_DISPLAY);
        req(display!=EGL_NO_DISPLAY&&eglInitialize(display,v,0,v,1),"display");
        EGLConfig[] options=new EGLConfig[1];
        int[] attrs={EGL_SURFACE_TYPE,EGL_PBUFFER_BIT,EGL_RENDERABLE_TYPE,0x40,
            EGL_RED_SIZE,8,EGL_GREEN_SIZE,8,EGL_BLUE_SIZE,8,EGL_NONE};
        req(eglChooseConfig(display,attrs,0,options,0,1,v,0)&&v[0]>0,"config");
        ctx=eglCreateContext(display,options[0],EGL_NO_CONTEXT,new int[]{EGL_CONTEXT_CLIENT_VERSION,3,EGL_NONE},0);
        req(ctx!=EGL_NO_CONTEXT,"context");
        surface=eglCreatePbufferSurface(display,options[0],new int[]{EGL_WIDTH,1,EGL_HEIGHT,1,EGL_NONE},0);
        req(surface!=EGL_NO_SURFACE&&eglMakeCurrent(display,surface,surface,ctx),"offscreen");
        int vert=shader(GL_VERTEX_SHADER,VS);
        int frag=shader(GL_FRAGMENT_SHADER,slog.shader(p010==null,cfa));
        program=glCreateProgram();
        glAttachShader(program,vert);glAttachShader(program,frag);glLinkProgram(program);
        glGetProgramiv(program,GL_LINK_STATUS,v,0);
        if(v[0]==0)throw new IllegalStateException(glGetProgramInfoLog(program));
        glDeleteShader(vert);glDeleteShader(frag);
        glUseProgram(program);glDisable(GL_DITHER);glDisable(GL_BLEND);
        glGenTextures(2,texture,0);
        glActiveTexture(GL_TEXTURE1);glBindTexture(GL_TEXTURE_2D,texture[1]);
        glTexStorage2D(GL_TEXTURE_2D,1,GL_RGBA8,w/2,h*3/2);
        glGenFramebuffers(1,fbo,0);
        glBindFramebuffer(GL_FRAMEBUFFER,fbo[0]);
        glFramebufferTexture2D(GL_FRAMEBUFFER,GL_COLOR_ATTACHMENT0,GL_TEXTURE_2D,texture[1],0);
        if(glCheckFramebufferStatus(GL_FRAMEBUFFER)!=GL_FRAMEBUFFER_COMPLETE)
            throw new IllegalStateException("P010 FBO unavailable");
        glActiveTexture(GL_TEXTURE0);glBindTexture(GL_TEXTURE_2D,texture[0]);
        glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MIN_FILTER,GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MAG_FILTER,GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_WRAP_S,GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_WRAP_T,GL_CLAMP_TO_EDGE);
        glPixelStorei(GL_UNPACK_ALIGNMENT,2);glViewport(0,0,w/2,h*3/2);
        slog.init(program,stats);
        stats.put("gpu",glGetString(GL_RENDERER)).put("width",w).put("height",h)
            .put("transport","P010 LE packed RGBA8 byte pairs").put("sampleBits",10)
            .put("linearInput",PATTERNS[cfa]+(p010==null?" binned 4x4 center / 6x6":" directional green + bounded guided chroma"))
            .put("whiteAxisNormalized",true).put("sharpening",false)
            .put("cfa",cfa).put("bayer",PATTERNS[cfa]);
        check("Log init");
    }
    private void prepare(int w,int h,int stride)throws Exception{
        int x=(w-WIDTH)/2,y=(h-HEIGHT)/2;
        if(x<4||y<HALO||((x|y|w|h)&1)!=0||(w&3)!=0||stride<w*2||(stride&7)!=0)
            throw new IllegalArgumentException("不兼容的 Bayer 布局 "+w+"×"+h+" / "+stride);
        srcWidth=w;srcHeight=h;srcStride=stride;
        skipBytes=(y-HALO)*stride;
        // Upload only 2164 of 3072 rows. A horizontal texel holds four
        // neighboring sensor samples; odd/even site calibration stays distinct.
        glTexStorage2D(GL_TEXTURE_2D,1,GL_RGBA16UI,w/4,ROWS);
        glPixelStorei(GL_UNPACK_ROW_LENGTH,stride==w*2?0:stride/8);
        slog.origin(x,HALO);
        stats.put("cropX",x).put("cropY",y).put("rowStride",stride)
            .put("uploadRows",ROWS).put("uploadOffset",skipBytes);
    }
    void sensor(Image image,TotalCaptureResult result)throws Exception{
        sensor(image,result,null);
    }
    private boolean readGains(TotalCaptureResult result){
        if(result==null)return false;
        RggbChannelVector g=result.get(CaptureResult.COLOR_CORRECTION_GAINS);
        if(g==null)return false;
        // Camera2 green gains refer to even and odd sensor rows, for every CFA.
        for(int i=0;i<4;i++){
            float gain=i==cfa?g.getRed():i==(3-cfa)?g.getBlue():i<2?g.getGreenEven():g.getGreenOdd();
            if(!(gain>0)||!Float.isFinite(gain))return false;
            wb[i]=gain;
        }
        return true;
    }
    private boolean readMatrix(TotalCaptureResult result){
        if(result==null)return false;
        ColorSpaceTransform m=result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM);
        if(m==null)return false;
        boolean valid=false;
        for(int i=0;i<9;i++){
            float v=m.getElement(i/3,i%3).floatValue();
            if(!Float.isFinite(v))return false;
            valid|=v!=0;ccm[i]=v;
        }
        return valid&&RawColor.normalize(ccm);
    }
    /** result describes the selected sensor. logical is its optional parent
     * result for the same capture, used only if the vendor omits WB or CCM. */
    void sensor(Image image,TotalCaptureResult result,TotalCaptureResult logical)throws Exception{
        sensor(image,result,logical,-1L);
    }
    /** Non-negative playbackUs is clip-relative, including any missed time slots.
     * Negative values retain the original sensor-relative timing. */
    void sensor(Image image,TotalCaptureResult result,TotalCaptureResult logical,long playbackUs)throws Exception{
        long stamp=image.getTimestamp();
        if(result==null)throw new IllegalArgumentException("缺少镜头的 RAW 拍摄结果");
        if(frames>0&&stamp<=last)throw new IllegalArgumentException("RAW 时间戳未递增");
        if(p010==null&&frames>0&&stamp-last<MONITOR_GAP_NS)return;
        long t0=SLog3.now();
        if(frames==0){first=stamp;started=t0;}
        long presentationUs=playbackUs>=0?playbackUs:(stamp-first)/1000L;
        if(p010!=null&&(presentationUs<=lastPresentationUs||presentationUs>Long.MAX_VALUE-1_000_000L))
            throw new IllegalArgumentException("视频播放时间戳无效或未递增");
        int w=image.getWidth(),h=image.getHeight();
        Image.Plane plane=image.getPlanes()[0];
        if(image.getFormat()!=android.graphics.ImageFormat.RAW_SENSOR||plane.getPixelStride()!=2)
            throw new IllegalArgumentException("需要 16 位 Bayer RAW_SENSOR");
        if(frames==0)prepare(w,h,plane.getRowStride());
        if(w!=srcWidth||h!=srcHeight||plane.getRowStride()!=srcStride)
            throw new IllegalStateException("录制中 RAW 尺寸发生变化");
        RawBalance balance=monitor==null?null:monitor.balance;
        RawBalance.Lock previousBalance=fixedBalance;
        float[] previousTrim=fixedTrim;
        // Keep the shot independent of later preview controls, including during shutdown.
        if(balance!=null&&(p010==null||frames==0)){
            fixedBalance=balance.get(cfa);fixedTrim=balance.trim;
        }
        boolean sample=p010==null&&balance!=null&&balance.waiting();
        if(fixedBalance==null||sample){
            boolean fallbackGains=!readGains(result),fallbackMatrix=!readMatrix(result);
            if(fallbackGains||fallbackMatrix){
                if(logical==null||logical.getFrameNumber()!=result.getFrameNumber()||
                   (fallbackGains&&!readGains(logical))||(fallbackMatrix&&!readMatrix(logical)))
                    throw new IllegalArgumentException("当前帧缺少有效颜色矩阵或白平衡");
                if(fallbackGains)logicalWbFrames++;
                if(fallbackMatrix)logicalMatrixFrames++;
                logicalColorFallbackFrames++;
            }
        }
        Integer white=result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL);
        float[] dyn=result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL);
        if(white==null||white<=0)white=fixedWhite;
        for(int i=0;i<4;i++)black[i]=dyn!=null&&dyn.length==4&&dyn[i]>=0&&dyn[i]<white?dyn[i]:fixedBlack[i];
        ByteBuffer full=plane.getBuffer();
        int cropX=(w-WIDTH)/2,cropY=(h-HEIGHT)/2;
        if(sample){
            balance.sample(full,srcStride,cropX,cropY,cfa,black,white,wb,ccm);
            fixedBalance=balance.get(cfa);
        }
        if(fixedBalance!=null)fixedBalance.copyTo(wb,ccm);
        if(fixedTrim!=null)RawBalance.combine(fixedTrim,ccm);
        boolean useCard=applyCard&&fixedBalance!=null&&fixedBalance.exposureLocked;
        float scale=useCard?fixedBalance.inputScale:1f;
        appliedCardEv=useCard?fixedBalance.exposureEv:0f;
        float ev=manualEv,effective=RawColor.effectiveScale(scale,ev);
        slog.uniforms(black,white,wb,ccm,cfa,effective);
        if(frames==0)stats.put("manualLogEv",ev).put("effectiveInputScale",effective);
        lastManualEv=ev;lastEffectiveScale=effective;
        if(frames==0||previousBalance!=fixedBalance||previousTrim!=fixedTrim){
            boolean calibrated=fixedBalance!=null&&fixedBalance.exposureLocked;
            stats.put("black",new JSONArray(black)).put("white",white).put("siteGains",new JSONArray(wb))
                .put("grayCardLock",fixedBalance!=null)
                .put("grayCardExposureLock",calibrated)
                .put("grayCardGreenBeforeScale",fixedBalance==null?JSONObject.NULL:fixedBalance.green)
                .put("grayCardTarget",calibrated?.18:JSONObject.NULL)
                .put("grayCardExposureEv",calibrated?fixedBalance.exposureEv:0f)
                .put("inputScale",scale).put("sceneCalibrated",calibrated)
                .put("sceneCalibrationMethod",calibrated?"single 18% gray, linear gain after RAW highlight protection":"none")
                .put("userCcmRowMajor",fixedTrim==null?JSONObject.NULL:new JSONArray(fixedTrim))
                .put("matrixColumnMajor",new JSONArray(ccm));
        }
        ByteBuffer src=full.duplicate();
        if(src.remaining()<skipBytes+(ROWS-1)*srcStride+w*2)throw new IllegalArgumentException("RAW 数据不完整");
        src.position(src.position()+skipBytes);
        glTexSubImage2D(GL_TEXTURE_2D,0,0,0,w/4,ROWS,GL_RGBA_INTEGER,GL_UNSIGNED_SHORT,src);
        long t1=SLog3.now();upload.add(t1-t0);
        glDrawArrays(GL_TRIANGLES,0,3);
        long t2=SLog3.now();
        ByteBuffer out=p010==null?preview:p010.acquireP010();
        int bytes=width*height*3;
        if(!out.isDirect()||out.capacity()<bytes)throw new IllegalStateException("P010 缓冲区尺寸错误");
        out.clear();out.limit(bytes);
        long t3=SLog3.now();acquire.add(t3-t2);
        glReadPixels(0,0,width/2,height*3/2,GL_RGBA,GL_UNSIGNED_BYTE,out);
        check("P010 readback");
        long t4=SLog3.now();read.add(t4-t3);
        if(monitor!=null&&(lastMonitor<0||stamp-lastMonitor>=MONITOR_GAP_NS)){
            out.position(0);
            monitor.push(out.asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN),width,height,
                full,srcStride,cropX,cropY,cfa,black,white,slog.profile);
            monitorTime.add(SLog3.now()-t4);
            lastMonitor=stamp;previewCount++;
        }
        if(p010!=null){
            p010.submitP010(1_000_000L+presentationUs);
            if(firstPresentationUs<0)firstPresentationUs=presentationUs;
            lastPresentationUs=presentationUs;
            if(playbackUs>=0)scheduledFrames++;
        }
        last=stamp;frames++;lastWall=SLog3.now();
    }
    JSONObject report()throws Exception{
        return stats.put("frames",frames).put("wallFps",lastWall>started?(frames-1)*1e9/(lastWall-started):0)
            .put("manualLogEvLast",lastManualEv).put("effectiveInputScaleLast",lastEffectiveScale)
            // Only GPU-admitted sensor frames appear here; the capture session may run faster.
            .put("sensorFps",frames>1&&last>first?(frames-1)*1e9/(last-first):0)
            .put("sensorFpsBasis","selected RAW frames over sensor timestamps")
            .put("presentationFps",lastPresentationUs>firstPresentationUs?
                (frames-1)*1e6/(lastPresentationUs-firstPresentationUs):0)
            .put("presentationFpsBasis","submitted video frames over encoder PTS including empty slots")
            .put("scheduledFrames",scheduledFrames)
            .put("firstPresentationUs",firstPresentationUs).put("lastPresentationUs",lastPresentationUs)
            .put("wbFrames",frames).put("matrixFrames",frames)
            .put("logicalColorFallbackFrames",logicalColorFallbackFrames)
            .put("logicalWbFrames",logicalWbFrames).put("logicalMatrixFrames",logicalMatrixFrames)
            .put("uploadWall",upload.report()).put("codecAcquireWall",acquire.report())
            .put("readbackWall",read.report()).put("monitorPushWall",monitorTime.report())
            .put("monitorPushes",previewCount);
    }
    @Override public void close(){
        if(display==EGL_NO_DISPLAY)return;
        eglMakeCurrent(display,EGL_NO_SURFACE,EGL_NO_SURFACE,EGL_NO_CONTEXT);
        if(surface!=EGL_NO_SURFACE)eglDestroySurface(display,surface);
        if(ctx!=EGL_NO_CONTEXT)eglDestroyContext(display,ctx);
        eglTerminate(display);eglReleaseThread();
        display=EGL_NO_DISPLAY;ctx=EGL_NO_CONTEXT;surface=EGL_NO_SURFACE;
        p010=null;preview=null;monitor=null;
    }
}
