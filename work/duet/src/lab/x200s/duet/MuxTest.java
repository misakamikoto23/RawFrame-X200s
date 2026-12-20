package lab.x200s.duet;

import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.SystemClock;
import android.view.Surface;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.util.concurrent.TimeoutException;

import static android.opengl.EGL14.*;

/** Worker-thread test of two simultaneous HEVC encoders and MP4 muxers, without a camera. */
final class MuxTest {
    private static final int FRAMES = 42, WIDTH = 3840, HEIGHT = 2160;
    private static final int RECORDABLE_ANDROID = 0x3142;
    private static final int[] BARS = {0xffffff, 0xffff00, 0x00ffff, 0x00ff00,
            0xff00ff, 0xff0000, 0x0000ff, 0x000000};

    private MuxTest() {}

    static JSONObject run(File cacheDir) throws Exception {
        long started = SystemClock.elapsedRealtime();
        JSONArray errors = new JSONArray();
        JSONObject result = new JSONObject().put("ok", false).put("synthetic", true)
                .put("errors", errors).put("expectedFrames", FRAMES)
                .put("main", JSONObject.NULL).put("ultra", JSONObject.NULL);
        File mainFile = null, ultraFile = null;
        Track main = null, ultra = null;
        Windows windows = new Windows();
        try {
            try {
                mainFile = File.createTempFile("mux-main-", ".mp4", cacheDir);
                ultraFile = File.createTempFile("mux-ultra-", ".mp4", cacheDir);
                main = new Track(mainFile, 0);
                ultra = new Track(ultraFile, 0);
                windows.open(main.surface(), ultra.surface());
                long firstNs = System.nanoTime();
                for (int i = 0; i < FRAMES; i++) {
                    long dueNs = firstNs + i * 1_000_000_000L / 30;
                    do {
                        main.drain();
                        ultra.drain();
                        if (System.nanoTime() >= dueNs) break;
                        Thread.sleep(2);
                    } while (true);
                    windows.draw(windows.a, i, false);
                    ultra.drain();
                    main.drain();
                    windows.draw(windows.b, i, true);
                    main.drain();
                    ultra.drain();
                }
                main.signalEnd();
                ultra.signalEnd();
                long deadline = SystemClock.elapsedRealtime() + 5000;
                while (!main.eos() || !ultra.eos()) {
                    int written = main.drain() + ultra.drain();
                    if (SystemClock.elapsedRealtime() > deadline)
                        throw new TimeoutException("双路编码等待 EOS 超时");
                    if (written == 0) Thread.sleep(2);
                }
            } catch (Exception | LinkageError e) {
                errors.put(e.toString());
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            } finally {
                try { windows.close(); } catch (RuntimeException e) { errors.put(e.toString()); }
                finish(main, "main", errors);
                finish(ultra, "ultra", errors);
            }
            result.put("encodeMs", SystemClock.elapsedRealtime() - started);
            if (main != null) result.put("main", inspect(mainFile, main, "main", errors));
            if (ultra != null) result.put("ultra", inspect(ultraFile, ultra, "ultra", errors));
            int exact = 0;
            long maxDelta = 0;
            if (main != null && ultra != null) {
                for (int i = 0; i < Math.min(main.count(), ultra.count()); ++i) {
                    long diff = Math.abs(main.pts.get(i) - ultra.pts.get(i));
                    if (diff == 0) exact++;
                    maxDelta = Math.max(maxDelta, diff);
                }
            }
            result.put("matchingPts", exact).put("maxPtsDeltaUs", maxDelta)
                    .put("originalPtsMatch", exact == FRAMES);
            if (exact != FRAMES) errors.put("两路原始 PTS 未逐帧匹配");
        } finally {
            discard(mainFile, errors);
            discard(ultraFile, errors);
        }
        if (errors.length() > 0) result.put("error", errors.optString(0));
        return result.put("ok", errors.length() == 0).put("elapsedMs", SystemClock.elapsedRealtime() - started);
    }

    private static void finish(Track track, String name, JSONArray errors) {
        if (track == null) return;
        try { track.finish(); } catch (Exception e) { errors.put(name + ": " + e); }
    }

    private static void discard(File file, JSONArray errors) {
        if (file == null) return;
        try {
            if (!file.delete() && file.exists()) errors.put("临时文件未删除 " + file.getName());
        } catch (SecurityException e) { errors.put(e.toString()); }
    }

    // A nonzero starting PTS tests the independent per-file rebase in Track.
    private static long ptsUs(int i) { return 2_000_000L + (i * 1_000_000L + 15) / 30; }

    private static JSONObject inspect(File file, Track track, String name, JSONArray errors) throws JSONException {
        JSONObject check = TakeCheck.inspect(file);
        long maxError = 0;
        for (int i = 0; i < track.pts.size(); i++)
            maxError = Math.max(maxError, Math.abs(track.pts.get(i) - ptsUs(i)));
        check.put("originalPtsUs", new JSONArray(track.pts)).put("maxInputPtsErrorUs", maxError)
                .put("encoder", track.encoder()).put("encodedFrames", track.count())
                .put("encodedFps", track.fps()).put("fileBytes", file.length());
        if (!check.optBoolean("valid") || !check.optBoolean("texture")
                || check.optInt("width") != WIDTH || check.optInt("height") != HEIGHT
                || check.optInt("frames") != FRAMES || track.count() != FRAMES
                || check.optLong("firstUs", -1) != 0 || check.optInt("gapCount") != 0
                || Math.abs(check.optDouble("measuredFps", 0) - 30.0) > .05 || maxError > 1)
            errors.put(name + " 文件、解码画面或时序验证未通过");
        return check;
    }

    private static final class Windows {
        EGLDisplay display = EGL_NO_DISPLAY;
        EGLContext context = EGL_NO_CONTEXT;
        EGLSurface a = EGL_NO_SURFACE, b = EGL_NO_SURFACE;

        void open(Surface main, Surface ultra) {
            display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
            require(display != EGL_NO_DISPLAY, "eglGetDisplay");
            int[] version = new int[2];
            require(eglInitialize(display, version, 0, version, 1), "eglInitialize");
            int[] attributes = {EGL_SURFACE_TYPE, EGL_WINDOW_BIT, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
                    EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
                    RECORDABLE_ANDROID, 1, EGL_NONE};
            EGLConfig[] config = new EGLConfig[1];
            int[] count = new int[1];
            require(eglChooseConfig(display, attributes, 0, config, 0, 1, count, 0)
                    && count[0] > 0, "eglChooseConfig");
            context = eglCreateContext(display, config[0], EGL_NO_CONTEXT,
                    new int[]{EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE}, 0);
            require(context != EGL_NO_CONTEXT, "eglCreateContext");
            a = eglCreateWindowSurface(display, config[0], main, new int[]{EGL_NONE}, 0);
            require(a != EGL_NO_SURFACE, "eglCreateWindowSurface(main)");
            b = eglCreateWindowSurface(display, config[0], ultra, new int[]{EGL_NONE}, 0);
            require(b != EGL_NO_SURFACE, "eglCreateWindowSurface(ultra)");
        }

        void draw(EGLSurface window, int frame, boolean reverse) {
            require(eglMakeCurrent(display, window, window, context), "eglMakeCurrent");
            GLES20.glViewport(0, 0, WIDTH, HEIGHT);
            GLES20.glEnable(GLES20.GL_SCISSOR_TEST);
            int bar = WIDTH / BARS.length;
            for (int j = 0; j < BARS.length; j++) {
                int rgb = BARS[reverse ? BARS.length - 1 - j : j];
                GLES20.glScissor(j * bar, 0, bar, HEIGHT);
                GLES20.glClearColor(((rgb >> 16) & 255) / 255f, ((rgb >> 8) & 255) / 255f,
                        (rgb & 255) / 255f, 1f);
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            }
            GLES20.glScissor(frame * (WIDTH - 100) / (FRAMES - 1), reverse ? 240 : 120, 100, 100);
            GLES20.glClearColor(.35f, .35f, .35f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            int error = GLES20.glGetError();
            if (error != GLES20.GL_NO_ERROR) throw new IllegalStateException("GL error " + error);
            require(EGLExt.eglPresentationTimeANDROID(display, window, ptsUs(frame) * 1000L),
                    "eglPresentationTimeANDROID");
            require(eglSwapBuffers(display, window), "eglSwapBuffers");
        }

        void close() {
            if (display == EGL_NO_DISPLAY) return;
            eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
            if (a != EGL_NO_SURFACE) eglDestroySurface(display, a);
            if (b != EGL_NO_SURFACE) eglDestroySurface(display, b);
            if (context != EGL_NO_CONTEXT) eglDestroyContext(display, context);
            eglTerminate(display);
            eglReleaseThread();
        }

        private static void require(boolean ok, String step) {
            if (!ok) throw new IllegalStateException(step + " EGL error 0x" + Integer.toHexString(eglGetError()));
        }
    }
}
