package app.trine;

import android.view.WindowInsets;
import android.view.WindowInsetsAnimation;
import android.view.animation.Interpolator;
import java.util.List;
import java.util.Locale;

/** Tells the page how the keyboard is about to move, so both move together. Only loaded on Android 11 and newer. */
final class KeyboardMotion extends WindowInsetsAnimation.Callback {
    interface Listener {
        void moving(boolean now);

        void move(long ms, String curve);
    }

    private final Listener to;

    KeyboardMotion(Listener to) {
        super(DISPATCH_MODE_STOP);
        this.to = to;
    }

    private static boolean keyboard(WindowInsetsAnimation a) {
        return (a.getTypeMask() & WindowInsets.Type.ime()) != 0;
    }

    @Override
    public void onPrepare(WindowInsetsAnimation a) {
        if (keyboard(a)) to.moving(true);
    }

    @Override
    public WindowInsetsAnimation.Bounds onStart(WindowInsetsAnimation a, WindowInsetsAnimation.Bounds b) {
        if (keyboard(a)) {
            Interpolator i = a.getInterpolator();
            StringBuilder s = new StringBuilder("linear(0");
            for (int k = 1; k <= 24; k++) s.append(',').append(k == 24 ? "1" : String.format(Locale.ROOT, "%.4f", i == null ? k / 24f : i.getInterpolation(k / 24f)));
            to.move(a.getDurationMillis() > 0 ? a.getDurationMillis() : 250, s.append(')').toString());
        }
        return b;
    }

    @Override
    public WindowInsets onProgress(WindowInsets w, List<WindowInsetsAnimation> l) {
        return w;
    }

    @Override
    public void onEnd(WindowInsetsAnimation a) {
        if (!keyboard(a)) return;
        to.moving(false);
        to.move(0, "linear");
    }
}
