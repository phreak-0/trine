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
    static final int VERSION = 1;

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

    private static final Pattern NUMBERS = Pattern.compile("\\d{1,5}( \\d{1,5}){1,4}"), NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+");

    private static byte[] act(String what, String text) throws IOException {
        switch (what) {
            case "hello": return String.valueOf(VERSION).getBytes(StandardCharsets.UTF_8);
            case "quit": return new byte[0];
            case "shot": return run("screencap");
            case "tap": return touch(1, "input", "tap", text);
            case "swipe": return touch(4, "input", "swipe", text);
            case "key":
                if (!text.matches("\\d{1,3}")) throw new IOException("This key is not known.");
                return input("input", "keyevent", text);
            case "text":
                if (!text.matches("[ -~]{1,500}")) throw new IOException("This text has to be pasted.");
                return input("input", "text", text.replace(" ", "%s"));
            case "notifications": return run("cmd", "statusbar", "expand-notifications");
            case "start":
                if (!NAME.matcher(text).matches()) throw new IOException("This is not an app.");
                return run("monkey", "-p", text, "-c", "android.intent.category.LAUNCHER", "1");
            // Trine's bar with the Stop button may show on top of other apps.
            case "bar": return run("appops", "set", "app.trine", "SYSTEM_ALERT_WINDOW", "allow");
            case "front": return find("(?:topResumedActivity|mResumedActivity|ResumedActivity)[=:][^\\n]*? ([A-Za-z0-9_.]+)/", "dumpsys", "activity", "activities");
            case "field": return find("inputType=0x([0-9a-fA-F]+)", "dumpsys", "input_method");
            default: throw new IOException("This is not known.");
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
        if (s.contains("INJECT_EVENTS") || s.contains("SecurityException")) throw new IOException("Android does not let wireless debugging touch the screen yet. In Developer options, also turn on “USB debugging (Security settings)”. Xiaomi phones need this.");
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
