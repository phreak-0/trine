package app.trine;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Runs outside of the app, with the rights of "adb shell", after the user paired Trine through wireless debugging.
 * It can touch, press keys, read the screen and open apps, and nothing else. Only who knows the secret can use it:
 * it sends a random number and wants that number sealed with the secret. No Android classes, so that tests can run it.
 */
final class Shell {
    static final int VERSION = 2;

    public static void main(String[] a) throws Exception {
        int port = Integer.parseInt(a[0]);
        final byte[] secret = a[1].getBytes(StandardCharsets.UTF_8);
        final File app = new File(a[2]);
        try (ServerSocket s = new ServerSocket()) {
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), port));
            while (true) {
                final Socket c = s.accept();
                // An update or a removal of Trine ends this one.
                if (!app.exists()) System.exit(0);
                Thread t = new Thread(new Runnable() { @Override public void run() {
                    try (Socket x = c) {
                        x.setSoTimeout(20000);
                        x.setTcpNoDelay(true);
                        serve(new DataInputStream(x.getInputStream()), new DataOutputStream(x.getOutputStream()), secret);
                    } catch (Exception ignored) {
                        // The next one starts anew.
                    }
                } });
                t.setDaemon(true);
                t.start();
            }
        }
    }

    static byte[] seal(byte[] secret, byte[] once) throws Exception {
        Mac m = Mac.getInstance("HmacSHA256");
        m.init(new SecretKeySpec(secret, "HmacSHA256"));
        return m.doFinal(once);
    }

    private static void serve(DataInputStream in, DataOutputStream out, byte[] secret) throws Exception {
        byte[] once = new byte[32], got = new byte[32];
        new SecureRandom().nextBytes(once);
        out.write(once);
        out.flush();
        in.readFully(got);
        if (!MessageDigest.isEqual(got, seal(secret, once))) return;
        String[] w = in.readUTF().split(" ", 2);
        byte[] r;
        boolean ok = true;
        try {
            r = act(w[0], w.length > 1 ? w[1] : "");
        } catch (IOException | RuntimeException e) {
            ok = false;
            r = String.valueOf(e.getMessage()).getBytes(StandardCharsets.UTF_8);
        }
        out.writeBoolean(ok);
        out.writeInt(r.length);
        out.write(r);
        out.flush();
        if (w[0].equals("quit")) System.exit(0);
    }

    private static final String XIAOMI = "Android does not let wireless debugging touch the screen yet. In Developer options, also turn on “USB debugging (Security settings)”. Xiaomi phones need this.";
    private static final Pattern NUMBERS = Pattern.compile("\\d{1,5}( \\d{1,5}){1,4}"), NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+");

    private static byte[] act(String what, String text) throws IOException {
        switch (what) {
            case "hello": return String.valueOf(VERSION).getBytes(StandardCharsets.UTF_8);
            case "quit": return new byte[0];
            case "shot": return shot(text.isEmpty() ? 0 : Math.min(4000, Integer.parseInt(text)));
            case "tap": return Fast.touch(places(2, text)) ? new byte[0] : touch(1, "input", "tap", text);
            case "swipe": return Fast.touch(places(5, text)) ? new byte[0] : touch(4, "input", "swipe", text);
            case "key":
                if (!text.matches("\\d{1,3}")) throw new IOException("This key is not known.");
                return Fast.key(Integer.parseInt(text)) ? new byte[0] : input("input", "keyevent", text);
            case "text":
                if (!text.matches("[ -~]{1,500}")) throw new IOException("This text has to be pasted.");
                return input("input", "text", text.replace(" ", "%s"));
            case "notifications": return run("cmd", "statusbar", "expand-notifications");
            case "start":
                String[] at = text.split("/");
                last = dots(run("screencap"));
                if (at.length > 2 || !NAME.matcher(at[0]).matches() || at.length > 1 && !NAME.matcher(at[1]).matches()) throw new IOException("This is not an app.");
                if (at.length > 1) {
                    String said = new String(run("cmd", "activity", "start-activity", "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", "-f", "0x10200000", "-n", text), StandardCharsets.UTF_8);
                    if (said.contains("Starting") && !said.contains("Error")) return new byte[0];
                }
                return run("monkey", "-p", at[0], "-c", "android.intent.category.LAUNCHER", "1");
            // Trine's bar with the Stop button may show on top of other apps.
            case "bar": return run("appops", "set", "app.trine", "SYSTEM_ALERT_WINDOW", "allow");
            case "front":
                String f = Fast.front();
                if (f != null) return f.getBytes(StandardCharsets.UTF_8);
                return find("(?:topResumedActivity|mResumedActivity|ResumedActivity)[=:][^\\n]*? ([A-Za-z0-9_.]+)/", "dumpsys", "activity", "activities");
            case "field": return find("inputType=0x([0-9a-fA-F]+)", "dumpsys", "input_method");
            default: throw new IOException("This is not known.");
        }
    }

    /** The screen as it is, or once nothing moves any more. "idle" is how long to wait for a first change. */
    private static byte[] last;

    private static synchronized byte[] shot(int idle) throws IOException {
        long from = System.nanoTime(), since = from;
        // An app that opens often shows an empty screen first, so it has to rest for longer.
        long still = idle >= 2000 ? 320 : 70;
        byte[] before = last, one = null;
        boolean moved = false;
        while (true) {
            byte[] raw = run("screencap"), now = dots(raw);
            long late = (System.nanoTime() - from) / 1000000;
            moved |= before != null && stirred(before, now);
            if (one != null && stirred(one, now)) since = System.nanoTime();
            boolean rests = one != null && (System.nanoTime() - since) / 1000000 >= still;
            if (idle == 0 || now.length == 0 || rests && (moved || late >= idle) || late >= Math.max(1500, idle)) {
                if (idle > 0) last = now;
                return raw;
            }
            one = now;
        }
    }

    /** 18 by 32 places of the picture, as grey. Empty when the format is unknown. */
    static byte[] dots(byte[] raw) {
        if (raw.length < 20) return new byte[0];
        java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(raw).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        long w = b.getInt(0), h = b.getInt(4), size = w * h * 4;
        if (w < 18 || h < 32 || w > 20000 || h > 20000 || raw.length < size + 12) return new byte[0];
        byte[] o = new byte[576];
        int head = (int) (raw.length - size);
        // Every place is the middle of 5 by 5 samples, so that thin things count too.
        for (int i = 0; i < 576; i++) {
            int sum = 0;
            for (int k = 0; k < 25; k++) {
                int x = (int) ((i % 18 + (k % 5 + .5) / 5) * w / 18), y = (int) ((i / 18 + (k / 5 + .5) / 5) * h / 32), p = head + (int) ((y * w + x) * 4);
                sum += (raw[p] & 255) * 3 + (raw[p + 1] & 255) * 6 + (raw[p + 2] & 255);
            }
            o[i] = (byte) (sum / 250);
        }
        return o;
    }

    static boolean stirred(byte[] a, byte[] b) {
        if (a.length != b.length) return true;
        int n = 0;
        // The first row is the status bar with its clock.
        for (int i = 18; i < a.length; i++) if (Math.abs((a[i] & 255) - (b[i] & 255)) > 5) n++;
        return n > 1;
    }

    private static int[] places(int most, String numbers) throws IOException {
        String[] n = numbers.split(" ");
        if (!NUMBERS.matcher(numbers).matches() || n.length != most) throw new IOException("The place is missing.");
        int[] o = new int[n.length];
        for (int i = 0; i < o.length; i++) o[i] = Integer.parseInt(n[i]);
        return o;
    }

    /**
     * The same as the commands, straight through Android's own services: a few milliseconds instead of starting a program.
     * Every part may be missing on some version of Android. Then it says so, and the command does it.
     */
    private static final class Fast {
        private static Object manager;
        private static java.lang.reflect.Method inject;
        private static boolean off;

        private static synchronized boolean send(Object event) throws IOException {
            try {
                if (inject == null) {
                    Class<?> c;
                    try { c = Class.forName("android.hardware.input.InputManagerGlobal"); } catch (ClassNotFoundException e) { c = Class.forName("android.hardware.input.InputManager"); }
                    manager = c.getMethod("getInstance").invoke(null);
                    inject = c.getMethod("injectInputEvent", Class.forName("android.view.InputEvent"), int.class);
                }
                if (Boolean.TRUE.equals(inject.invoke(manager, event, 0))) return true;
            } catch (java.lang.reflect.InvocationTargetException e) {
                if (e.getCause() instanceof SecurityException) throw new IOException(XIAOMI);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                // The command does it.
            }
            off = true;
            return false;
        }

        private static long now() throws ReflectiveOperationException { return (Long) Class.forName("android.os.SystemClock").getMethod("uptimeMillis").invoke(null); }

        private static boolean finger(long down, int action, float x, float y) throws IOException, ReflectiveOperationException {
            Class<?> c = Class.forName("android.view.MotionEvent");
            Object e = c.getMethod("obtain", long.class, long.class, int.class, float.class, float.class, int.class).invoke(null, down, now(), action, x, y, 0);
            c.getMethod("setSource", int.class).invoke(e, 0x1002);
            return send(e);
        }

        /** x y for a tap, or x y x y milliseconds for a swipe. */
        static boolean touch(int[] p) throws IOException {
            if (off) return false;
            boolean began = false;
            try {
                long down = now();
                if (!finger(down, 0, p[0], p[1])) return false;
                began = true;
                float x = p[0], y = p[1];
                if (p.length == 2) Thread.sleep(35);
                else for (long end = down + p[4], t; (t = now()) < end; Thread.sleep(8)) {
                    float k = (t - down) / (float) p[4];
                    x = p[0] + (p[2] - p[0]) * k;
                    y = p[1] + (p[3] - p[1]) * k;
                    if (p[0] != p[2] || p[1] != p[3]) finger(down, 2, x, y);
                }
                if (p.length > 2) { x = p[2]; y = p[3]; }
                finger(down, 1, x, y);
                return true;
            } catch (ReflectiveOperationException | InterruptedException | LinkageError e) {
                off = true;
                return began;
            }
        }

        static boolean key(int code) throws IOException {
            if (off) return false;
            try {
                long t = now();
                java.lang.reflect.Constructor<?> k = Class.forName("android.view.KeyEvent").getConstructor(long.class, long.class, int.class, int.class, int.class, int.class, int.class, int.class, int.class, int.class);
                return send(k.newInstance(t, t, 0, code, 0, 0, -1, 0, 0, 0x101)) && send(k.newInstance(t, now(), 1, code, 0, 0, -1, 0, 0, 0x101));
            } catch (ReflectiveOperationException | LinkageError e) {
                off = true;
                return false;
            }
        }

        /** The package of the app in front, or null when Android does not say. */
        static String front() {
            try {
                Object s = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null), i;
                Class<?> c = Class.forName("android.app.IActivityTaskManager");
                try { i = c.getMethod("getFocusedRootTaskInfo").invoke(s); } catch (NoSuchMethodException e) { i = c.getMethod("getFocusedStackInfo").invoke(s); }
                Object top = i.getClass().getField("topActivity").get(i);
                return top == null ? null : (String) top.getClass().getMethod("getPackageName").invoke(top);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                return null;
            }
        }
    }

    private static byte[] touch(int least, String a, String b, String numbers) throws IOException {
        String[] n = numbers.split(" ");
        if (!NUMBERS.matcher(numbers).matches() || n.length <= least) throw new IOException("The place is missing.");
        String[] c = new String[n.length + 2];
        c[0] = a;
        c[1] = b;
        System.arraycopy(n, 0, c, 2, n.length);
        return input(c);
    }

    private static byte[] input(String... c) throws IOException {
        String s = new String(run(c), StandardCharsets.UTF_8);
        if (s.contains("INJECT_EVENTS") || s.contains("SecurityException")) throw new IOException(XIAOMI);
        return new byte[0];
    }

    private static byte[] find(String pattern, String... c) throws IOException {
        Matcher m = Pattern.compile(pattern).matcher(new String(run(c), StandardCharsets.UTF_8));
        return (m.find() ? m.group(1) : "").getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] run(String... c) throws IOException {
        // Errors matter only for touches. A picture must not get text mixed in.
        final Process p = new ProcessBuilder(c).redirectErrorStream(!c[0].equals("screencap")).start();
        p.getOutputStream().close();
        ByteArrayOutputStream o = new ByteArrayOutputStream(1 << 16);
        byte[] b = new byte[1 << 16];
        try (InputStream in = p.getInputStream()) {
            for (int n; (n = in.read(b)) > 0; ) if (o.size() < 64 << 20) o.write(b, 0, n);
        } finally {
            p.destroy();
        }
        return o.toByteArray();
    }
}
