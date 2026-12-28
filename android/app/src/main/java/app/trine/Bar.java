package app.trine;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * What Trine shows on top of every app while it uses the phone: a small button at the edge. A tap opens it for a
 * moment, with what happens now and Stop. It can be dragged anywhere. Only a question opens it by itself.
 */
final class Bar {
    interface Owner { void stop(); void answer(boolean yes); }

    private static final int SMALL = 0, OPEN = 1, ASK = 2, DONE = 3;
    static volatile Owner owner;
    private final Context context;
    private final int layer;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile LinearLayout bar;
    private WindowManager.LayoutParams at;
    private TextView words;
    private volatile int state = DONE;
    private String text = "";
    /** Where the small button is: which edge, and how far down, from 0 to 1. */
    private boolean left;
    private float down = .32f;
    private final Runnable shrink = new Runnable() { @Override public void run() { if (bar != null && state == OPEN) draw(SMALL); } };

    Bar(Context c, int layer) {
        context = c;
        this.layer = layer;
    }

    /** Nothing may press Trine's own buttons. The small one goes to the other edge by itself. Not on the main thread. */
    boolean covers(float x, float y) {
        if (!over(x, y)) return false;
        if (state != SMALL && state != OPEN) return true;
        main.post(new Runnable() { @Override public void run() {
            if (bar == null || state == ASK || state == DONE) return;
            left = !left;
            draw(SMALL);
        } });
        Helpers.pause(250);
        return over(x, y);
    }

    private boolean over(float x, float y) {
        LinearLayout b = bar;
        if (b == null) return false;
        int[] p = new int[2];
        b.getLocationOnScreen(p);
        return x > p[0] - 8 && y > p[1] - 8 && x < p[0] + b.getWidth() + 8 && y < p[1] + b.getHeight() + 8;
    }

    /** Says what happens now. As a question it has No and Yes. An empty text takes everything away. */
    void say(final String t, final boolean ask) {
        main.post(new Runnable() { @Override public void run() {
            if (t.isEmpty()) { state = DONE; hide(); return; }
            text = t;
            if (ask) draw(ASK);
            // The start is shown for a moment, so that everybody knows where Stop is.
            else if (state == ASK) draw(SMALL);
            else if (bar == null || state == DONE) open();
            else if (state == OPEN) words.setText(t);
            else bar.setContentDescription("Trine: " + t);
        } });
    }

    /** The last words. The app takes them away after a few seconds. */
    void done(final String t) {
        main.post(new Runnable() { @Override public void run() {
            text = t;
            draw(DONE);
        } });
    }

    private void open() {
        draw(OPEN);
        main.postDelayed(shrink, 3000);
    }

    private int px(float dp) { return Math.round(dp * context.getResources().getDisplayMetrics().density); }

    private void draw(int next) {
        hide();
        state = next;
        android.graphics.Point s = new android.graphics.Point();
        WindowManager m = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
        m.getDefaultDisplay().getRealSize(s);
        LinearLayout b = new LinearLayout(context);
        b.setOrientation(next == ASK ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        b.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable back = new GradientDrawable();
        back.setColor(next == SMALL ? 0xb3000000 : 0xf0000000);
        back.setCornerRadius(px(next == SMALL ? 20 : 22));
        back.setStroke(Math.max(1, px(1)), 0x40ffffff);
        b.setBackground(back);
        int wide = Math.min(s.x - px(24), px(next == ASK ? 340 : 280));
        if (next == SMALL) {
            wide = px(40);
            b.addView(new Mark(context), new LinearLayout.LayoutParams(px(40), px(40)));
            b.setContentDescription("Trine: " + text);
        } else {
            b.setPadding(px(14), px(6), px(6), px(6));
            words = new TextView(context);
            words.setTextColor(0xffededed);
            words.setTextSize(13);
            words.setMaxLines(next == ASK ? 6 : 2);
            words.setEllipsize(android.text.TextUtils.TruncateAt.END);
            words.setMinHeight(px(32));
            words.setGravity(Gravity.CENTER_VERTICAL);
            words.setText(text);
            b.addView(words, new LinearLayout.LayoutParams(next == ASK ? LinearLayout.LayoutParams.MATCH_PARENT : 0, LinearLayout.LayoutParams.WRAP_CONTENT, next == ASK ? 0 : 1));
            if (next == OPEN) b.addView(button("Stop", 0xfff0787b, 0xff1a0506, 0), new LinearLayout.LayoutParams(px(66), px(34)));
            if (next == ASK) {
                LinearLayout row = new LinearLayout(context);
                row.setPadding(0, px(6), px(8), px(4));
                row.addView(button("No", 0xff2a2a2d, 0xffededed, 1), new LinearLayout.LayoutParams(0, px(42), 1));
                row.addView(button("Yes", 0xffededed, 0xff131416, 2), new LinearLayout.LayoutParams(0, px(42), 1));
                b.addView(row);
            }
        }
        at = new WindowManager.LayoutParams(wide, WindowManager.LayoutParams.WRAP_CONTENT, layer, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT);
        at.gravity = Gravity.TOP | Gravity.LEFT;
        at.x = next == SMALL || next == OPEN ? left ? px(4) : s.x - wide - px(4) : (s.x - wide) / 2;
        int id = context.getResources().getIdentifier("status_bar_height", "dimen", "android");
        at.y = next == SMALL || next == OPEN ? Math.round(down * s.y) : (id > 0 ? context.getResources().getDimensionPixelSize(id) : px(28)) + px(6);
        b.setOnTouchListener(new Drag(m, s));
        try {
            m.addView(b, at);
            bar = b;
        } catch (RuntimeException e) {
            bar = null;
        }
    }

    /** Follows the finger. The small one goes to the nearer edge afterwards, and opens when it was only tapped. */
    private final class Drag implements View.OnTouchListener {
        private final WindowManager m;
        private final android.graphics.Point s;
        private float fromX, fromY;
        private int x, y;
        private boolean moved;

        Drag(WindowManager m, android.graphics.Point s) {
            this.m = m;
            this.s = s;
        }

        @Override public boolean onTouch(View v, MotionEvent e) {
            if (v != bar) return false;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    fromX = e.getRawX();
                    fromY = e.getRawY();
                    x = at.x;
                    y = at.y;
                    moved = false;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float dx = e.getRawX() - fromX, dy = e.getRawY() - fromY;
                    if (!moved && Math.hypot(dx, dy) < ViewConfiguration.get(context).getScaledTouchSlop()) return true;
                    moved = true;
                    put(v, Math.round(x + dx), Math.round(y + dy));
                    return true;
                case MotionEvent.ACTION_UP:
                    if (state == SMALL) {
                        if (!moved) { open(); return true; }
                        left = at.x + v.getWidth() / 2 < s.x / 2;
                        put(v, left ? px(4) : s.x - v.getWidth() - px(4), at.y);
                    }
                    if (moved && (state == SMALL || state == OPEN)) down = at.y / (float) s.y;
                    else if (!moved && state == OPEN) { main.removeCallbacks(shrink); draw(SMALL); }
                    return true;
                default:
                    return true;
            }
        }

        private void put(View v, int x, int y) {
            at.x = Math.max(0, Math.min(s.x - v.getWidth(), x));
            at.y = Math.max(0, Math.min(s.y - v.getHeight(), y));
            m.updateViewLayout(v, at);
        }
    }

    /** Trine's three blocks. */
    private static final class Mark extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        Mark(Context c) { super(c); }

        @Override protected void onDraw(Canvas c) {
            float u = getWidth() / 40f, r = 1.6f * u;
            p.setColor(0xffededed);
            c.drawRoundRect(10 * u, 12 * u, 22.6f * u, 18 * u, r, r, p);
            c.drawRoundRect(24 * u, 12 * u, 30 * u, 18 * u, r, r, p);
            c.drawRoundRect(17 * u, 19.4f * u, 23 * u, 29 * u, r, r, p);
        }
    }

    private TextView button(String label, int back, int front, final int kind) {
        TextView v = new TextView(context);
        GradientDrawable g = new GradientDrawable();
        g.setColor(back);
        g.setCornerRadius(px(17));
        v.setBackground(new android.graphics.drawable.InsetDrawable(g, px(3), 0, px(3), 0));
        v.setTextColor(front);
        v.setText(label);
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
        main.removeCallbacks(shrink);
        View b = bar;
        bar = null;
        if (b == null) return;
        try {
            ((WindowManager) context.getSystemService(Context.WINDOW_SERVICE)).removeView(b);
        } catch (RuntimeException ignored) {
            // It is gone already.
        }
    }
}
