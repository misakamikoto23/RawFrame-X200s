package lab.x200s.duet;

import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.os.SystemClock;
import android.view.Surface;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.TimeoutException;

import static android.opengl.EGL14.*;
import static android.opengl.GLES20.*;

/** Reproducible 4K15 fusion fixture. Coordinates are fractions of the main frame. */
final class FusionChart implements AutoCloseable {
    private static final int FRAMES = 24, FPS = 15;
    private static final long FIRST_US = 2_000_000L, OFFSET_US = 33_000L;
    private static final String VERTEX =
            "attribute vec2 xy; void main(){ gl_Position=vec4(xy,0.,1.); }";
    // Scene-linear intensities, then exposure and display encoding. The white panel is
    // clipped on main. Its inner ROI x=.64..86, y=.40..60 contains 11 alternating bars.
    private static final String FRAGMENT =
            "precision highp float; uniform float wide, time;\n" +
            "float cell(vec2 p){ vec3 r=fract(floor(p).xyx*vec3(.1031,.1030,.0973));" +
            " r+=dot(r,r.yzx+33.33); return fract((r.x+r.y)*r.z); }\n" +
            "void main(){ vec2 uv=gl_FragCoord.xy/vec2(3840.,2160.);" +
            " vec2 p=(uv-.5)/mix(1.,.65,wide)+.5;" +
            " vec2 q=p*vec2(16.,9.);" +
            " float l=.035+.25*cell(q)+.24*cell(q*2.7+.31)+.14*cell(q*6.3)" +
            "       +.09*cell(q*14.)+.07*sin(8.*q.x+q.y)*cos(q.x-6.*q.y);" +
            " vec3 c=max(l,.015)*vec3(.78+.35*cell(q+3.),1.,.8+.32*cell(q+7.));" +
            " if(p.x>=.62 && p.x<.88 && abs(p.y-.5)<.18)" +
            "   c=vec3(mix(1.14,3.20,mod(floor((p.x-.62)*50.),2.)));" +
            " if(distance(q,vec2(2.+time*4.,1.3))<.37) c=vec3(.88,.16,.04);" +
            " gl_FragColor=vec4(pow(clamp(c*mix(1.,.25,wide),0.,1.),vec3(1./2.2)),1.); }";

    private EGLDisplay display = EGL_NO_DISPLAY;
    private EGLContext context = EGL_NO_CONTEXT;
    private EGLSurface window = EGL_NO_SURFACE;
    private int program;

    static void generate(File dir) throws Exception {
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("无法创建测试素材目录");
        for (String name : new String[]{"main.mp4","ultra.mp4","main.csv","ultra.csv","take.json"})
            if (new File(dir, name).exists()) throw new IOException("测试目录已有文件 " + name);
        // Sequential generation keeps the test independent of camera and dual-encoder limits.
        long main = encode(dir, "main", false);
        long ultra = encode(dir, "ultra", true);
        if (ultra - main != OFFSET_US) throw new IOException("双路合成时间差不符");
        JSONObject take = new JSONObject().put("synthetic", true).put("rotation", 0)
                .put("ultraEv", -2).put("fpsTarget", FPS)
                .put("metadata", new JSONObject().put("mainFirstPtsUs", main).put("ultraFirstPtsUs", ultra))
                .put("main", new JSONObject().put("frames", FRAMES))
                .put("ultra", new JSONObject().put("frames", FRAMES));
        Files.write(new File(dir, "take.json").toPath(), take.toString(2).getBytes(StandardCharsets.UTF_8));
    }

    private static long encode(File dir, String name, boolean wide) throws Exception {
        Track track = new Track(new File(dir, name + ".mp4"), 0, FPS, true);
        long first = FIRST_US + (wide ? OFFSET_US : 0);
        try (FusionChart chart = new FusionChart()) {
            chart.open(track.surface(), wide);
            for (int i = 0; i < FRAMES; i++) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                track.drain();
                chart.draw(first + (i * 1_000_000L + FPS / 2) / FPS);
                track.drain();
            }
            track.signalEnd();
            long end = SystemClock.elapsedRealtime() + 5000L;
            while (!track.eos()) {
                if (SystemClock.elapsedRealtime() >= end) throw new TimeoutException(name + " EOS 超时");
                if (track.drain() == 0) Thread.sleep(2);
            }
        } catch (Exception | Error e) {
            try { track.finish(); } catch (Exception cleanup) { e.addSuppressed(cleanup); }
            throw e;
        }
        track.finish();
        if (track.count() != FRAMES) throw new IOException(name + " 编码帧数异常 " + track.count());
        StringBuilder csv = new StringBuilder("frame_index,mp4_pts_us,source_pts_us\n");
        long origin = track.pts.get(0);
        for (int i = 0; i < FRAMES; i++) {
            long t = track.pts.get(i);
            csv.append(i).append(',').append(t - origin).append(',').append(t).append('\n');
        }
        Files.write(new File(dir, name + ".csv").toPath(), csv.toString().getBytes(StandardCharsets.UTF_8));
        return origin;
    }

    private void open(Surface target, boolean wide) {
        display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
        int[] ver = new int[2], count = new int[1];
        require(display != EGL_NO_DISPLAY && eglInitialize(display, ver, 0, ver, 1), "display");
        EGLConfig[] config = new EGLConfig[1];
        int[] attributes = {EGL_SURFACE_TYPE,EGL_WINDOW_BIT, EGL_RENDERABLE_TYPE,EGL_OPENGL_ES2_BIT,
                EGL_RED_SIZE,8, EGL_GREEN_SIZE,8, EGL_BLUE_SIZE,8, EGL_ALPHA_SIZE,8,
                0x3142,1, EGL_NONE}; // EGL_RECORDABLE_ANDROID
        require(eglChooseConfig(display, attributes, 0, config, 0, 1, count, 0) && count[0] > 0, "config");
        context = eglCreateContext(display, config[0], EGL_NO_CONTEXT,
                new int[]{EGL_CONTEXT_CLIENT_VERSION,2,EGL_NONE}, 0);
        require(context != EGL_NO_CONTEXT, "context");
        window = eglCreateWindowSurface(display, config[0], target, new int[]{EGL_NONE}, 0);
        require(window != EGL_NO_SURFACE && eglMakeCurrent(display, window, window, context), "window");
        program = glCreateProgram();
        attach(GL_VERTEX_SHADER, VERTEX);
        attach(GL_FRAGMENT_SHADER, FRAGMENT);
        glBindAttribLocation(program, 0, "xy");
        glLinkProgram(program);
        int[] ok = new int[1];
        glGetProgramiv(program, GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) throw new IllegalStateException(glGetProgramInfoLog(program));
        glUseProgram(program);
        glUniform1f(glGetUniformLocation(program, "wide"), wide ? 1f : 0f);
        glViewport(0, 0, 3840, 2160);
        FloatBuffer triangle = ByteBuffer.allocateDirect(24).order(ByteOrder.nativeOrder()).asFloatBuffer();
        triangle.put(new float[]{-1,-1, 3,-1, -1,3}).rewind();
        int[] buffer = new int[1];
        glGenBuffers(1, buffer, 0);
        glBindBuffer(GL_ARRAY_BUFFER, buffer[0]);
        glBufferData(GL_ARRAY_BUFFER, 24, triangle, GL_STATIC_DRAW);
        glEnableVertexAttribArray(0);
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 0, 0);
    }

    private void attach(int type, String source) {
        int shader = glCreateShader(type);
        glShaderSource(shader, source);
        glCompileShader(shader);
        int[] ok = new int[1];
        glGetShaderiv(shader, GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) throw new IllegalStateException(glGetShaderInfoLog(shader));
        glAttachShader(program, shader);
        glDeleteShader(shader);
    }

    private void draw(long pts) {
        glUniform1f(glGetUniformLocation(program, "time"), (pts - FIRST_US) / 1_000_000f);
        glDrawArrays(GL_TRIANGLES, 0, 3);
        int error = glGetError();
        if (error != GL_NO_ERROR) throw new IllegalStateException("Chart GL " + error);
        require(EGLExt.eglPresentationTimeANDROID(display, window, pts * 1000L), "PTS");
        require(eglSwapBuffers(display, window), "swap");
    }

    private static void require(boolean ok, String step) {
        if (!ok) throw new IllegalStateException("Chart EGL " + step + " " + eglGetError());
    }

    @Override public void close() {
        if (display == EGL_NO_DISPLAY) return;
        eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        if (window != EGL_NO_SURFACE) eglDestroySurface(display, window);
        if (context != EGL_NO_CONTEXT) eglDestroyContext(display, context);
        eglTerminate(display);
        eglReleaseThread();
    }
}
