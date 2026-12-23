package lab.x200s.raw;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import java.util.function.IntConsumer;
import java.util.function.IntFunction;
import java.util.function.IntPredicate;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

/** In-place parameter picker. Keeps the shutter, focus surface and preview geometry intact. */
final class ControlTray extends FrameLayout {
    private static final int WHITE = 0xfff8f8f6, GOLD = 0xffffce69;
    private final LinearLayout normal, panel;
    private final Runnable changed;
    private final float dp;

    ControlTray(Context context, LinearLayout normal, Runnable changed) {
        super(context);
        this.changed = changed;
        this.normal = normal;
        dp = getResources().getDisplayMetrics().density;
        addView(normal, MATCH_PARENT, MATCH_PARENT);
        panel = new LinearLayout(context);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(0xe51b1d22);
        panel.setVisibility(GONE);
        addView(panel, MATCH_PARENT, MATCH_PARENT);
    }

    boolean open() { return panel.getVisibility() == VISIBLE; }

    void close() {
        if (!open()) return;
        panel.removeAllViews();
        panel.setVisibility(GONE);
        normal.setVisibility(VISIBLE);
        changed.run();
    }

    private TextView label(String title, int color, int size) {
        TextView view = new TextView(getContext());
        view.setText(title);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setGravity(Gravity.CENTER);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        int side = Math.round(10 * dp);
        view.setPadding(side, 0, side, 0);
        view.setSingleLine(false);
        view.setMaxLines(2);
        return view;
    }

    private TextView begin(String title) {
        normal.setVisibility(GONE);
        panel.removeAllViews();
        panel.setVisibility(VISIBLE);
        LinearLayout bar = new LinearLayout(getContext());
        bar.setGravity(Gravity.CENTER_VERTICAL);
        TextView heading = label(title, WHITE, 13);
        heading.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        heading.setAccessibilityHeading(true);
        bar.addView(heading, new LinearLayout.LayoutParams(0, MATCH_PARENT, 1));
        TextView done = label("完成", GOLD, 14);
        done.setOnClickListener(v -> close());
        bar.addView(done, Math.round(62 * dp), MATCH_PARENT);
        panel.addView(bar, MATCH_PARENT, Math.round(44 * dp));
        changed.run();
        return heading;
    }

    void choices(String title, String[] labels, int selected, IntConsumer pick) {
        choices(title, labels, selected, index -> true, pick);
    }

    void choices(String title, String[] labels, int selected, IntPredicate available, IntConsumer pick) {
        choices(title, labels, selected, available, pick, false);
    }

    void scenes(String[] labels, IntPredicate available, IntConsumer pick) {
        choices("场景 · 当前镜头，选择后按快门", labels, -1, available, pick, true);
    }

    private void choices(String title, String[] labels, int selected, IntPredicate available,
                         IntConsumer pick, boolean fit) {
        begin(title);
        HorizontalScrollView strip = new HorizontalScrollView(getContext());
        strip.setFillViewport(fit);
        strip.setScrollbarFadingEnabled(false);
        LinearLayout row = new LinearLayout(getContext());
        strip.addView(row, WRAP_CONTENT, MATCH_PARENT);
        panel.addView(strip, MATCH_PARENT, MATCH_PARENT);
        for (int i = 0; i < labels.length; i++) {
            final int index = i;
            boolean active = i == selected;
            boolean enabled = available.test(i);
            TextView option = label(labels[i], active ? 0xff101114 : WHITE, 13);
            option.setMinWidth(Math.round(62 * dp));
            if (fit) {
                int padding = Math.round(3 * dp);
                option.setPadding(padding, 0, padding, 0);
                option.setAutoSizeTextTypeUniformWithConfiguration(10, 13, 1,
                        android.util.TypedValue.COMPLEX_UNIT_SP);
            }
            option.setSelected(active);
            option.setOnClickListener(v -> {
                close();
                pick.accept(index);
            });
            option.setEnabled(enabled);
            option.setAlpha(enabled ? 1 : .55f);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(active ? GOLD : 0xff30333a);
            bg.setCornerRadius(dp * 10);
            option.setBackground(bg);
            LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(
                    fit ? Math.round(68 * dp) : WRAP_CONTENT, MATCH_PARENT, fit ? 1 : 0);
            layout.setMargins(Math.round(3 * dp), 0, Math.round(3 * dp), Math.round(6 * dp));
            row.addView(option, layout);
            if (active) strip.post(() -> strip.scrollTo(Math.max(0,
                    option.getLeft() - (strip.getWidth() - option.getWidth()) / 2), 0));
        }
    }

    void exposure(int min, int max, int current, IntFunction<String> title, IntConsumer apply) {
        TextView heading = begin(title.apply(current));
        LinearLayout row = new LinearLayout(getContext());
        row.setGravity(Gravity.CENTER_VERTICAL);
        panel.addView(row, MATCH_PARENT, MATCH_PARENT);
        TextView reset = label("归零", GOLD, 14);
        row.addView(reset, WRAP_CONTENT, MATCH_PARENT);
        SeekBar slider = new SeekBar(getContext());
        slider.setContentDescription("曝光补偿");
        slider.setMax(max - min);
        slider.setProgress(current - min);
        slider.setKeyProgressIncrement(1);
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
            @Override public void onProgressChanged(SeekBar bar, int value, boolean user) {
                int steps = value + min;
                heading.setText(title.apply(steps));
                apply.accept(steps);
            }
        });
        reset.setOnClickListener(v -> slider.setProgress(-min));
        row.addView(slider, new LinearLayout.LayoutParams(0, MATCH_PARENT, 1));
        row.addView(label(title.apply(max), WHITE, 12), WRAP_CONTENT, MATCH_PARENT);
    }
}
