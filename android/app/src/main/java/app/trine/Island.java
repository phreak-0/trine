package app.trine;

import android.app.Notification;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Shows Trine's notifications in the island at the top of the screen. Xiaomi's own island takes extra words with the
 * notification, and only from apps that it lets in. Since Android 16 any app may ask for a place in the status bar,
 * and newer HyperOS versions draw that as an island too. Without either, it is an ordinary notification.
 */
final class Island {
    private static final String PIC = "miui.focus.pic_trine";
    /** 0 unknown, 1 Xiaomi lets Trine in, 2 it does not. */
    private static volatile int focus;
    private static volatile long asked;

    private Island() {}

    /** Asks Xiaomi's system once in a while, because this can be slow and the user can change it. */
    static void look(final Context c) {
        if (focus != 0 && System.currentTimeMillis() - asked < 600000) return;
        asked = System.currentTimeMillis();
        new Thread() { @Override public void run() { focus = allowed(c) ? 1 : 2; } }.start();
    }

    /** HyperOS 3 or newer. */
    static boolean has(Context c) {
        try {
            return Settings.System.getInt(c.getContentResolver(), "notification_focus_protocol", 0) >= 3;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static boolean allowed(Context c) {
        if (!has(c)) return false;
        try {
            Bundle q = new Bundle();
            q.putString("package", c.getPackageName());
            Bundle a = c.getContentResolver().call(Uri.parse("content://miui.statusbar.notification.public"), "canShowFocus", null, q);
            return a != null && a.getBoolean("canShowFocus", false);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** "xiaomi", "android" or "" for none, for the settings. */
    static String way(Context c) {
        look(c);
        if (focus == 1) return "xiaomi";
        return Build.VERSION.SDK_INT >= 36 ? "android" : "";
    }

    /** What the island shows when it is small: the logo, and `brief`. `stays` is for work that goes on. */
    static Notification.Builder dress(Context c, Notification.Builder b, String title, String text, String brief, boolean stays) {
        look(c);
        if (focus == 1) {
            Bundle pics = new Bundle(), more = new Bundle();
            pics.putParcelable(PIC, logo(c));
            more.putBundle("miui.focus.pics", pics);
            more.putString("miui.focus.param", words(title, text, brief, stays));
            b.addExtras(more);
        } else if (Build.VERSION.SDK_INT >= 36) {
            // By name, so that it also works with older tools. Android wants such a notification to be a lasting one.
            Bundle more = new Bundle();
            more.putBoolean("android.requestPromotedOngoing", true);
            more.putString("android.shortCriticalText", brief);
            b.addExtras(more).setOngoing(true);
        }
        return b;
    }

    /** The logo without the empty space that a launcher wants around it. */
    private static Icon logo(Context c) {
        Bitmap b = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888);
        Drawable d = c.getDrawable(c.getResources().getIdentifier("ic_front", "drawable", c.getPackageName()));
        if (d != null) {
            d.setBounds(-58, -58, 154, 154);
            d.draw(new Canvas(b));
        }
        return Icon.createWithBitmap(b);
    }

    /** True when a finished thing has to become an ordinary notification again after a moment in the status bar. */
    static boolean settles() { return focus != 1 && Build.VERSION.SDK_INT >= 36; }

    static String words(String title, String text, String brief, boolean stays) {
        try {
            JSONObject pic = new JSONObject().put("type", 1).put("pic", PIC);
            JSONObject island = new JSONObject().put("islandProperty", 1).put("islandTimeout", stays ? 3600 : 12)
                    .put("bigIslandArea", new JSONObject().put("imageTextInfoLeft", new JSONObject().put("type", 1).put("picInfo", pic).put("textInfo", new JSONObject().put("title", cut(title, 24)))).put("textInfo", new JSONObject().put("title", cut(brief, 12))))
                    .put("smallIslandArea", new JSONObject().put("picInfo", pic));
            JSONObject all = new JSONObject().put("protocol", 1).put("business", "trine").put("updatable", stays).put("enableFloat", !stays).put("islandFirstFloat", !stays).put("filterWhenNoPermission", false)
                    .put("ticker", cut(title, 40)).put("tickerPic", PIC).put("aodTitle", cut(title, 40)).put("aodPic", PIC)
                    .put("baseInfo", new JSONObject().put("type", 2).put("title", cut(title, 60)).put("content", cut(text, 300))).put("param_island", island);
            return new JSONObject().put("param_v2", all).toString();
        } catch (JSONException e) {
            return "{}";
        }
    }

    private static String cut(String t, int n) { return t == null ? "" : t.length() <= n ? t : t.substring(0, n - 1) + "…"; }
}
