package lab.x200s.raw;

import android.hardware.display.DisplayManager;
import android.view.Display;
import android.view.View;

/** A half-turn changes the display rotation without necessarily resizing the window. */
final class FinderRotation implements DisplayManager.DisplayListener, View.OnAttachStateChangeListener {
    private final View finder;
    private final DisplayManager manager;
    private final Runnable changed;
    private int previous = -1;

    FinderRotation(View finder, Runnable changed) {
        this.finder = finder;
        this.changed = changed;
        manager = finder.getContext().getSystemService(DisplayManager.class);
        finder.addOnAttachStateChangeListener(this);
    }

    static int degrees(View view) {
        Display display = view.getDisplay();
        return display == null ? 0 : display.getRotation() * 90;
    }

    @Override public void onViewAttachedToWindow(View view) {
        manager.registerDisplayListener(this, view.getHandler());
        refresh();
    }

    @Override public void onViewDetachedFromWindow(View view) {
        manager.unregisterDisplayListener(this);
    }

    private void refresh() {
        int rotation = degrees(finder);
        if (previous != rotation) {
            previous = rotation;
            changed.run();
        }
    }

    @Override public void onDisplayChanged(int displayId) { refresh(); }
    @Override public void onDisplayAdded(int displayId) {}
    @Override public void onDisplayRemoved(int displayId) {}
}
