package app.trine;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Point;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Bundle;
import android.util.Base64;
import android.view.WindowManager;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Uses the phone through its own wireless debugging. There is no accessibility service: Google Play Protect blocks apps with one.
 * The user pairs Trine once with the code that Android shows. Google's adb then starts {@link Shell} and ends again.
 */
final class Wire implements Reach {
    interface Tell { void say(String text, String kind); }

    private static final String CONNECT = "_adb-tls-connect._tcp", PAIR = "_adb-tls-pairing._tcp";
    private final Context app;
    private static final String ADB_SHA = "da34ede1747352d93aff56e5132a943c0f67a5c5b3d0896ea77d3eb315923f1b";
    private final File got, adb, home;
    private final SharedPreferences kept;
    private final Bar bar;
    private volatile boolean up;
    private volatile int going, connectAt, pairAt;
    private volatile String code;

    Wire(Context c, File adb) {
        app = c.getApplicationContext();
        got = adb;
        // Outside of the folder that AIs can work in: whoever has these keys can use wireless debugging.
        home = new File(app.getFilesDir(), "wire");
        this.adb = new File(home, "adb");
        kept = app.getSharedPreferences("wire", 0);
        bar = new Bar(app, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY);
    }

    boolean up() { return up; }

    boolean busy() { return going > 0; }

    /** Is the helper still there? Not on the main thread. */
    boolean check() {
        try {
            up = kept.getInt("port", 0) > 0 && Integer.parseInt(text("hello")) >= Shell.VERSION;
        } catch (IOException | RuntimeException e) {
            up = false;
        }
        return up;
    }

    void end() {
        going = 0;
        try { ask("quit"); } catch (IOException ignored) { }
        up = false;
        bar.say("", false);
    }

    private byte[] ask(String line) throws IOException {
        try {
            return ShellCall.ask(kept.getInt("port", 0), kept.getString("secret", ""), line);
        } catch (java.net.ConnectException e) {
            up = false;
            throw new IOException("Wireless debugging has ended. Start it again under Settings, This phone.");
        }
    }

    private String text(String line) throws IOException { return new String(ask(line), StandardCharsets.UTF_8).trim(); }

    // ------------------------------------------------------------ pairing and starting

    /** Runs until the helper is there, the user stops it, or ten minutes are over. */
    void start(final Tell tell) {
        final int turn = ++going;
        final NsdManager nsd = (NsdManager) app.getSystemService(Context.NSD_SERVICE);
        connectAt = pairAt = 0;
        code = null;
        List<NsdManager.DiscoveryListener> found = new ArrayList<>();
        final String word = Long.toHexString(new SecureRandom().nextLong());
        final String action = "app.trine.CODE";
        BroadcastReceiver answer = new BroadcastReceiver() { @Override public void onReceive(Context c, Intent i) {
            Bundle b = RemoteInput.getResultsFromIntent(i);
            if (b == null || !word.equals(i.getStringExtra("word"))) return;
            String t = String.valueOf(b.getCharSequence("code")).replaceAll("\\D", "");
            if (t.length() == 6) code = t;
            else note(word, "The code has six digits. Try again.");
        } };
        try {
            ready();
            app.registerReceiver(answer, new IntentFilter(action));
            found.add(look(nsd, CONNECT));
            found.add(look(nsd, PAIR));
            tell.say("Turn on Wireless debugging in Developer options.", "wait");
            int tried = 0, asked = 0;
            for (long end = System.currentTimeMillis() + 600000; System.currentTimeMillis() < end && going == turn; Thread.sleep(300)) {
                int c = connectAt, p = pairAt;
                if (c > 0 && c != tried) {
                    tried = c;
                    tell.say("Connecting", "wait");
                    if (open(c)) { tell.say("Ready", "done"); return; }
                    tell.say("Now tap “Pair device with pairing code” there. Then type the code into Trine’s notification.", "wait");
                }
                if (p > 0 && p != asked) {
                    asked = p;
                    note(word, "Type the six digits here while Android shows them.");
                } else if (p == 0 && asked > 0 && code == null) {
                    asked = 0;
                    clear();
                }
                String t = code;
                if (t != null && p > 0) {
                    code = null;
                    note(word, "Checking the code");
                    tell.say("Checking the code", "wait");
                    String said = run(20, "pair", "127.0.0.1:" + p, t);
                    if (said.contains("Successfully paired")) {
                        clear();
                        tell.say("Paired. Connecting", "wait");
                        tried = 0;
                    } else {
                        note(word, "That did not work. Check the code and type it again.");
                        tell.say("The code did not work. Try again with the code that Android shows now.", "wait");
                    }
                }
            }
            if (going == turn) tell.say("Wireless debugging was not found. Is it on, and is the phone on Wi-Fi?", "bad");
        } catch (IOException | RuntimeException e) {
            if (going == turn) tell.say(String.valueOf(e.getMessage()), "bad");
        } catch (InterruptedException e) {
            tell.say("Stopped", "bad");
        } finally {
            for (NsdManager.DiscoveryListener l : found) try { nsd.stopServiceDiscovery(l); } catch (RuntimeException ignored) { }
            try { app.unregisterReceiver(answer); } catch (RuntimeException ignored) { }
            clear();
            // The connection of adb is open to every app on the phone, so it does not stay.
            try { run(5, "kill-server"); } catch (IOException ignored) { }
            if (going == turn) going = 0;
        }
    }

    void stop() { going = 0; }

    private boolean open(int port) throws IOException {
        String at = "127.0.0.1:" + port;
        String said = run(12, "connect", at);
        if (!said.contains("connected to") || said.contains("failed")) return false;
        if (!run(8, "-s", at, "get-state").contains("device")) return false;
        byte[] b = new byte[24];
        SecureRandom r = new SecureRandom();
        r.nextBytes(b);
        String secret = Base64.encodeToString(b, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        int mine = 20000 + r.nextInt(12000);
        String apk = app.getPackageCodePath();
        try { ask("quit"); } catch (IOException ignored) { }
        kept.edit().putInt("port", mine).putString("secret", secret).commit();
        run(10, "-s", at, "shell", "CLASSPATH='" + apk + "' setsid app_process /system/bin --nice-name=trine_hands app.trine.Shell " + mine + " '" + secret + "' '" + apk + "' >/dev/null 2>&1 </dev/null &");
        for (int i = 0; i < 25; i++) {
            Helpers.pause(300);
            if (check()) {
                try { ask("bar"); } catch (IOException ignored) { }
                return true;
            }
        }
        throw new IOException("Android connected, but Trine's helper did not start.");
    }

    private NsdManager.DiscoveryListener look(final NsdManager nsd, final String type) {
        NsdManager.DiscoveryListener l = new NsdManager.DiscoveryListener() {
            @Override public void onDiscoveryStarted(String t) { }
            @Override public void onDiscoveryStopped(String t) { }
            @Override public void onStartDiscoveryFailed(String t, int e) { }
            @Override public void onStopDiscoveryFailed(String t, int e) { }
            @Override public void onServiceLost(NsdServiceInfo i) { set(type, 0); }
            @Override public void onServiceFound(NsdServiceInfo i) { resolve(nsd, type, i, 0); }
        };
        nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, l);
        return l;
    }

    private void set(String type, int port) {
        if (type.equals(PAIR)) pairAt = port;
        else connectAt = port;
    }

    private void resolve(final NsdManager nsd, final String type, final NsdServiceInfo i, final int again) {
        nsd.resolveService(i, new NsdManager.ResolveListener() {
            @Override public void onResolveFailed(final NsdServiceInfo x, int e) {
                // Android resolves one at a time.
                if (again < 5) new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() { @Override public void run() { resolve(nsd, type, i, again + 1); } }, 400);
            }
            @Override public void onServiceResolved(NsdServiceInfo x) { if (own(x.getHost())) set(type, x.getPort()); }
        });
    }

    /** Other phones on this Wi-Fi may have wireless debugging on too. */
    private static boolean own(InetAddress a) {
        try {
            return a != null && NetworkInterface.getByInetAddress(a) != null;
        } catch (IOException e) {
            return false;
        }
    }

    private String sum() throws IOException {
        try {
            return Helpers.hash(adb, "SHA-256");
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("The download could not be checked.");
        }
    }

    /** The download lies where commands of an AI could change it. So only a checked copy runs. */
    private void ready() throws IOException {
        home.mkdirs();
        if (adb.exists() && ADB_SHA.equals(sum())) return;
        java.nio.file.Files.copy(got.toPath(), adb.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        if (!ADB_SHA.equals(sum())) {
            adb.delete();
            new File(got.getParentFile(), ".ready").delete();
            throw new IOException("The download is damaged. Download it again.");
        }
        adb.setExecutable(true, true);
    }

    private String run(int secs, String... args) throws IOException {
        home.mkdirs();
        List<String> c = new ArrayList<>(Arrays.asList(adb.getPath(), "-P", "47621"));
        c.addAll(Arrays.asList(args));
        ProcessBuilder b = new ProcessBuilder(c).redirectErrorStream(true).directory(home);
        b.environment().put("HOME", home.getPath());
        b.environment().put("TMPDIR", home.getPath());
        b.environment().put("ANDROID_USER_HOME", home.getPath());
        b.environment().put("ADB_MDNS", "0");
        b.environment().put("ADB_LIBUSB", "0");
        // The server that adb leaves behind would hold a pipe open, so the answer goes into a file.
        File out = new File(home, "said");
        b.redirectOutput(out);
        Process p = b.start();
        p.getOutputStream().close();
        try {
            if (!p.waitFor(secs, TimeUnit.SECONDS)) p.destroy();
        } catch (InterruptedException e) {
            p.destroy();
            throw new IOException("Stopped");
        }
        return new String(java.nio.file.Files.readAllBytes(out.toPath()), StandardCharsets.UTF_8);
    }

    private void note(String word, String text) {
        NotificationManager m = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
        m.createNotificationChannel(new NotificationChannel("pair", "Pairing code", NotificationManager.IMPORTANCE_HIGH));
        PendingIntent send = PendingIntent.getBroadcast(app, 7, new Intent("app.trine.CODE").setPackage(app.getPackageName()).putExtra("word", word), PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0));
        Notification.Action type = new Notification.Action.Builder(null, "Type the code", send).addRemoteInput(new RemoteInput.Builder("code").setLabel("Six digits").build()).build();
        m.notify(5, new Notification.Builder(app, "pair").setSmallIcon(android.R.drawable.ic_lock_lock).setContentTitle("Pair Trine with this phone").setContentText(text).setStyle(new Notification.BigTextStyle().bigText(text)).setOnlyAlertOnce(true).addAction(type).build());
    }

    private void clear() { ((NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE)).cancel(5); }

    // ------------------------------------------------------------ using it

    @Override public void say(String text, boolean ask) { bar.say(text, ask); }

    @Override public void done(String text) { bar.done(text); }

    @Override public String shot(int most, int quality, int calm) throws IOException {
        byte[] b = ask(calm > 0 ? "shot " + calm : "shot");
        if (b.length < 20) throw new IOException("The screen could not be read. Is the phone locked?");
        ByteBuffer n = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
        int w = n.getInt(0), h = n.getInt(4), format = n.getInt(8), size = w * h * 4;
        // Rows of red, green, blue and alpha after a short head, which is longer on newer versions.
        if (w < 1 || h < 1 || w > 20000 || h > 20000 || format != 1 && format != 2 || b.length < size + 12) throw new IOException("The screen has a format that Trine does not know.");
        Bitmap p = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        p.copyPixelsFromBuffer(ByteBuffer.wrap(b, b.length - size, size).slice());
        if (w > most) p = Bitmap.createScaledBitmap(p, most, Math.round(h * (float) most / w), true);
        ByteArrayOutputStream o = new ByteArrayOutputStream(200000);
        p.compress(Bitmap.CompressFormat.JPEG, quality, o);
        return p.getWidth() + " " + p.getHeight() + " " + Base64.encodeToString(o.toByteArray(), Base64.NO_WRAP);
    }

    @Override public void act(String line, boolean ai) throws IOException {
        String head = line, text = "";
        int cut = line.indexOf('\n');
        if (cut >= 0) { head = line.substring(0, cut); text = line.substring(cut + 1); }
        String[] w = head.split(" ");
        if (w[0].equals("move") || w[0].equals("glide")) return;
        if (w[0].equals("key")) { key(w[2]); return; }
        String front = text("front");
        if (front.equals(app.getPackageName())) throw new IOException(Reach.OWN);
        if (ai && Reach.Rules.reserved(front)) throw new IOException(Reach.ASKS);
        if (w[0].equals("type")) { type(text); return; }
        Point s = new Point();
        ((WindowManager) app.getSystemService(Context.WINDOW_SERVICE)).getDefaultDisplay().getRealSize(s);
        int x = Reach.Rules.place(w[2], s.x), y = Reach.Rules.place(w[3], s.y);
        if (bar.covers(x, y)) throw new IOException(Reach.BAR);
        if (w[0].equals("click")) {
            boolean held = w.length > 4 && w[4].equals("right");
            int times = w.length > 5 ? Math.max(1, Math.min(3, Integer.parseInt(w[5]))) : 1;
            for (int i = 0; i < times; i++) ask(held ? "swipe " + x + " " + y + " " + x + " " + y + " 600" : "tap " + x + " " + y);
        } else if (w[0].equals("drag")) ask("swipe " + x + " " + y + " " + Reach.Rules.place(w[4], s.x) + " " + Reach.Rules.place(w[5], s.y) + " 280");
        else if (w[0].equals("scroll")) {
            int[] r = Reach.Rules.roll(y, Integer.parseInt(w[4]), s.y);
            ask("swipe " + x + " " + r[0] + " " + x + " " + r[1] + " 220");
        } else throw new IOException("This action is not known.");
    }

    private void key(String k) throws IOException {
        if (k.equals("notifications")) { ask("notifications"); return; }
        int n = k.equals("back") || k.equals("esc") ? 4 : k.equals("home") || k.equals("super") ? 3 : k.equals("recents") || k.equals("alt+tab") ? 187 : k.equals("enter") ? 66 : k.equals("backspace") || k.equals("delete") ? 67 : 0;
        if (n == 0) throw new IOException("There is no key “" + k + "” on a phone.");
        ask("key " + n);
    }

    private void type(String text) throws IOException {
        if (secret(text("field"))) throw new IOException("This is a password field. Only the user types there.");
        String[] part = text.split("\n", -1);
        for (int i = 0; i < part.length; i++) {
            if (part[i].matches("[ -~&&[^%]]{1,400}")) ask("text " + part[i]);
            else if (!part[i].isEmpty()) {
                // Android's own command knows only plain letters. Everything else goes through the clipboard.
                ((ClipboardManager) app.getSystemService(Context.CLIPBOARD_SERVICE)).setPrimaryClip(ClipData.newPlainText("Trine", part[i]));
                Helpers.pause(60);
                ask("key 279");
            }
            if (i + 1 < part.length) ask("key 66");
        }
    }

    /** Android's number for the kind of a text field. */
    static boolean secret(String hex) {
        if (hex.isEmpty()) return false;
        try {
            long t = Long.parseLong(hex, 16), kind = t & 15, variation = t & 0xff0;
            return kind == 1 && (variation == 0x80 || variation == 0x90 || variation == 0xe0) || kind == 2 && variation == 0x10;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    @Override public String open(String name) throws IOException {
        String[] a = Reach.Rules.find(app, name);
        ask("start " + a[0] + "/" + a[2]);
        return a[1];
    }
}
