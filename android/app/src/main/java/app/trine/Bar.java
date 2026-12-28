package app.trine;

import android.content.Context;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Trine's bar on top of every app, while it uses the phone. */
final class Bar {
    interface Owner { void stop(); void answer(boolean yes); }

    static volatile Owner owner;
    private final Context context;
    private final int layer;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile LinearLayout bar;
    private boolean asking;

    Bar(Context c, int layer) {
        context = c;
        this.layer = layer;
    }

    /** Nothing may press Trine's own buttons. */
    boolean covers(float x, float y) {
        LinearLayout b = bar;
        if (b == null) return false;
        int[] at = new int[2];
        b.getLocationOnScreen(at);
        return new Rect(at[0] - 8, at[1] - 8, at[0] + b.getWidth() + 8, at[1] + b.getHeight() + 8).contains((int) x, (int) y);
    }

    /** Says what happens now, with a Stop button. As a question it has No and Yes. An empty text takes it away. */
    void say(final String text, final boolean ask) {
        main.post(new Runnable() { @Override public void run() {
            if (text.isEmpty()) { hide(); return; }
            if (bar != null && asking == ask) { ((TextView) bar.getChildAt(0)).setText(text); return; }
            hide();
            asking = ask;
            float d = context.getResources().getDisplayMetrics().density;
            int p = Math.round(14 * d);
            LinearLayout b = new LinearLayout(context);
            b.setOrientation(ask ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
            b.setGravity(Gravity.CENTER_VERTICAL);
            b.setPadding(p, p / 2, p / 2, p / 2);
            GradientDrawable back = new GradientDrawable();
            back.setColor(0xff000000);
            back.setCornerRadius(26 * d);
            back.setStroke(Math.max(1, Math.round(d)), 0x33ffffff);
            b.setBackground(back);
            TextView t = new TextView(context);
            t.setTextColor(0xffededed);
            t.setTextSize(14);
            t.setMaxLines(ask ? 8 : 2);
            t.setText(text);
            b.addView(t, new LinearLayout.LayoutParams(ask ? LinearLayout.LayoutParams.MATCH_PARENT : 0, LinearLayout.LayoutParams.WRAP_CONTENT, ask ? 0 : 1));
            if (ask) {
                LinearLayout row = new LinearLayout(context);
                row.setPadding(0, p / 2, 0, p / 2);
                row.addView(button("No", 0xff2a2a2d, 0xffededed, 1, d), new LinearLayout.LayoutParams(0, Math.round(44 * d), 1));
                row.addView(button("Yes", 0xffededed, 0xff131416, 2, d), new LinearLayout.LayoutParams(0, Math.round(44 * d), 1));
                b.addView(row);
            } else b.addView(button("Stop", 0xfff0787b, 0xff1a0506, 0, d), new LinearLayout.LayoutParams(Math.round(72 * d), Math.round(38 * d)));
            int id = context.getResources().getIdentifier("status_bar_height", "dimen", "android");
            WindowManager.LayoutParams l = new WindowManager.LayoutParams(Math.min(context.getResources().getDisplayMetrics().widthPixels - p * 2, Math.round(420 * d)), WindowManager.LayoutParams.WRAP_CONTENT,
                    layer, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT);
            l.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            l.y = (id > 0 ? context.getResources().getDimensionPixelSize(id) : Math.round(28 * d)) + Math.round(6 * d);
            try {
                ((WindowManager) context.getSystemService(Context.WINDOW_SERVICE)).addView(b, l);
                bar = b;
            } catch (RuntimeException e) {
                bar = null;
            }
        } });
    }

    private TextView button(String text, int back, int front, final int kind, float d) {
        TextView v = new TextView(context);
        GradientDrawable g = new GradientDrawable();
        g.setColor(back);
        g.setCornerRadius(19 * d);
        v.setBackground(new android.graphics.drawable.InsetDrawable(g, Math.round(3 * d), 0, Math.round(3 * d), 0));
        v.setTextColor(front);
        v.setText(text);
        v.setTextSize(14);
        v.setGravity(Gravity.CENTER);
        v.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View x) {
            Owner o = owner;
            hide();
            if (o == null) return;
            if (kind == 0) o.stop();
            else o.answer(kind == 2);
        } });
        return v;
    }

    void hide() {
        if (bar == null) return;
        try {
            ((WindowManager) context.getSystemService(Context.WINDOW_SERVICE)).removeView(bar);
        } catch (RuntimeException ignored) {
            // It is gone already.
        }
        bar = null;
    }
}
