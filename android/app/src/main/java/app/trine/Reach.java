package app.trine;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import java.io.IOException;
import java.util.Locale;

/** A way to see the phone's screen and to use other apps: through {@link Wire}. */
interface Reach {
    String OWN = "This is Trine itself. Press home or open an app first.", ASKS = "Android asks the user something here. Only the user can answer it.",
            BAR = "Trine's own bar is there. Scroll the page a little, or go another way.";

    /** "width height base64" of a JPEG that is at most so wide. With calm, once the screen rests, or after so many milliseconds without a change. */
    String shot(int most, int quality, int calm) throws IOException;

    /** The same lines as for a computer: "click 0 x y left 1", "drag 0 x y x y", "scroll 0 x y n", "key 0 back", "type 0" and the text below. */
    void act(String line, boolean ai) throws IOException;

    String open(String app) throws IOException;

    void say(String text, boolean ask);

    void done(String text);

    /** Rules that do not depend on the way. */
    final class Rules {
        /** Places where Android asks for the user's word. */
        static boolean reserved(String p) {
            return p.contains("permissioncontroller") || p.contains("packageinstaller") || p.equals("com.miui.securitycenter");
        }

        static int place(String v, int of) { return Math.round(Math.max(1, Math.min(of - 2, Float.parseFloat(v) * of))); }

        /** Where a finger starts and ends to scroll n steps. It goes the other way and stays away from the edges. */
        static int[] roll(int y, int n, int height) {
            float way = -n * height * .07f, top = height * .12f, end = height * .88f, from = Math.max(top, Math.min(end, y)), to = Math.max(top, Math.min(end, from + way));
            if (Math.abs(to - from) < Math.min(Math.abs(way), height * .3f)) {
                from = way < 0 ? end : top;
                to = Math.max(top, Math.min(end, from + way));
            }
            return new int[]{Math.round(from), Math.round(to)};
        }

        private static String plain(String s) { return java.text.Normalizer.normalize(s.trim().toLowerCase(Locale.ROOT), java.text.Normalizer.Form.NFD).replaceAll("\\p{M}", ""); }

        /** The package and the name of an app, by the name under its icon. */
        static String[] find(Context c, String name) throws IOException {
            PackageManager m = c.getPackageManager();
            // A "=" in front wants the exact name, or its beginning.
            boolean exact = name.startsWith("=");
            if (exact) name = name.substring(1);
            String want = plain(name);
            String[] best = null;
            int rank = 9;
            for (ResolveInfo r : m.queryIntentActivities(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)) {
                String t = String.valueOf(r.loadLabel(m)), k = plain(t);
                int now = k.equals(want) ? 0 : k.startsWith(want) ? 1 : k.contains(want) || want.contains(k) && k.length() > 2 ? 2 : 9;
                if (now < rank && !(exact && now > 1)) { rank = now; best = new String[]{r.activityInfo.packageName, t, r.activityInfo.name}; }
            }
            if (best == null || want.isEmpty()) throw new IOException("There is no app called “" + name + "” on this phone.");
            return best;
        }
    }
}
