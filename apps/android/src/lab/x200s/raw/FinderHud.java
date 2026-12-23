package lab.x200s.raw;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.Looper;
import android.view.PixelCopy;
import android.view.Surface;
import android.view.View;

import java.util.Arrays;

/** Display-only guides. The sampled surface is upstream of this view, never the capture input. */
final class FinderHud extends View implements SensorEventListener {
    static final int GRID = 1, LEVEL = 2, HISTOGRAM = 4, ZEBRA = 8;
    private static final int WIDTH = 160, HEIGHT = 120;
    private static final int CLIP = 242; // 95% of the 8-bit display luma, not RAW clipping.
    private final int[] sample = new int[WIDTH * HEIGHT];
    private final int[] bins = new int[64];
    private final Bitmap image = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
    private final Bitmap mask = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
    private final Matrix maskTransform = new Matrix();
    private final RectF frame = new RectF();
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stripes = new Paint();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable refresh = this::sampleDisplay;
    private final SharedPreferences prefs;
    private final SensorManager manager;
    private final Sensor gravity;
    private final float dp;
    private Surface display;
    private int flags, peak;
    private boolean running, pending, measured, haveGravity;
    private float gx, gy, gz;

    FinderHud(Context context) {
        super(context);
        dp = getResources().getDisplayMetrics().density;
        prefs = context.getSharedPreferences("finderGuides", Context.MODE_PRIVATE);
        flags = prefs.getInt("enabled", GRID | HISTOGRAM);
        manager = context.getSystemService(SensorManager.class);
        Sensor sensor = manager == null ? null : manager.getDefaultSensor(Sensor.TYPE_GRAVITY);
        gravity = sensor != null || manager == null ? sensor : manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        if (gravity == null) flags &= ~LEVEL;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    boolean available(int flag) { return flag != LEVEL || gravity != null; }
    boolean enabled(int flag) { return (flags & flag) != 0; }

    void toggle(int flag) {
        if (!available(flag)) return;
        flags ^= flag;
        prefs.edit().putInt("enabled", flags).apply();
        if (flag == LEVEL) updateSensors();
        if (flag == ZEBRA && enabled(ZEBRA)) measured = false;
        schedule();
        invalidate();
    }

    void setDisplay(Surface surface) {
        display = surface;
        measured = false;
        schedule();
        invalidate();
    }

    void setRunning(boolean value) {
        running = value;
        updateSensors();
        schedule();
    }

    void geometry(Matrix textureTransform, int width, int height) {
        frame.set(0, 0, width, height);
        textureTransform.mapRect(frame);
        maskTransform.setScale(width / (float) WIDTH, height / (float) HEIGHT);
        maskTransform.postConcat(textureTransform);
        invalidate();
    }

    private void updateSensors() {
        if (gravity == null) return;
        manager.unregisterListener(this);
        haveGravity = false;
        if (running && enabled(LEVEL)) manager.registerListener(this, gravity, SensorManager.SENSOR_DELAY_UI);
    }

    private void schedule() {
        main.removeCallbacks(refresh);
        if (running && display != null && !pending && enabled(HISTOGRAM | ZEBRA))
            main.postDelayed(refresh, 180);
    }

    private void sampleDisplay() {
        Surface source = display;
        if (source == null) return;
        if (!source.isValid()) {
            measured = false;
            schedule();
            return;
        }
        pending = true;
        try {
            PixelCopy.request(source, image, status -> {
                pending = false;
                if (source == display && running) {
                    measured = status == PixelCopy.SUCCESS;
                    if (measured) analyze();
                    invalidate();
                }
                schedule();
            }, main);
        } catch (IllegalArgumentException | IllegalStateException ignored) {
            // The producer may have detached between the validity check and the request.
            pending = false;
            measured = false;
            schedule();
        }
    }

    private void analyze() {
        image.getPixels(sample, 0, WIDTH, 0, 0, WIDTH, HEIGHT);
        Arrays.fill(bins, 0);
        peak = 1;
        boolean zebra = enabled(ZEBRA);
        for (int i = 0; i < sample.length; i++) {
            int pixel = sample[i];
            int luma = (54 * ((pixel >> 16) & 255) + 183 * ((pixel >> 8) & 255) + 19 * (pixel & 255)) >> 8;
            peak = Math.max(peak, ++bins[luma >> 2]);
            if (zebra) {
                boolean dark = ((i % WIDTH + i / WIDTH) & 7) < 4;
                sample[i] = luma < CLIP ? 0 : dark ? 0x99000000 : 0x90ffcf63;
            }
        }
        if (zebra) mask.setPixels(sample, 0, WIDTH, 0, 0, WIDTH, HEIGHT);
    }

    @Override public void onSensorChanged(SensorEvent event) {
        if (!running || !enabled(LEVEL)) return;
        float a = haveGravity ? 0.22f : 1;
        gx += a * (event.values[0] - gx);
        gy += a * (event.values[1] - gy);
        gz += a * (event.values[2] - gz);
        haveGravity = true;
        postInvalidateOnAnimation();
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}

    @Override protected void onDraw(Canvas canvas) {
        if (frame.isEmpty()) return;
        canvas.save();
        canvas.clipRect(frame);
        if (measured && enabled(ZEBRA)) canvas.drawBitmap(mask, maskTransform, stripes);
        if (enabled(GRID)) {
            paint.setColor(0x80ffffff);
            paint.setStrokeWidth(Math.max(1, dp * 0.5f));
            for (int i = 1; i < 3; i++) {
                float x = frame.left + i * frame.width() / 3;
                float y = frame.top + i * frame.height() / 3;
                canvas.drawLine(x, frame.top, x, frame.bottom, paint);
                canvas.drawLine(frame.left, y, frame.right, y, paint);
            }
        }
        if (enabled(LEVEL) && haveGravity) drawLevel(canvas);
        if (enabled(HISTOGRAM) && measured) drawHistogram(canvas);
        canvas.restore();
    }

    private void drawHistogram(Canvas canvas) {
        float width = Math.min(108 * dp, frame.width() * 0.4f);
        float height = Math.min(48 * dp, frame.height() * 0.21f);
        float left = frame.left + 9 * dp, top = frame.top + 10 * dp;
        if (frame.height() >= 200 * dp) top += 42 * dp;
        paint.setColor(0x970b0c0e);
        canvas.drawRoundRect(left, top, left + width, top + height, 5 * dp, 5 * dp, paint);
        float step = (width - 8 * dp) / bins.length;
        for (int i = 0; i < bins.length; i++) {
            float x = left + 4 * dp + i * step;
            float bottom = top + height - 4 * dp;
            float h = (height - 8 * dp) * (float) Math.sqrt(bins[i] / (float) peak);
            paint.setColor(i >= 60 ? 0xffffce69 : 0xebffffff);
            canvas.drawRect(x, bottom - h, x + step, bottom, paint);
        }
    }

    private void drawLevel(Canvas canvas) {
        float horizontal = gx, vertical = gy;
        switch (FinderRotation.degrees(this)) {
            case 90: horizontal = -gy; vertical = gx; break;
            case 180: horizontal = -gx; vertical = -gy; break;
            case 270: horizontal = gy; vertical = -gx; break;
        }
        float x = frame.centerX(), y = frame.centerY();
        float span = Math.min(44 * dp, 0.21f * frame.width());
        float roll = (float) Math.toDegrees(Math.atan2(-horizontal, vertical));
        float pitch = (float) Math.toDegrees(Math.atan2(gz, Math.hypot(horizontal, vertical)));
        // For a camera pointing straight up or down use a two-axis bubble instead.
        boolean flat = Math.abs(pitch) > 65;
        float dx = flat ? Math.max(-span, Math.min(span, horizontal * span / 3)) : 0;
        float dy = Math.max(-span, Math.min(span, (flat ? -vertical / 3 : pitch / 30) * span));
        boolean level = flat ? Math.hypot(horizontal, vertical) < 0.3 : Math.abs(pitch) < 2 && Math.abs(roll) < 2;
        paint.setColor(0xaa111111);
        paint.setStrokeWidth(3 * dp);
        canvas.drawLine(x - span, y, x + span, y, paint);
        paint.setColor(0xeeffffff);
        paint.setStrokeWidth(dp);
        canvas.drawLine(x - span, y, x + span, y, paint);
        canvas.drawLine(x, y - 6 * dp, x, y + 6 * dp, paint);
        paint.setColor(level ? 0xff87edaa : 0xffffce69);
        paint.setStrokeWidth(2 * dp);
        canvas.save();
        if (!flat) canvas.rotate(roll, x, y);
        canvas.drawLine(x - span * .65f, y + dy, x + span * .65f, y + dy, paint);
        canvas.drawCircle(x + dx, y + dy, 3 * dp, paint);
        canvas.restore();
    }
}
