package lab.x200s.raw;

import android.view.View;
import android.view.ViewGroup;
import android.widget.ScrollView;

/** Keep the preview/list attached when the window changes between a column and two panes. */
final class AdaptivePane extends ViewGroup {
    private final View content;
    private final ScrollView panel;
    private final boolean leading;
    private boolean sideBySide;

    AdaptivePane(View content, View controls, boolean leading) {
        super(content.getContext());
        this.content = content;
        this.leading = leading;
        panel = new ScrollView(getContext());
        panel.setFillViewport(true);
        panel.addView(controls, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        addView(content);
        addView(panel);
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec);
        int height = MeasureSpec.getSize(heightSpec);
        float density = getResources().getDisplayMetrics().density;
        sideBySide = width >= 520 * density && (width > height || width >= 840 * density);
        int panelWidth = sideBySide ? Math.min(Math.round(360 * density), width * 47 / 100) : width;
        int panelHeight = sideBySide ? height : height / 2;
        panel.measure(MeasureSpec.makeMeasureSpec(panelWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(panelHeight, sideBySide ? MeasureSpec.EXACTLY : MeasureSpec.AT_MOST));
        int contentWidth = sideBySide ? width - panel.getMeasuredWidth() : width;
        int contentHeight = sideBySide ? height : height - panel.getMeasuredHeight();
        content.measure(MeasureSpec.makeMeasureSpec(contentWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(contentHeight, MeasureSpec.EXACTLY));
        setMeasuredDimension(width, height);
    }

    @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        View first = leading ? panel : content;
        View second = leading ? content : panel;
        first.layout(0, 0, first.getMeasuredWidth(), first.getMeasuredHeight());
        int x = sideBySide ? first.getMeasuredWidth() : 0;
        int y = sideBySide ? 0 : first.getMeasuredHeight();
        second.layout(x, y, right - left, bottom - top);
    }
}
