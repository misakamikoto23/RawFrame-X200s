package lab.x200s.raw;

import android.app.Activity;
import android.os.Build;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

/** Intercept Back only while there is a local action. Leave idle gestures to the OS. */
abstract class BackActivity extends Activity {
    private OnBackInvokedCallback callback;

    abstract boolean consumeBack();

    final void interceptBack(boolean enabled) {
        if (Build.VERSION.SDK_INT < 33 || enabled == (callback != null)) return;
        OnBackInvokedDispatcher dispatcher = getOnBackInvokedDispatcher();
        if (enabled) {
            callback = () -> {
                if (!consumeBack()) finishAfterTransition();
            };
            dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback);
        } else {
            dispatcher.unregisterOnBackInvokedCallback(callback);
            callback = null;
        }
    }

    // API 30–32 have no OnBackInvokedDispatcher. No gesture on API 33+ relies on this hook.
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Override public final void onBackPressed() {
        if (Build.VERSION.SDK_INT >= 33 || !consumeBack()) super.onBackPressed();
    }
}
