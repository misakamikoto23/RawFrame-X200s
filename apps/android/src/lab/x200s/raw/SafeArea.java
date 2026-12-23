package lab.x200s.raw;

import android.app.Activity;
import android.graphics.Insets;
import android.view.View;
import android.view.WindowInsets;

/** Root owns all system insets. Never accumulate padding on repeated rotations. */
final class SafeArea {
    static Insets bounds(WindowInsets in){
        return in.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() |
                WindowInsets.Type.displayCutout() | WindowInsets.Type.mandatorySystemGestures() |
                WindowInsets.Type.tappableElement());
    }
    static void bind(Activity activity,View root){
        activity.getWindow().setDecorFitsSystemWindows(false);
        float scale=activity.getResources().getDisplayMetrics().density;
        int top=Math.round(6*scale),bottom=Math.round(8*scale),side=Math.round(5*scale);
        root.setOnApplyWindowInsetsListener((v,in)->{
            Insets p=bounds(in);
            v.setPadding(p.left+side,p.top+top,p.right+side,p.bottom+bottom);
            return in;
        });
        root.post(root::requestApplyInsets);
    }
    private SafeArea(){}
}
