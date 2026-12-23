package lab.x200s.raw;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.SystemClock;
import android.view.View;

/** A progress arc means saved frames, not subpixel coverage or a quality score. */
final class StabilityRing extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float dp;
    private HandheldMotion.Hint hint;
    private int saved, total;

    StabilityRing(Context context) {
        super(context);
        dp = getResources().getDisplayMetrics().density;
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        setVisibility(GONE);
    }

    void update(ShiftMotion motion, int count, int target) {
        if (target <= 0) {
            setVisibility(GONE);
            return;
        }
        HandheldMotion.Hint next = motion == null ? HandheldMotion.Hint.UNAVAILABLE :
                motion.hint(SystemClock.elapsedRealtimeNanos());
        if (getVisibility() == VISIBLE && hint == next && count == saved && target == total) return;
        if (hint != next || getVisibility() != VISIBLE) setContentDescription("手持提示 · " + next.text);
        saved = Math.max(0, Math.min(target, count));
        total = target;
        hint = next;
        setVisibility(VISIBLE);
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        float cx = getWidth() * .5f, cy = getHeight() * .5f;
        float radius = Math.min(33 * dp, Math.min(cx, cy) * .45f);
        if (radius < 8 * dp || hint == null) return;
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(5 * dp);
        paint.setColor(0xa0000000);
        canvas.drawCircle(cx, cy, radius, paint);
        paint.setStrokeWidth(1.5f * dp);
        paint.setColor(0xafffffff);
        canvas.drawCircle(cx, cy, radius, paint);
        paint.setColor(hint.color);
        paint.setStrokeWidth(3 * dp);
        canvas.drawArc(cx - radius, cy - radius, cx + radius, cy + radius, -90,
                360f * saved / total, false, paint);

        paint.setStyle(Paint.Style.FILL);
        paint.setTextSize(12 * dp);
        float half = paint.measureText(hint.text) / 2 + 9 * dp;
        float y = cy + radius + 21 * dp;
        if (half > cx || y + 13 * dp > getHeight()) return;
        paint.setColor(0xd8141519);
        canvas.drawRoundRect(cx - half, y - 13 * dp, cx + half, y + 13 * dp, 13 * dp, 13 * dp, paint);
        paint.setColor(hint.color);
        canvas.drawText(hint.text, cx, y - (paint.ascent() + paint.descent()) / 2, paint);
    }
}
