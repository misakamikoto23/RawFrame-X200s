package lab.x200s.raw;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.GridLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

/** No camera session, storage permission or network is required to review declarations. */
public final class CapabilityActivity extends Activity {
    private static final int WHITE = 0xfffafaf8, SOFT = 0xffbfc4cc, GOLD = 0xffffce69;
    private static final int GREEN = 0xff87e2af, INK = 0xff0b0c0e;
    private TextView export, copy, feedback;
    private DeviceCatalog catalog;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        catalog = DeviceCatalog.current;
        if (catalog == null) {
            rescan();
            return;
        }
        LinearLayout page = column();
        page.setBackgroundColor(INK);
        SafeArea.bind(this, page);
        LinearLayout nav = new LinearLayout(this);
        nav.setGravity(Gravity.CENTER_VERTICAL);
        nav.addView(button("返回", false, v -> finish()));
        TextView title = text("设备检测", 18, WHITE, true);
        title.setGravity(Gravity.CENTER);
        nav.addView(title, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        nav.addView(button("重新检测", false, v -> rescan()));
        page.addView(nav, MATCH_PARENT, WRAP_CONTENT);

        ScrollView scroll = new ScrollView(this);
        scroll.setId(android.R.id.list);
        page.addView(scroll, new LinearLayout.LayoutParams(MATCH_PARENT, 0, 1));
        LinearLayout body = column();
        body.setPadding(dp(12), dp(8), dp(12), dp(20));
        scroll.addView(body, MATCH_PARENT, WRAP_CONTENT);
        body.addView(text(Build.MANUFACTURER + " " + Build.MODEL + "  ·  Android " + Build.VERSION.RELEASE,
                19, WHITE, true));
        body.addView(text("仅依据 Camera2 与编码器声明。候选模式仍需开流、拍摄与解码验证。", 14, SOFT, false));
        String status = getIntent().getStringExtra("status");
        if (status != null && !status.isEmpty()) {
            TextView current = text(status, 13, GOLD, false);
            current.setMaxLines(3);
            current.setEllipsize(android.text.TextUtils.TruncateAt.END);
            current.setPadding(0, dp(8), 0, dp(10));
            body.addView(current);
        }
        LinearLayout actions = new LinearLayout(this);
        export = button("导出脱敏 JSON", true, v -> deliver(false));
        copy = button("复制 JSON", false, v -> deliver(true));
        actions.addView(export);
        actions.addView(copy);
        body.addView(actions, MATCH_PARENT, WRAP_CONTENT);
        feedback = text("仅含机型、系统版本及镜头参数，不含照片、定位或设备唯一标识。", 13, SOFT, false);
        feedback.setId(android.R.id.message);
        feedback.setFreezesText(true);
        feedback.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        feedback.setPadding(0, dp(8), 0, dp(10));
        body.addView(feedback);

        GridLayout grid = new GridLayout(this);
        int columns = getResources().getConfiguration().screenWidthDp >= 740 ? 2 : 1;
        grid.setColumnCount(columns);
        for (CapabilityReport.Card card : catalog.cards) {
            GridLayout.LayoutParams layout = new GridLayout.LayoutParams(
                    GridLayout.spec(GridLayout.UNDEFINED, GridLayout.FILL),
                    GridLayout.spec(GridLayout.UNDEFINED, GridLayout.FILL, 1f));
            layout.width = 0;
            layout.setMargins(dp(4), dp(6), dp(4), dp(6));
            grid.addView(cardView(card), layout);
        }
        body.addView(grid, MATCH_PARENT, WRAP_CONTENT);
        if (catalog.cards.isEmpty()) body.addView(text("系统未返回相机，请检查相机权限与隐私开关。", 15, GOLD, false));

        TextView details = text(catalog.report, 13, SOFT, false);
        details.setTextIsSelectable(true);
        details.setVisibility(View.GONE);
        body.addView(button("查看原始参数", false, v -> {
            boolean open = details.getVisibility() == View.VISIBLE;
            details.setVisibility(open ? View.GONE : View.VISIBLE);
            ((TextView) v).setText(open ? "查看原始参数" : "收起原始参数");
        }));
        body.addView(details);
        setContentView(page);
    }

    private LinearLayout cardView(CapabilityReport.Card card) {
        LinearLayout box = column();
        box.setBackground(round(0xff1a1c20));
        box.setPadding(dp(15), dp(15), dp(15), dp(12));
        TextView name = text(card.name, 17, WHITE, true);
        name.setAccessibilityHeading(true);
        box.addView(name);
        if (card.unavailable != null) {
            box.addView(text("未判定 · " + card.unavailable, 14, SOFT, false));
            return box;
        }
        for (CapabilityReport.Mode mode : card.modes) {
            LinearLayout line = new LinearLayout(this);
            line.setGravity(Gravity.CENTER_VERTICAL);
            line.setPadding(0, dp(7), 0, dp(7));
            LinearLayout info = column();
            info.addView(text(mode.title, 15, WHITE, true));
            info.addView(text(mode.reason, 13, SOFT, false));
            line.addView(info, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
            boolean stream = mode.key.equals("bayer") || mode.key.equals("jpeg");
            String label = !mode.candidate ? "不可用" : stream ? "已声明" : "待验证";
            int color = !mode.candidate ? SOFT : stream ? GREEN : GOLD;
            TextView badge = text(label, 12, color, true);
            badge.setBackground(round((color & 0xffffff) | 0x18000000));
            badge.setPadding(dp(8), dp(4), dp(8), dp(4));
            line.addView(badge);
            box.addView(line, MATCH_PARENT, WRAP_CONTENT);
        }
        return box;
    }

    private void rescan() {
        startActivity(new Intent(this, StartActivity.class).putExtra("rescan", true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
        finish();
    }

    private void deliver(boolean clipboard) {
        export.setEnabled(false);
        copy.setEnabled(false);
        feedback.setText(clipboard ? "正在生成报告…" : "正在保存报告…");
        Context app = getApplicationContext();
        new Thread(() -> {
            try {
                String result = clipboard ? CapabilityReport.create(app, catalog).toString(2)
                        : CapabilityReport.save(app, catalog);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    try {
                        if (clipboard) getSystemService(ClipboardManager.class).setPrimaryClip(
                                ClipData.newPlainText("原帧设备检测", result));
                        complete(clipboard ? "脱敏报告已复制" : "已保存至 " + result);
                    } catch (RuntimeException e) {
                        complete("无法复制，请改用导出。");
                    }
                });
            } catch (Exception e) {
                runOnUiThread(() -> complete("报告生成失败，请检查可用空间后重试。"));
            }
        }, "Capability JSON").start();
    }

    private void complete(String message) {
        if (isFinishing() || isDestroyed()) return;
        export.setEnabled(true);
        copy.setEnabled(true);
        feedback.setText(message);
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private LinearLayout column() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        return box;
    }

    private GradientDrawable round(int color) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(14));
        return shape;
    }

    private TextView text(String label, int size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(label);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    private TextView button(String label, boolean primary, View.OnClickListener action) {
        TextView view = text(label, 15, primary ? INK : GOLD, true);
        if (primary) view.setBackground(round(GOLD));
        view.setGravity(Gravity.CENTER);
        view.setPadding(dp(14), dp(8), dp(14), dp(8));
        view.setMinHeight(dp(48));
        view.setOnClickListener(action);
        return view;
    }
}
