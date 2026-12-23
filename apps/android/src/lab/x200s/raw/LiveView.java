package lab.x200s.raw;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.hardware.DataSpace;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.BlackLevelPattern;
import android.hardware.camera2.params.RggbChannelVector;
import android.media.Image;
import android.os.Build;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Preview only. YUV on main, sampled GRBG on the telephoto's RAW-only session. */
public final class LiveView extends View {
    public interface FocusListener { void focus(float x, float y); }

    // The producer owns work and planeBytes. The UI thread alone owns the Bitmap.
    // Newer frames can overwrite pending frames while the UI is busy.
    private final Object handoff = new Object();
    private final byte[][] planeBytes = new byte[3][];
    private int[] work, pending;
    private int[] teleWork;
    private long nextTeleNs;
    private boolean fresh;
    private int pendingW, pendingH, generation;
    private final Rect pendingCrop = new Rect(), crop = new Rect();
    private Bitmap bitmap;

    private final Matrix transform = new Matrix(), inverse = new Matrix();
    private final Paint filter = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint lines = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float dp;
    private final int slop;
    private int degrees = 90;
    private boolean grid, tracking;
    private FocusListener listener;
    private float startX, startY, tapX, tapY;
    private long tapTime = -2000L;

    public LiveView(Context context) {
        super(context);
        dp = getResources().getDisplayMetrics().density;
        slop = ViewConfiguration.get(context).getScaledTouchSlop();
        lines.setStyle(Paint.Style.STROKE);
        setBackgroundColor(Color.BLACK);
        setContentDescription("取景器，点按对焦");
    }

    public void setRotationDegrees(int value) {
        if (value % 90 != 0) throw new IllegalArgumentException("Expected a quarter turn");
        degrees = (value % 360 + 360) % 360;
        requestLayout();
        invalidate();
    }

    int relativeRotation() {
        return Math.floorMod(degrees - FinderRotation.degrees(this), 360);
    }

    public void setGrid(boolean value) {
        grid = value;
        invalidate();
    }

    public void setFocusListener(FocusListener callback) {
        listener = callback;
        setClickable(listener != null);
        if (callback == null) {
            tracking = false;
            tapTime = -2000L;
            invalidate();
        }
    }

    public void clearFrame() {
        synchronized (handoff) {
            generation++;
            fresh = false;
            nextTeleNs = 0;
        }
        bitmap = null; // previously posted display lists may still hold a reference
        tracking = false;
        tapTime = -2000L;
        invalidate();
    }

    /** Called serially on the preview worker. Image ownership stays with the caller. */
    public void push(Image img) {
        int epoch;
        synchronized (handoff) { epoch = generation; }
        if (img.getFormat() != ImageFormat.YUV_420_888) return;
        int w = img.getWidth(), h = img.getHeight();
        if (w <= 0 || h <= 0 || ((w | h) & 1) != 0) return;
        Image.Plane[] planes = img.getPlanes();
        if (planes.length < 3) return;
        for (int p = 0; p < 3; p++) {
            int pw = p == 0 ? w : w / 2, ph = p == 0 ? h : h / 2;
            Image.Plane plane = planes[p];
            // The last row can lack padding, including in overlapping NV12/NV21 planes.
            int count = (ph - 1) * plane.getRowStride() + (pw - 1) * plane.getPixelStride() + 1;
            ByteBuffer buffer = plane.getBuffer().duplicate();
            if (count <= 0 || count > buffer.remaining()) return;
            if (planeBytes[p] == null || planeBytes[p].length < count) planeBytes[p] = new byte[count];
            buffer.get(planeBytes[p], 0, count);
        }
        if (work == null || work.length != w * h) work = new int[w * h];
        convert(work, w, h, planes, Build.VERSION.SDK_INT >= 33 ? img.getDataSpace() : 0);
        Rect region = img.getCropRect();
        synchronized (handoff) {
            if (epoch != generation) return;
            int[] old = pending;
            pending = work;
            work = old;
            pendingW = w;
            pendingH = h;
            if (region == null || region.isEmpty()) pendingCrop.set(0, 0, w, h);
            else pendingCrop.set(region);
            fresh = true;
        }
        postInvalidateOnAnimation();
    }

    private static final class TeleTone {
        // Viewfinder-only lift with a smooth highlight shoulder. One unit = 1024.
        static final int[] level = new int[4096];
        static {
            for (int i=0;i<level.length;i++) {
                level[i]=(int)Math.round(255*Math.pow(i/(i+425.0),.45));
            }
        }
    }

    private static <T> T teleResult(TotalCaptureResult primary, TotalCaptureResult fallback,
                                     CaptureResult.Key<T> key) {
        T value=primary==null?null:primary.get(key);
        return value!=null || fallback==null ? value : fallback.get(key);
    }

    /** Borrow the RAW plane synchronously. No Image, plane or input buffer survives this call. */
    public void pushTeleRaw(Image image, TotalCaptureResult physical, TotalCaptureResult logical,
                            CameraCharacteristics info) {
        if(image==null||info==null||image.getFormat()!=ImageFormat.RAW_SENSOR)return;
        int epoch;
        synchronized(handoff){
            long now=SystemClock.elapsedRealtimeNanos();
            if(now<nextTeleNs)return;
            nextTeleNs=now+94_000_000L; // allow a little jitter at 3 x 33.33 ms
            epoch=generation;
        }
        final int w=image.getWidth(),h=image.getHeight(),sw=w/8,sh=h/8;
        if(sw<1||sh<1)return;
        Image.Plane plane=image.getPlanes()[0];
        final int stride=plane.getRowStride();
        ByteBuffer src=plane.getBuffer().duplicate().order(ByteOrder.LITTLE_ENDIAN);
        if(plane.getPixelStride()!=2||stride<w*2||src.limit()<(long)(h-1)*stride+2*w)return;
        Integer white=teleResult(physical,logical,CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL);
        if(white==null||white<=0)white=info.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL);
        if(white==null||white<=0)white=1023;
        float[] dyn=teleResult(physical,logical,CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL);
        BlackLevelPattern pattern=info.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN);
        RggbChannelVector wb=teleResult(physical,logical,CaptureResult.COLOR_CORRECTION_GAINS);
        // Raw sensor positions in row order: G(even), R, B, G(odd).
        float[] gains=wb==null?new float[]{1,1,1,1}:
                new float[]{wb.getGreenEven(),wb.getRed(),wb.getBlue(),wb.getGreenOdd()};
        int[] black=new int[4];
        for(int i=0;i<4;i++){
            black[i]=dyn!=null&&dyn.length>=4?Math.round(dyn[i]):
                    pattern==null?0:pattern.getOffsetForIndex(i&1,i>>1);
            if(gains[i]<=0||!Float.isFinite(gains[i]))gains[i]=1;
            gains[i]*=1024f/Math.max(1,white-black[i]);
        }
        if(teleWork==null||teleWork.length!=sw*sh)teleWork=new int[sw*sh];
        final int[] curve=TeleTone.level;
        final int k0=black[0],k1=black[1],k2=black[2],k3=black[3];
        final float a=gains[0]*.5f,b=gains[1],c=gains[2],d=gains[3]*.5f;
        // A centered, phase-aligned 2×2 cell per 8×8 block. Two absolute reads per output pixel.
        for(int y=0,n=0;y<sh;y++){
            int pos=(y*8+2)*stride+4;
            for(int x=0;x<sw;x++,pos+=16){
                int top=src.getInt(pos),bottom=src.getInt(pos+stride);
                int r=(int)(((top>>>16)-k1)*b);
                int g=(int)(((top&65535)-k0)*a+((bottom>>>16)-k3)*d);
                int blue=(int)(((bottom&65535)-k2)*c);
                teleWork[n++]=0xff000000|(curve[Math.min(4095,Math.max(0,r))]<<16)|
                        (curve[Math.min(4095,Math.max(0,g))]<<8)|curve[Math.min(4095,Math.max(0,blue))];
            }
        }
        synchronized(handoff){
            if(epoch!=generation)return;
            int[] old=pending;
            pending=teleWork;teleWork=old;
            pendingW=sw;pendingH=sh;
            pendingCrop.set(0,0,sw,sh);
            fresh=true;
        }
        postInvalidateOnAnimation();
    }

    private void convert(int[] out, int w, int h, Image.Plane[] planes, int space) {
        final byte[] y = planeBytes[0], u = planeBytes[1], v = planeBytes[2];
        final int yr = planes[0].getRowStride(), yp = planes[0].getPixelStride();
        final int ur = planes[1].getRowStride(), up = planes[1].getPixelStride();
        final int vr = planes[2].getRowStride(), vp = planes[2].getPixelStride();
        // Fixed-point SDR preview. Use limited BT.601 for untagged YUV.
        final boolean full = Build.VERSION.SDK_INT >= 33 && DataSpace.getRange(space) == DataSpace.RANGE_FULL;
        final boolean hd = Build.VERSION.SDK_INT >= 33 && DataSpace.getStandard(space) == DataSpace.STANDARD_BT709;
        final int scale = full ? 256 : 298, offset = full ? 128 : 128 - 16 * 298;
        final int rv = hd ? (full ? 403 : 459) : (full ? 359 : 409);
        final int gu = hd ? (full ? 48 : 55) : (full ? 88 : 100);
        final int gv = hd ? (full ? 120 : 136) : (full ? 183 : 208);
        final int bu = hd ? (full ? 475 : 541) : (full ? 454 : 516);
        for (int row = 0; row < h; row += 2) {
            int yi = row * yr, ui = (row / 2) * ur, vi = (row / 2) * vr;
            int dst = row * w;
            for (int x = 0; x < w; x += 2, yi += 2 * yp, ui += up, vi += vp, dst += 2) {
                int cb = (u[ui] & 255) - 128, cr = (v[vi] & 255) - 128;
                int r = offset + rv * cr, g = offset - gu * cb - gv * cr, b = offset + bu * cb;
                out[dst]         = rgb((y[yi] & 255) * scale, r, g, b);
                out[dst + 1]     = rgb((y[yi + yp] & 255) * scale, r, g, b);
                out[dst + w]     = rgb((y[yi + yr] & 255) * scale, r, g, b);
                out[dst + w + 1] = rgb((y[yi + yr + yp] & 255) * scale, r, g, b);
            }
        }
    }

    private static int rgb(int y, int r, int g, int b) {
        return 0xff000000 | (clamp((y + r) >> 8) << 16)
                | (clamp((y + g) >> 8) << 8) | clamp((y + b) >> 8);
    }

    private static int clamp(int value) { return Math.min(255, Math.max(0, value)); }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        synchronized (handoff) {
            if (fresh) {
                if (bitmap == null || bitmap.getWidth() != pendingW || bitmap.getHeight() != pendingH) {
                    bitmap = Bitmap.createBitmap(pendingW, pendingH, Bitmap.Config.ARGB_8888);
                }
                bitmap.setPixels(pending, 0, pendingW, 0, 0, pendingW, pendingH);
                crop.set(pendingCrop);
                fresh = false;
            }
        }
        int w = getWidth(), h = getHeight();
        if (bitmap == null || w == 0 || h == 0) return;
        int rotation = relativeRotation();
        boolean swap = rotation == 90 || rotation == 270;
        float scale = Math.max((float) w / (swap ? crop.height() : crop.width()),
                (float) h / (swap ? crop.width() : crop.height()));
        transform.setTranslate(-crop.exactCenterX(), -crop.exactCenterY());
        transform.postRotate(rotation);
        transform.postScale(scale, scale);
        transform.postTranslate(w * .5f, h * .5f);
        canvas.drawBitmap(bitmap, transform, filter);
        if (grid) {
            lines.setStrokeWidth(Math.max(1f, dp * .45f));
            lines.setColor(0x69ffffff);
            for (int i = 1; i <= 2; i++) {
                float x = i * w / 3f, y = i * h / 3f;
                canvas.drawLine(x, 0, x, h, lines);
                canvas.drawLine(0, y, w, y, lines);
            }
        }
        drawFocus(canvas, w, h);
    }

    private void drawFocus(Canvas canvas, int w, int h) {
        long age = SystemClock.uptimeMillis() - tapTime;
        if (age >= 1100) return;
        float t = Math.max(0f, 1f - age / 185f);
        float radius = (24f + 8f * t * t) * dp;
        float x = Math.max(radius + dp, Math.min(w - radius - dp, tapX));
        float y = Math.max(radius + dp, Math.min(h - radius - dp, tapY));
        lines.setStrokeWidth(1.6f * dp);
        lines.setStrokeCap(Paint.Cap.SQUARE);
        lines.setColor(0xffffc34b);
        lines.setAlpha(Math.min(255, (int) ((1100 - age) * 255 / 250)));
        for (int sx = -1; sx <= 1; sx += 2) {
            for (int sy = -1; sy <= 1; sy += 2) {
                float a = x + sx * radius, b = y + sy * radius;
                canvas.drawLine(a, b, a - sx * 9 * dp, b, lines);
                canvas.drawLine(a, b, a, b - sy * 9 * dp, lines);
            }
        }
        lines.setStrokeCap(Paint.Cap.BUTT);
        if (age < 185 || age >= 850) postInvalidateOnAnimation();
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (listener == null || bitmap == null || !isEnabled()) return false;
        float x = event.getX(), y = event.getY();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                startX = x;
                startY = y;
                tracking = true;
                break;
            case MotionEvent.ACTION_MOVE:
                if (Math.abs(x - startX) > slop || Math.abs(y - startY) > slop) tracking = false;
                break;
            case MotionEvent.ACTION_UP:
                if (tracking) performClick();
                tracking = false;
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
            case MotionEvent.ACTION_CANCEL:
                tracking = false;
                break;
        }
        return true;
    }

    @Override public boolean performClick() {
        super.performClick();
        if (listener == null || bitmap == null || !transform.invert(inverse)) return false;
        tapX = tracking ? startX : getWidth() * .5f;
        tapY = tracking ? startY : getHeight() * .5f;
        float[] pos = {tapX, tapY};
        inverse.mapPoints(pos);
        float x = Math.min(1f, Math.max(0f, pos[0] / bitmap.getWidth()));
        float y = Math.min(1f, Math.max(0f, pos[1] / bitmap.getHeight()));
        tapTime = SystemClock.uptimeMillis();
        invalidate();
        postInvalidateDelayed(850L);
        listener.focus(x, y);
        return true;
    }
}
