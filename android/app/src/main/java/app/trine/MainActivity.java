package app.trine;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.speech.RecognizerIntent;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Insets;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.OpenableColumns;
import android.database.Cursor;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Shows the shared interface and gives it storage, network and file access.
 * Written without lambdas so that both Gradle and android/pack.sh can build it.
 */
public class MainActivity extends Activity {
    /** A domain Google reserves for in-app content, so it never reaches the network. */
    private static final String HOST = "appassets.androidplatform.net";
    private static final int PICK = 1, SAVE = 2, READ = 3, WRITE = 4, HEAR = 5;
    private static final String CSP = "default-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; object-src 'none'; base-uri 'none'; frame-src 'none'";

    private FrameLayout frame;
    private WebView web;
    private ValueCallback<Uri[]> picking;
    private String saving;
    private String insets = "";
    /** Old-chat exports the page may read, by number. */
    private final Map<String, Uri> exports = new ConcurrentHashMap<>();
    private final List<Uri> shared = new ArrayList<>();
    private boolean pageReady, asking, onScreen;
    private TextToSpeech voice;
    private String sharedText = "";
    private Helpers helpers;
    private volatile int working;
    private boolean held;
    private Wire wire;
    private android.net.wifi.WifiManager.WifiLock wifi;
    /** Files that are coming in from the computer: name, place and stream. */
    private final Map<String, Object[]> arriving = new ConcurrentHashMap<>();
    private boolean keyboardMoving;
    private int keyboardUp, keyboardSent;
    private LocalAI local;
    private Tools tools;

    private interface Job {
        void run(Helpers.Out out) throws Exception;
    }

    /** Work off the main thread. A mistake in one job is noted and never closes the app. */
    private final ExecutorService pool = new java.util.concurrent.ThreadPoolExecutor(0, Integer.MAX_VALUE, 20, java.util.concurrent.TimeUnit.SECONDS,
            new java.util.concurrent.SynchronousQueue<Runnable>(), new java.util.concurrent.ThreadPoolExecutor.DiscardPolicy()) {
        @Override
        public void execute(final Runnable r) {
            super.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        r.run();
                    } catch (Throwable t) {
                        note(getFilesDir(), t);
                    }
                }
            });
        }
    };

    /** Keeps the latest problem on the phone, for the user to read or copy. */
    private static void note(File dir, Throwable t) {
        java.io.StringWriter w = new java.io.StringWriter();
        t.printStackTrace(new java.io.PrintWriter(w));
        String s = w.toString();
        try {
            java.nio.file.Files.write(new File(dir, "problem.txt").toPath(), s.substring(0, Math.min(s.length(), 3000)).getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
            // Nothing more can be done.
        }
    }
    private final Map<String, HttpURLConnection> live = new ConcurrentHashMap<>();
    private final Link link = new Link();
    private final Map<String, Boolean> stopped = new ConcurrentHashMap<>();

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Keep.init(this);
        final File notes = getFilesDir();
        final Thread.UncaughtExceptionHandler before = Thread.getDefaultUncaughtExceptionHandler();
        if (state == null) Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread t, Throwable e) {
                note(notes, e);
                if (before != null) before.uncaughtException(t, e);
            }
        });
        frame = new FrameLayout(this);
        web = new WebView(this);
        web.setBackgroundColor(Color.TRANSPARENT);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        frame.addView(web, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(frame);
        guard = getSharedPreferences("security", MODE_PRIVATE);
        hideInRecents();
        if (!unlocked && locks()) lock();
        edgeToEdge();

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setTextZoom(100);
        web.addJavascriptInterface(new Bridge(), "TrineAndroid");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                return asset(r.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                openOutside(r.getUrl().toString());
                return true;
            }

            @Override
            public void onPageFinished(WebView v, String url) {
                applyInsets();
                keyboardSent = 0;
                sendKeyboard(0, "linear");
            }

            /** When memory runs out, Android may close only the part that draws. Without this it closes all of Trine. */
            @Override
            public boolean onRenderProcessGone(WebView v, android.webkit.RenderProcessGoneDetail d) {
                pageReady = false;
                frame.removeView(v);
                recreate();
                return true;
            }
        });
        WebChromeClient chrome = new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> done, FileChooserParams p) {
                if (picking != null) picking.onReceiveValue(null);
                picking = done;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
                i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, p.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE);
                try {
                    startActivityForResult(i, PICK);
                } catch (ActivityNotFoundException e) {
                    picking = null;
                    done.onReceiveValue(null);
                }
                return true;
            }
        };
        web.setWebChromeClient(chrome);
        helpers = new Helpers(new File(getFilesDir(), "linux"), new Helpers.Source() {
            @Override
            public InputStream open(String name) throws IOException {
                return getAssets().open(name);
            }
        }, null);
        local = new LocalAI(getFilesDir(), helpers, new Helpers.Source() {
            @Override
            public InputStream open(String name) throws IOException {
                return getAssets().open(name);
            }
        });
        tools = new Tools(helpers, new Helpers.Source() {
            @Override
            public InputStream open(String name) throws IOException {
                return getAssets().open(name);
            }
        }, new java.util.concurrent.Executor() {
            @Override
            public void execute(final Runnable r) {
                keep(1);
                pool.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            r.run();
                        } finally {
                            keep(-1);
                        }
                    }
                });
            }
        });
        wire = new Wire(this, tools.wire());
        pool.execute(new Runnable() { @Override public void run() { if (wire.check()) js("handsNow()"); } });
        receive(getIntent());
        web.loadUrl("https://" + HOST + "/");
    }

    // ------------------------------------------------------------ interface files

    private WebResourceResponse asset(Uri uri) {
        String scheme = uri.getScheme();
        if ("data".equals(scheme) || "blob".equals(scheme)) return null;
        String path = uri.getPath();
        if (HOST.equals(uri.getHost()) && path != null) {
            if (path.startsWith("/import/")) {
                Uri file = exports.get(path.substring(8));
                try {
                    if (file != null) return new WebResourceResponse("application/octet-stream", null, 200, "OK", new HashMap<>(), getContentResolver().openInputStream(file));
                } catch (IOException | SecurityException ignored) {
                    // Falls through to the empty reply below.
                }
            }
            String name = path.equals("/") ? "index.html" : path.substring(1);
            String type = name.endsWith(".html") ? "text/html" : name.endsWith(".css") ? "text/css"
                    : name.endsWith(".js") ? "text/javascript" : name.endsWith(".svg") ? "image/svg+xml" : name.endsWith(".woff") ? "font/woff" : null;
            if (type != null && name.indexOf('/') < 0) {
                try {
                    return new WebResourceResponse(type, "utf-8", 200, "OK", Collections.singletonMap("Content-Security-Policy", CSP), getAssets().open(name));
                } catch (IOException ignored) {
                    // Falls through to the empty reply below.
                }
            }
        }
        // The page itself never touches the network; only the bridge does.
        return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", new HashMap<>(), new ByteArrayInputStream(new byte[0]));
    }

    private void say(String text, String language) {
        voice.setLanguage(java.util.Locale.forLanguageTag(language));
        voice.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override
            public void onStart(String id) {
            }

            @Override
            public void onDone(String id) {
                if (id.equals("last")) js("spoken()");
            }

            @SuppressWarnings("deprecation")
            @Override
            public void onError(String id) {
                js("spoken()");
            }
        });
        voice.stop();
        // The voice takes a limited length at a time.
        int max = Math.min(3000, TextToSpeech.getMaxSpeechInputLength() - 1);
        for (int i = 0; i < text.length(); ) {
            int end = Math.min(text.length(), i + max), cut = end == text.length() ? end : Math.max(text.lastIndexOf(' ', end), i + 1);
            voice.speak(text.substring(i, cut), TextToSpeech.QUEUE_ADD, null, cut >= text.length() ? "last" : "part");
            i = cut;
        }
    }

    private boolean mayWrite() {
        return checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    /** The folder the user chose: Trine's own, or all of the internal storage. */
    private static File shared(String scope) {
        File all = Environment.getExternalStorageDirectory();
        return scope.equals("all") ? all : new File(all, "Trine");
    }

    // ------------------------------------------------------------ old chats

    /** Looks for ChatGPT, Claude and Google exports in Downloads. */
    private void findExports(final boolean asked) {
        pool.execute(new Runnable() {
            @Override
            public void run() {
                org.json.JSONArray list = new org.json.JSONArray();
                File[] files = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).listFiles();
                if (files != null) for (File f : files) {
                    String n = f.getName().toLowerCase(java.util.Locale.ROOT);
                    if (!f.isFile() || System.currentTimeMillis() - f.lastModified() > 90L * 86400000) continue;
                    if (n.endsWith(".zip") ? holdsChats(f) : n.matches("conversations[^/]*\\.json|my ?activity\\.(json|html)")) add(list, Uri.fromFile(f), f.getName(), f.length());
                }
                js("exportsFound(" + list + "," + asked + ")");
            }
        });
    }

    private static boolean holdsChats(File f) {
        try (ZipFile z = new ZipFile(f)) {
            for (Enumeration<? extends ZipEntry> e = z.entries(); e.hasMoreElements(); ) {
                String n = e.nextElement().getName().toLowerCase(java.util.Locale.ROOT);
                if (n.matches("(.*/)?conversations[^/]*\\.json") || n.contains("gemini") && n.matches(".*activit[^/]*\\.(json|html)")) return true;
            }
        } catch (IOException | IllegalArgumentException ignored) {
            // Still downloading, or not a real zip file.
        }
        return false;
    }

    private void add(org.json.JSONArray list, Uri uri, String name, long size) {
        String id = String.valueOf(exports.size() + 1);
        exports.put(id, uri);
        try {
            list.put(new JSONObject().put("id", id).put("name", name).put("size", size).put("type", String.valueOf(getContentResolver().getType(uri))));
        } catch (org.json.JSONException ignored) {
            // Only plain values, so this cannot happen.
        }
    }

    /** Files another app shared to Trine or opened with it. */
    @SuppressWarnings("deprecation")
    private void receive(Intent i) {
        if (i == null || i.getAction() == null) return;
        if (i.getAction().equals("app.trine.STOP_CONTROL")) {
            i.setAction(null);
            js("window.controlStop&&controlStop()");
            return;
        }
        if (Intent.ACTION_SEND.equals(i.getAction())) {
            Uri u = i.getParcelableExtra(Intent.EXTRA_STREAM);
            String words = i.getStringExtra(Intent.EXTRA_TEXT);
            if (u != null) shared.add(u);
            if (words != null) sharedText = words;
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(i.getAction())) {
            ArrayList<Uri> l = i.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (l != null) shared.addAll(l);
        } else if (Intent.ACTION_VIEW.equals(i.getAction()) && i.getData() != null) shared.add(i.getData());
        i.setAction(null);
        handOver();
    }

    private void handOver() {
        if (pageReady && !sharedText.isEmpty()) {
            js("heard(" + JSONObject.quote(sharedText) + ",true)");
            sharedText = "";
        }
        if (!pageReady || shared.isEmpty()) return;
        org.json.JSONArray list = new org.json.JSONArray();
        for (Uri u : shared) {
            if (!"content".equals(u.getScheme())) continue;
            String name = "export.zip";
            long size = 0;
            try (Cursor c = getContentResolver().query(u, null, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    int n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME), z = c.getColumnIndex(OpenableColumns.SIZE);
                    if (n >= 0 && c.getString(n) != null) name = c.getString(n);
                    if (z >= 0) size = c.getLong(z);
                }
            } catch (RuntimeException ignored) {
                // The name is only for display.
            }
            add(list, u, name, size);
        }
        shared.clear();
        js("exportsFound(" + list + ",true,true)");
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        if (UPDATE.equals(i.getAction())) installing(i);
        else receive(i);
    }

    private static final String UPDATE = "app.trine.UPDATE";

    /** Gives Android the new version. Android itself makes sure that it comes from the same maker. */
    private void hand(File f) throws IOException {
        android.content.pm.PackageInstaller p = getPackageManager().getPackageInstaller();
        for (android.content.pm.PackageInstaller.SessionInfo s : p.getMySessions()) p.abandonSession(s.getSessionId());
        android.content.pm.PackageInstaller.SessionParams how = new android.content.pm.PackageInstaller.SessionParams(android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        how.setAppPackageName(getPackageName());
        how.setSize(f.length());
        int n = p.createSession(how);
        try (android.content.pm.PackageInstaller.Session s = p.openSession(n)) {
            try (InputStream in = new java.io.FileInputStream(f); OutputStream o = s.openWrite("trine", 0, f.length())) {
                byte[] b = new byte[262144];
                for (int k; (k = in.read(b)) > 0; ) o.write(b, 0, k);
                s.fsync(o);
            }
            // Android fills in the answer, so this one may be changed.
            int flags = android.app.PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? 0x02000000 : 0);
            s.commit(android.app.PendingIntent.getActivity(this, 7, new Intent(this, MainActivity.class).setAction(UPDATE), flags).getIntentSender());
        }
    }

    /** What Android says about the update: mostly that the user has to confirm it. */
    private void installing(Intent i) {
        int s = i.getIntExtra(android.content.pm.PackageInstaller.EXTRA_STATUS, -999);
        if (s == android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent ask = i.getParcelableExtra(Intent.EXTRA_INTENT);
            if (ask != null) try { startActivity(ask); } catch (RuntimeException e) { js("toast('Android could not open the installer. Get the new version from GitHub.')"); }
        } else if (s > 0 && s != android.content.pm.PackageInstaller.STATUS_FAILURE_ABORTED) js("toast('Android did not install the update. Get it from GitHub instead.')");
    }

    /** The user can turn the automatic saving off. */
    private volatile boolean maySave = true;

    /** Under 20% and not charging, or the phone's own battery saver is on. */
    private boolean saving() {
        if (!maySave) return false;
        if (((android.os.PowerManager) getSystemService(POWER_SERVICE)).isPowerSaveMode()) return true;
        Intent b = registerReceiver(null, new android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (b == null || b.getIntExtra("plugged", 0) != 0) return false;
        int level = b.getIntExtra("level", -1), scale = b.getIntExtra("scale", 100);
        return level >= 0 && scale > 0 && level * 100 / scale < 20;
    }

    private boolean lastSaving;

    /** Android sends this by itself when the battery changes, only while Trine is on screen. */
    private final android.content.BroadcastReceiver battery = new android.content.BroadcastReceiver() {
        @Override
        public void onReceive(android.content.Context c, Intent i) {
            boolean now = saving();
            if (now == lastSaving) return;
            lastSaving = now;
            if (pageReady) js("batteryChanged()");
            smooth();
            coolSoon();
        }
    };

    /** Waiting programs close after three quiet minutes, or half a minute away or on battery saver. */
    private void coolSoon() {
        if (isDestroyed()) return;
        web.removeCallbacks(cool);
        web.postDelayed(cool, onScreen && !saving() && !((android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE)).isLowRamDevice() ? 180000 : 30000);
    }

    /** Away and with nothing to do, the page stands still. The delay lets it save first. */
    private void restSoon() {
        if (isDestroyed()) return;
        web.removeCallbacks(rest);
        web.postDelayed(rest, 5000);
    }

    private final Runnable rest = new Runnable() {
        @Override
        public void run() {
            if (!onScreen && working == 0 && !isDestroyed()) web.pauseTimers();
        }
    };


    private final Runnable cool = new Runnable() {
        @Override
        public void run() {
            pool.execute(new Runnable() {
                @Override
                public void run() {
                    helpers.cool();
                    if (working == 0) local.stop();
                }
            });
        }
    };

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_BACKGROUND || level == TRIM_MEMORY_RUNNING_CRITICAL) cool.run();
    }

    @Override
    protected void onPause() {
        super.onPause();
        onScreen = false;
        service();
        unregisterReceiver(battery);
        web.onPause();
        coolSoon();
        restSoon();
    }

    @Override
    protected void onResume() {
        super.onResume();
        onScreen = true;
        service();
        smooth();
        registerReceiver(battery, new android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        web.removeCallbacks(rest);
        web.resumeTimers();
        web.onResume();
        if (cover != null && !checking && !prompted) {
            // The lock is gone from the phone itself, so there is nothing left to check against.
            if (hasLock()) open();
            else uncover();
        }
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).cancel(2);
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).cancel(3);
        if (pageReady) js("appResumed()");
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        if (code == WRITE) js("storageAnswer(" + mayWrite() + ")");
        if (code != READ) return;
        asking = false;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) findExports(true);
        else js("exportsFound([],true);toast('Without access to Downloads, use Choose files instead')");
    }

    private void openOutside(String url) {
        if (!url.startsWith("https://")) return;
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (ActivityNotFoundException ignored) {
            // No browser on this phone.
        }
    }

    /** Runs the small service while there is work, so Android keeps the app awake. */
    private synchronized void keep(int change) {
        working += change;
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                service();
                if (working > 0) return;
                coolSoon();
                if (!onScreen) restSoon();
            }
        });
    }

    /** On screen nothing extra is needed. Away, a small notification keeps unfinished work going. */
    private void service() {
        Keep.onScreen = onScreen;
        Keep.work(working > 0 && !onScreen && !isDestroyed());
    }

    /** Gives the helpers the phone's own certificates and name servers. */
    private void system() {
        if (helpers.certificates.isEmpty()) {
            try {
                KeyStore ks = KeyStore.getInstance("AndroidCAStore");
                ks.load(null);
                StringBuilder b = new StringBuilder();
                for (Enumeration<String> e = ks.aliases(); e.hasMoreElements(); ) {
                    String alias = e.nextElement();
                    if (alias.startsWith("system:")) b.append("-----BEGIN CERTIFICATE-----\n").append(Base64.encodeToString(ks.getCertificate(alias).getEncoded(), Base64.DEFAULT)).append("-----END CERTIFICATE-----\n");
                }
                helpers.certificates = b.toString();
            } catch (Exception ignored) {
                // The programs also carry their own list.
            }
        }
        StringBuilder d = new StringBuilder();
        ConnectivityManager m = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        LinkProperties l = m.getLinkProperties(m.getActiveNetwork());
        if (l != null) for (InetAddress a : l.getDnsServers()) if (a.getHostAddress().indexOf('%') < 0) d.append("nameserver ").append(a.getHostAddress()).append('\n');
        helpers.dns = d.append("nameserver 8.8.8.8\n").toString();
    }

    private Reach reach() { return wire != null && wire.up() ? wire : null; }

    private void js(final String code) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (!isDestroyed()) web.evaluateJavascript(code, null);
            }
        });
    }

    /** Closing a connection can touch the network, so it stays off the main thread. */
    private void hangUp(final HttpURLConnection c) {
        pool.execute(new Runnable() {
            @Override
            public void run() {
                c.disconnect();
            }
        });
    }

    // ------------------------------------------------------------ screen edges

    private void edgeToEdge() {
        if (Build.VERSION.SDK_INT >= 28) {
            android.view.WindowManager.LayoutParams a = getWindow().getAttributes();
            a.layoutInDisplayCutoutMode = Build.VERSION.SDK_INT >= 30 ? 3 : 1; // always, or the short edges
            getWindow().setAttributes(a);
        }
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        else getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        frame.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() { @Override public WindowInsets onApplyWindowInsets(View v, WindowInsets w) {
            int left, top, right, bottom, keyboard = 0;
            if (Build.VERSION.SDK_INT >= 30) {
                Insets b = w.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                keyboard = w.getInsets(WindowInsets.Type.ime()).bottom;
                left = b.left; top = b.top; right = b.right; bottom = b.bottom;
            } else {
                left = w.getSystemWindowInsetLeft(); top = w.getSystemWindowInsetTop();
                right = w.getSystemWindowInsetRight(); bottom = w.getSystemWindowInsetBottom();
                // On older versions the keyboard is reported as one very tall bottom edge.
                if (bottom > 160 * getResources().getDisplayMetrics().density) {
                    keyboard = bottom;
                    bottom = w.getStableInsetBottom();
                }
            }
            float d = getResources().getDisplayMetrics().density;
            insets = "";
            String[] names = {"--sat", "--sab", "--sal", "--sar"};
            int[] sizes = {top, bottom, left, right};
            for (int i = 0; i < 4; i++) insets += "document.documentElement.style.setProperty('" + names[i] + "','" + Math.round(sizes[i] / d) + "px');";
            applyInsets();
            // The page keeps its size. It gets told where the keyboard goes and moves what has to move.
            keyboardUp = Math.max(0, Math.round((keyboard - bottom) / d));
            if (!keyboardMoving) sendKeyboard(Build.VERSION.SDK_INT >= 30 ? 0 : 200, "cubic-bezier(.2,0,0,1)");
            return Build.VERSION.SDK_INT >= 30 ? WindowInsets.CONSUMED : w.consumeSystemWindowInsets();
        } });
        if (Build.VERSION.SDK_INT >= 30) frame.setWindowInsetsAnimationCallback(new KeyboardMotion(new KeyboardMotion.Listener() {
            @Override
            public void moving(boolean now) {
                keyboardMoving = now;
            }

            @Override
            public void move(long ms, String curve) {
                sendKeyboard(ms, curve);
            }
        }));
    }

    private void sendKeyboard(long ms, String curve) {
        if (keyboardUp == keyboardSent) return;
        keyboardSent = keyboardUp;
        web.evaluateJavascript("window.keyboard&&keyboard(" + keyboardUp + "," + ms + ",'" + curve + "')", null);
    }

    private void applyInsets() {
        if (!insets.isEmpty()) web.evaluateJavascript(insets, null);
    }

    // ------------------------------------------------------------ results and lifecycle

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code == CONFIRM && waitingFor != null) {
            Finger.Result w = waitingFor;
            waitingFor = null;
            w.done(result == RESULT_OK);
            return;
        }
        if (code == PICK && picking != null) {
            Uri[] files = null;
            if (result == RESULT_OK && data != null) {
                ClipData many = data.getClipData();
                if (many != null) {
                    files = new Uri[many.getItemCount()];
                    for (int i = 0; i < files.length; i++) files[i] = many.getItemAt(i).getUri();
                } else if (data.getData() != null) files = new Uri[]{data.getData()};
            }
            picking.onReceiveValue(files);
            picking = null;
        }
        if (code == HEAR && result == RESULT_OK && data != null) {
            ArrayList<String> words = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
            if (words != null && !words.isEmpty()) js("heard(" + JSONObject.quote(words.get(0)) + ")");
        }
        if (code == SAVE && saving != null) {
            String text = saving;
            saving = null;
            if (result != RESULT_OK || data == null || data.getData() == null) return;
            Uri target = data.getData();
            pool.execute(new Runnable() { @Override public void run() {
                String message = "Saved";
                try (OutputStream o = getContentResolver().openOutputStream(target)) {
                    if (o == null) throw new IOException();
                    o.write(text.getBytes(StandardCharsets.UTF_8));
                } catch (IOException | SecurityException e) {
                    message = "The file could not be saved";
                }
                js("toast(" + JSONObject.quote(message) + ")");
            } });
        }
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        if (cover != null) {
            moveTaskToBack(true);
            return;
        }
        web.evaluateJavascript("window.trineBack ? trineBack() : false", new ValueCallback<String>() { @Override public void onReceiveValue(String closed) {
            if (!"true".equals(closed)) moveTaskToBack(true);
        } });
    }

    @Override
    protected void onDestroy() {
        for (HttpURLConnection c : live.values()) hangUp(c);
        web.removeCallbacks(cool);
        web.removeCallbacks(rest);
        Keep.work(false);
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).cancel(6);
        // Downloads go on without this screen.
        Downloads.detach();
        cool.run();
        local.stop();
        pool.shutdown();
        if (voice != null) voice.shutdown();
        web.destroy();
        super.onDestroy();
    }

    // ------------------------------------------------------------ bridge

    /** Called from the page. Every method runs off the main thread. */
    public class Bridge {
        private File file(String name) {
            if (!name.matches("[A-Za-z0-9-]{1,79}")) throw new IllegalArgumentException("bad name");
            return new File(getFilesDir(), name + ".json");
        }

        @JavascriptInterface
        public synchronized String load(String name) {
            File f = file(name);
            if (!f.exists()) return null;
            byte[] b = new byte[(int) f.length()];
            try (DataInputStream in = new DataInputStream(new FileInputStream(f))) {
                in.readFully(b);
                return new String(name.equals("secrets") ? Vault.open(b) : b, StandardCharsets.UTF_8);
            } catch (Exception e) {
                return null;
            }
        }

        @JavascriptInterface
        public synchronized boolean store(String name, String text) {
            File f = file(name), part = new File(getFilesDir(), name + ".part");
            try (FileOutputStream out = new FileOutputStream(part)) {
                byte[] b = text.getBytes(StandardCharsets.UTF_8);
                out.write(name.equals("secrets") ? Vault.seal(b) : b);
                out.getFD().sync();
            } catch (Exception e) {
                return false;
            }
            return part.renameTo(f);
        }

        @JavascriptInterface
        public synchronized void remove(String name) {
            file(name).delete();
        }

        @JavascriptInterface
        public void open(String url) {
            runOnUiThread(new Runnable() { @Override public void run() { openOutside(url); } });
        }

        @JavascriptInterface
        public void save(String name, String text) {
            runOnUiThread(new Runnable() { @Override public void run() {
                saving = text;
                Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                        .setType(name.endsWith(".json") ? "application/json" : "text/markdown").putExtra(Intent.EXTRA_TITLE, name);
                try {
                    startActivityForResult(i, SAVE);
                } catch (ActivityNotFoundException e) {
                    saving = null;
                }
            } });
        }

        @JavascriptInterface
        public void ready() {
            runOnUiThread(new Runnable() { @Override public void run() {
                pageReady = true;
                handOver();
                js("appResumed()");
            } });
        }

        @JavascriptInterface
        public void findExports(final boolean asked) {
            runOnUiThread(new Runnable() { @Override public void run() {
                if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) MainActivity.this.findExports(asked);
                else if (asked && !asking) {
                    asking = true;
                    requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, READ);
                }
            } });
        }

        /** The official apps that are ready on this phone. */
        @JavascriptInterface
        public String helpers() {
            return android.text.TextUtils.join("\n", helpers.installed());
        }

        @JavascriptInterface
        public void helperSetup(final String id, final String name) {
            job(id, name, new Job() { @Override public void run(Helpers.Out out) { helpers.setup(id, name, out); } });
        }

        @JavascriptInterface
        public void helperSignIn(final String id, final String name) {
            job(id, name, new Job() { @Override public void run(Helpers.Out out) { helpers.signIn(id, name, out); } });
        }

        @JavascriptInterface
        public void helperCheck(final String id, final String name) {
            job(id, name, new Job() { @Override public void run(Helpers.Out out) {
                boolean ok = helpers.signedIn(name);
                out.send("status", Helpers.bytes(ok ? "200" : "401"));
                out.send("end", Helpers.bytes(""));
            } });
        }

        @JavascriptInterface
        public void helperAsk(final String id, final String name, final String tier, final String prompt, final String mode, final String scope, final String extra) {
            job(id, name, new Job() { @Override public void run(Helpers.Out out) {
                Helpers.Question q = new Helpers.Question();
                q.id = id;
                q.name = name;
                q.tier = tier;
                q.full = prompt;
                if (!mode.isEmpty() && (q.access = access(mode, scope)) == null) {
                    out.send("error", Helpers.bytes("Trine may not use the phone's storage. Turn on phone access again in Settings."));
                    return;
                }
                try {
                    JSONObject x = new JSONObject(extra);
                    q.prev = x.optString("prev");
                    q.next = x.optString("next");
                    q.delta = x.optString("delta");
                    q.newImages = x.optInt("newImages");
                    org.json.JSONArray l = x.getJSONArray("images");
                    for (int i = 0; i < l.length(); i++) q.images.add(Base64.decode(l.getString(i).substring(l.getString(i).indexOf(',') + 1), Base64.DEFAULT));
                } catch (org.json.JSONException | IllegalArgumentException ignored) {
                    // Asks without the picture that could not be read.
                }
                q.newImages = Math.min(q.newImages, q.images.size());
                helpers.ask(q, out);
            } });
        }

        private Helpers.Access access(final String mode, String scope) {
            File folder = shared(scope);
            if (!mayWrite() || !folder.isDirectory() && !folder.mkdirs()) return null;
            final PhoneActions actions = new PhoneActions(MainActivity.this, folder);
            Helpers.Access given = new Helpers.Access(folder, mode.equals("full"), new Helpers.Phone() { @Override public boolean allow(String who, String command, boolean more, Helpers.Gone gone) {
                return actions.allow(who, command, more, gone);
            } @Override public String act(String[] w) {
                if (w.length == 0 || !w[0].equals("tool")) return actions.act(w);
                return mode.equals("full") ? tools.act(w, new Tools.Ask() { @Override public boolean allow(String title, String text) { return actions.confirm(title, text, "Allow"); } }) : "Tools need “Run commands”. The user can turn it on in Settings, Phone access.";
            } });
            given.ask = guard.getString("commands", "once");
            return given;
        }

        @JavascriptInterface
        public boolean saving(boolean allowed) {
            maySave = allowed;
            return MainActivity.this.saving();
        }

        /** "yes", "no", or "maybe" for a network on which Android has not found the internet. */
        @JavascriptInterface
        public String online() {
            try {
                android.net.ConnectivityManager m = (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
                android.net.NetworkCapabilities n = m.getNetworkCapabilities(m.getActiveNetwork());
                return n == null || !n.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) ? "no" : n.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) ? "yes" : "maybe";
            } catch (RuntimeException e) {
                return "maybe";
            }
        }

        /** Work of the page itself with pauses in it, so that it is not put to rest in between. */
        @JavascriptInterface
        public void hold(boolean on) {
            if (on == held) return;
            held = on;
            keep(on ? 1 : -1);
        }

        /** The screen and the Wi-Fi stay awake while the user looks at the computer. */
        @JavascriptInterface
        public void awake(final boolean on) {
            runOnUiThread(new Runnable() { @Override public void run() {
                if (on) getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                try {
                    if (wifi == null) {
                        wifi = ((android.net.wifi.WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE)).createWifiLock(Build.VERSION.SDK_INT >= 29 ? 4 : 3, "Trine");
                        wifi.setReferenceCounted(false);
                    }
                    if (on) wifi.acquire();
                    else wifi.release();
                } catch (RuntimeException ignored) {
                    // Only a help. Without it the Wi-Fi saves power as usual.
                }
            } });
        }

        /** A file from the linked computer, in pieces. It lands in Downloads, or in Trine's own folder on old phones without storage access. */
        @JavascriptInterface
        public String fileStart(String name) {
            name = name.replaceAll("[\\p{Cntrl}/\\\\:*?\"<>|]", "").trim().replaceAll("^\\.+", "");
            if (name.isEmpty()) name = "File";
            String id = java.util.UUID.randomUUID().toString();
            try {
                File part = new File(getCacheDir(), id + ".in");
                arriving.put(id, new Object[]{name, part, new FileOutputStream(part)});
                return id;
            } catch (IOException e) {
                return "";
            }
        }

        @JavascriptInterface
        public boolean filePiece(String id, String data) {
            Object[] f = arriving.get(id);
            try {
                if (f == null) return false;
                ((OutputStream) f[2]).write(Base64.decode(data, Base64.DEFAULT));
                return true;
            } catch (IOException | IllegalArgumentException e) {
                return false;
            }
        }

        /** Returns the name it got, or nothing when it could not be saved. */
        @JavascriptInterface
        public String fileEnd(String id, boolean good) {
            Object[] f = arriving.remove(id);
            if (f == null) return "";
            File part = (File) f[1];
            String name = (String) f[0], end = name.lastIndexOf('.') > 0 ? name.substring(name.lastIndexOf('.') + 1).toLowerCase(java.util.Locale.ROOT) : "";
            String type = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(end);
            try {
                ((OutputStream) f[2]).close();
                if (!good) return "";
                if (Build.VERSION.SDK_INT >= 29) {
                    android.content.ContentValues v = new android.content.ContentValues();
                    v.put("_display_name", name);
                    v.put("mime_type", type == null ? "application/octet-stream" : type);
                    Uri to = getContentResolver().insert(Uri.parse("content://media/external_primary/downloads"), v);
                    if (to == null) return "";
                    try (InputStream in = new FileInputStream(part); OutputStream o = getContentResolver().openOutputStream(to)) {
                        Helpers.copy(in, o);
                    }
                    return name;
                }
                File folder = mayWrite() ? android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS) : getExternalFilesDir(null);
                if (!folder.isDirectory() && !folder.mkdirs()) return "";
                File to = new File(folder, name);
                for (int n = 2; to.exists(); n++) to = new File(folder, end.isEmpty() ? name + " " + n : name.substring(0, name.length() - end.length() - 1) + " " + n + "." + end);
                try (InputStream in = new FileInputStream(part); OutputStream o = new FileOutputStream(to)) {
                    Helpers.copy(in, o);
                }
                return to.getName();
            } catch (IOException | RuntimeException e) {
                return "";
            } finally {
                part.delete();
            }
        }

        /** Whether Android lets Trine finish its work in the background, and may show the progress. */
        @JavascriptInterface
        public String background() {
            return "{\"free\":" + ((android.os.PowerManager) getSystemService(POWER_SERVICE)).isIgnoringBatteryOptimizations(getPackageName())
                    + ",\"shown\":" + ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).areNotificationsEnabled() + "}";
        }

        /** Opens Android's own question ("ask"), Trine's notification settings ("notices") or its page in the phone's settings. */
        @JavascriptInterface
        public void backgroundOpen(final String what) {
            runOnUiThread(new Runnable() { @Override public void run() {
                Uri me = Uri.parse("package:" + getPackageName());
                Intent page = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, me);
                try {
                    startActivity(what.equals("ask") ? new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, me)
                            : what.equals("notices") ? new Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, getPackageName()) : page);
                } catch (ActivityNotFoundException | SecurityException e) {
                    try {
                        startActivity(page);
                    } catch (ActivityNotFoundException ignored) {
                        // This phone has no such page.
                    }
                }
            } });
        }

        @JavascriptInterface
        public String localInfo() {
            android.app.ActivityManager.MemoryInfo m = new android.app.ActivityManager.MemoryInfo();
            ((android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE)).getMemoryInfo(m);
            return local.info(m.totalMem);
        }

        @JavascriptInterface
        public void localGet(final String id, final String file, final String url, final String name) {
            job(id, "local", new Job() { @Override public void run(Helpers.Out out) {
                Downloads.follow(Keep.helpers(), Keep.models(MainActivity.this), id, file, name, url, out, Keep.NET);
            } });
        }

        /** Opens a model on the phone. */
        @JavascriptInterface
        public void localStart(final String id, final String file, final int context) {
            job(id, "local", new Job() { @Override public void run(Helpers.Out out) {
                try {
                    android.app.ActivityManager.MemoryInfo m = new android.app.ActivityManager.MemoryInfo();
                    ((android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE)).getMemoryInfo(m);
                    // Makes room first: the other waiting apps can start again later.
                    if (m.availMem < 2500000000L) helpers.cool();
                    String s = local.start(file, context);
                    out.send("status", Helpers.bytes("200"));
                    out.send("data", Helpers.bytes(s));
                    out.send("end", new byte[0]);
                } catch (Exception e) {
                    out.send("error", Helpers.bytes(String.valueOf(e.getMessage())));
                }
            } });
        }

        /** Why Trine closed by itself last time, once. Empty when it did not. */
        @JavascriptInterface
        public String lastProblem() {
            StringBuilder s = new StringBuilder();
            File seen = new File(getFilesDir(), "problem-seen"), noted = new File(getFilesDir(), "problem.txt");
            try {
                if (Build.VERSION.SDK_INT >= 30) {
                    long after = seen.exists() ? seen.lastModified() : 0;
                    for (android.app.ApplicationExitInfo i : ((android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE)).getHistoricalProcessExitReasons(null, 0, 5)) {
                        int why = i.getReason();
                        if (i.getTimestamp() / 1000 <= after / 1000 || !i.getProcessName().equals(getPackageName())) continue;
                        String word = why == 3 ? "The phone ran out of memory" : why == 4 || why == 5 ? "Trine had an error" : why == 6 ? "Trine stopped responding" : why == 9 ? "Trine used too much power" : null;
                        if (word == null) continue;
                        s.append(word).append(" (").append(why).append(", ").append(i.getPss() / 1024).append(" MB) ").append(String.valueOf(i.getDescription())).append('\n');
                        break;
                    }
                }
                if (noted.exists()) s.append(new String(java.nio.file.Files.readAllBytes(noted.toPath()), StandardCharsets.UTF_8));
                java.nio.file.Files.deleteIfExists(noted.toPath());
                java.nio.file.Files.write(seen.toPath(), new byte[0]);
            } catch (IOException | RuntimeException ignored) {
                // Only information.
            }
            if (s.length() > 0) s.append("\nTrine 5.2, Android ").append(Build.VERSION.RELEASE).append(", ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL);
            return s.toString();
        }

        /** The security settings. They are kept outside the page, and every change needs the fingerprint first. */
        @JavascriptInterface
        public String security() {
            try {
                return new JSONObject().put("can", hasLock()).put("open", guard.getBoolean("open", false)).put("finger", guard.getBoolean("finger", true)).put("commands", guard.getString("commands", "once")).toString();
            } catch (org.json.JSONException e) {
                return "{}";
            }
        }

        @JavascriptInterface
        public void secure(final String key, final String value) {
            if (!key.equals("open") && !key.equals("finger") && !(key.equals("commands") && value.matches("free|once|each"))) return;
            runOnUiThread(new Runnable() { @Override public void run() {
                final Runnable save = new Runnable() { @Override public void run() {
                    if (key.equals("commands")) guard.edit().putString(key, value).apply();
                    else guard.edit().putBoolean(key, value.equals("true")).apply();
                    if (key.equals("open")) {
                        unlocked = true;
                        hideInRecents();
                    }
                    pool.execute(new Runnable() { @Override public void run() {
                        helpers.cool();
                    } });
                    js("securityChanged(true)");
                } };
                if (!hasLock()) {
                    if (key.equals("commands")) save.run();
                    else js("securityChanged(false)");
                    return;
                }
                check("Change Trine’s security", new Finger.Result() { @Override public void done(boolean yes) {
                    if (yes) save.run();
                    else js("securityChanged(false)");
                } });
            } });
        }

        @JavascriptInterface
        public void islandAnswer(String id, boolean yes) {
            java.util.concurrent.SynchronousQueue<Boolean> q = questions.get(id);
            if (q != null) q.offer(yes);
        }

        @JavascriptInterface
        public String toolInfo() {
            return tools.info();
        }

        @JavascriptInterface
        public void toolGet(final String id, final String name) {
            job(id, "local", new Job() { @Override public void run(Helpers.Out out) {
                tools.get(id, name, out);
            } });
        }

        @JavascriptInterface
        public void toolRemove(String name) {
            tools.remove(name);
        }

        @JavascriptInterface
        public void localRemove(String file) {
            try {
                local.remove(file);
            } catch (IOException e) {
                js("toast('It could not be removed')");
            }
        }

        /** Which tools may send reports, as names with commas. */
        @JavascriptInterface
        public void tracking(String names) {
            if (helpers != null) helpers.tracking(names.isEmpty() ? new ArrayList<String>() : Arrays.asList(names.split(",")));
        }

        /** Gets a program ready before the message is sent. */
        @JavascriptInterface
        public void helperWarm(final String name, final String tier, final String mode, final String scope) {
            if (!Helpers.NAMES.contains(name) || !onScreen) return;
            pool.execute(new Runnable() { @Override public void run() {
                Helpers.Access a = mode.isEmpty() ? null : access(mode, scope);
                if (!mode.isEmpty() && a == null) return;
                system();
                helpers.warm(name, tier, a);
                web.post(new Runnable() { @Override public void run() { coolSoon(); } });
            } });
        }

        /** Whether Trine may use the phone's storage. With ask, shows Android's own question first. */
        @JavascriptInterface
        public boolean storage(final boolean ask) {
            if (!mayWrite() && ask) runOnUiThread(new Runnable() { @Override public void run() {
                requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE}, WRITE);
            } });
            return mayWrite();
        }

        /** Opens a file that the AI made, when the user taps it. */
        @JavascriptInterface
        public void openFile(final String scope, final String path) {
            pool.execute(new Runnable() { @Override public void run() {
                final String m = new PhoneActions(MainActivity.this, shared(scope)).act(new String[]{"show", path});
                if (!m.startsWith("Opened")) js("toast(" + JSONObject.quote(m) + ")");
            } });
        }

        /** Megabytes that one company's app takes. */
        @JavascriptInterface
        public int helperSize(String name) {
            return Helpers.NAMES.contains(name) ? (int) (helpers.size(name) / 1000000) : 0;
        }

        @JavascriptInterface
        public void helperRemove(String name, boolean signOut) {
            if (Helpers.NAMES.contains(name)) helpers.remove(name, signOut);
        }

        /** Android's own speech window. The words come back as text. */
        @JavascriptInterface
        public void listen() {
            runOnUiThread(new Runnable() { @Override public void run() {
                try {
                    startActivityForResult(new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM), HEAR);
                } catch (ActivityNotFoundException e) {
                    js("toast('This phone has no speech input. Use the microphone on your keyboard')");
                }
            } });
        }

        @JavascriptInterface
        public void speak(final String text, final String language) {
            runOnUiThread(new Runnable() { @Override public void run() {
                if (voice != null) {
                    say(text, language);
                    return;
                }
                voice = new TextToSpeech(MainActivity.this, new TextToSpeech.OnInitListener() { @Override public void onInit(int status) {
                    if (status == TextToSpeech.SUCCESS) say(text, language);
                    else js("spoken();toast('This phone has no voice installed')");
                } });
            } });
        }

        @JavascriptInterface
        public void hush() {
            runOnUiThread(new Runnable() { @Override public void run() {
                if (voice != null) voice.stop();
            } });
        }

        /** While a chat controls a device, this stays in the island or the status bar, also over other apps. */
        @JavascriptInterface
        public void controlling(final String what) {
            runOnUiThread(new Runnable() { @Override public void run() {
                NotificationManager m = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                if (what.isEmpty()) {
                    m.cancel(6);
                    return;
                }
                m.createNotificationChannel(new NotificationChannel("control", "Controlling a device", NotificationManager.IMPORTANCE_LOW));
                PendingIntent open = PendingIntent.getActivity(MainActivity.this, 0, new Intent(MainActivity.this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
                PendingIntent stop = PendingIntent.getActivity(MainActivity.this, 6, new Intent(MainActivity.this, MainActivity.class).setAction("app.trine.STOP_CONTROL"), PendingIntent.FLAG_IMMUTABLE);
                String more = "Tap to go back to the chat.";
                m.notify(6, Island.dress(MainActivity.this, new Notification.Builder(MainActivity.this, "control").setSmallIcon(android.R.drawable.stat_notify_sync_noanim).setContentTitle(what).setContentText(more).setContentIntent(open)
                        .setOngoing(true).setOnlyAlertOnce(true).addAction(new Notification.Action.Builder(null, "Stop", stop).build()), what, more, "Control", true).build());
            } });
        }

        /** Where notifications show: "xiaomi" or "android" for an island at the top, or nothing. */
        @JavascriptInterface
        public String island() { return (Island.has(MainActivity.this) ? "has " : "") + Island.way(MainActivity.this); }

        /** Shows one now, to see where it lands. */
        @JavascriptInterface
        public void islandTry() {
            runOnUiThread(new Runnable() { @Override public void run() {
                NotificationManager m = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                m.createNotificationChannel(new NotificationChannel("answers", "Finished answers", NotificationManager.IMPORTANCE_DEFAULT));
                m.cancel(4);
                Keep.show(m, 4, "answers", android.R.drawable.stat_notify_chat, "Trine is here", "This is where you see that an answer is ready.", "Done", PendingIntent.getActivity(MainActivity.this, 0, new Intent(MainActivity.this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE));
            } });
        }

        /** Tells the user that an answer is ready, only while Trine is not on the screen. */
        @JavascriptInterface
        public void tell(final String title, final String text) {
            runOnUiThread(new Runnable() { @Override public void run() {
                if (onScreen) return;
                NotificationManager m = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                m.createNotificationChannel(new NotificationChannel("answers", "Finished answers", NotificationManager.IMPORTANCE_DEFAULT));
                PendingIntent open = PendingIntent.getActivity(MainActivity.this, 0, new Intent(MainActivity.this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
                m.cancel(2);
                Keep.show(m, 2, "answers", android.R.drawable.stat_notify_chat, title, guard.getBoolean("open", false) ? "Open Trine to read it" : text, title.contains("yes or no") ? "Yes or no?" : title.contains("stopped") || title.contains("could not") ? "Stopped" : "Done", open);
            } });
        }

        @JavascriptInterface
        public void helperType(String id, final String text) {
            helpers.type(id, text);
        }

        private void job(final String id, String name, final Job work) {
            if (!id.matches("[0-9a-f-]{36}") || !name.equals("local") && !Helpers.NAMES.contains(name)) return;
            keep(1);
            pool.execute(new Runnable() { @Override public void run() {
                try {
                    system();
                    work.run(new Helpers.Out() { @Override public void send(String event, byte[] data) {
                        emit(id, event, event.equals("data") ? Base64.encodeToString(data, Base64.NO_WRAP) : new String(data, StandardCharsets.UTF_8));
                    } });
                } catch (Throwable t) {
                    note(getFilesDir(), t);
                    emit(id, "error", String.valueOf(t.getMessage()));
                } finally {
                    keep(-1);
                }
            } });
        }

        /** Shows a sign-in page in the phone's own browser engine, on top of Trine. */
        @JavascriptInterface
        public void tab(final String url, final int color) {
            runOnUiThread(new Runnable() { @Override public void run() {
                if (!url.startsWith("https://")) return;
                Bundle b = new Bundle();
                b.putBinder("android.support.customtabs.extra.SESSION", null);
                b.putInt("android.support.customtabs.extra.TOOLBAR_COLOR", color);
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)).putExtras(b));
                } catch (ActivityNotFoundException e) {
                    js("toast('No browser was found')");
                }
            } });
        }

        /** Light or dark icons in the status bar, to match the theme. */
        @JavascriptInterface
        public void bars(boolean dark) {
            runOnUiThread(new Runnable() { @Override public void run() {
                if (Build.VERSION.SDK_INT < 30) return;
                WindowInsetsController c = getWindow().getInsetsController();
                int both = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                if (c != null) c.setSystemBarsAppearance(dark ? 0 : both, both);
            } });
        }

        /** Gets a new version and hands it to Android, which asks the user. */
        @JavascriptInterface
        public void updateGet(final String id, final String version, final String size, final String sum) {
            job(id, "local", new Job() { @Override public void run(Helpers.Out out) throws Exception {
                try {
                    if (!getPackageManager().canRequestPackageInstalls()) {
                        startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
                        throw new IOException("Allow Trine to install apps on the page that just opened, then come back and try again.");
                    }
                    out.send("status", Helpers.bytes("200"));
                    File f = helpers.update(id, version, Long.parseLong(size), sum, out);
                    Helpers.progress(out, "Opening the installer", 0, 0);
                    hand(f);
                    out.send("end", new byte[0]);
                } finally {
                    Downloads.close(id);
                }
            } });
        }

        /** Asks on the Wi-Fi which computers run Trine. They then show up in linkFound. */
        @JavascriptInterface
        public void linkSeek() {
            pool.execute(new Runnable() { @Override public void run() { link.seek(); } });
        }

        @JavascriptInterface
        public String phoneName() { return Build.MODEL; }

        /** "" where Android is too old for it, otherwise "on" or "off". */
        @JavascriptInterface
        public String handsState() { return Build.VERSION.SDK_INT < 30 ? "" : reach() != null ? "on" : "off"; }

        /** Pairs with the phone's wireless debugging and starts the helper. What happens comes back through wireSaid. */
        @JavascriptInterface
        public void wireGo() {
            if (wire.busy()) return;
            pool.execute(new Runnable() { @Override public void run() {
                keep(1);
                try {
                    wire.start(new Wire.Tell() { @Override public void say(String t, String kind) { js("wireSaid(" + org.json.JSONObject.quote(t) + ",'" + kind + "')"); } });
                } finally {
                    keep(-1);
                }
            } });
        }

        @JavascriptInterface
        public void wireEnd() {
            pool.execute(new Runnable() { @Override public void run() {
                if (wire.busy()) wire.stop();
                else wire.end();
                js("wireSaid('','')");
            } });
        }

        /** Android's Developer options, or the page with the build number that switches them on. */
        @JavascriptInterface
        public void wireOpen(final boolean about) {
            runOnUiThread(new Runnable() { @Override public void run() {
                try {
                    startActivity(new Intent(about ? android.provider.Settings.ACTION_DEVICE_INFO_SETTINGS : android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                } catch (RuntimeException e) {
                    js("toast('Turn on Developer options first: tap Build number seven times')");
                }
            } });
        }

        /** One step on this phone: "shot", "act" or "app". The answer comes back through handsBack. */
        @JavascriptInterface
        public void handsDo(final String id, final String what, final String text, final boolean ai) {
            if (!id.matches("[0-9a-z]{4,40}")) return;
            pool.execute(new Runnable() { @Override public void run() {
                boolean ok = false;
                String back = "";
                try {
                    Reach h = reach();
                    if (h == null) throw new IOException("Turn this on first, under Settings, This phone.");
                    if (what.equals("shot")) {
                        String[] w = text.split(" ");
                        back = h.shot(Math.max(240, Math.min(1440, Integer.parseInt(w[0]))), Math.max(30, Math.min(90, Integer.parseInt(w[1]))), w.length > 2 ? Math.max(0, Math.min(4000, Integer.parseInt(w[2]))) : 0);
                    } else if (what.equals("act")) h.act(text, ai);
                    else if (what.equals("app")) back = h.open(text);
                    ok = true;
                } catch (IOException e) {
                    back = String.valueOf(e.getMessage());
                } catch (RuntimeException e) {
                    back = "This did not work on this phone.";
                }
                js("handsBack('" + id + "'," + ok + "," + org.json.JSONObject.quote(back) + ")");
            } });
        }

        @JavascriptInterface
        public void handsSay(String text, boolean ask) {
            Reach h = reach();
            // Taking it away always works, also when wireless debugging has just ended.
            if (h == null) { if (text.isEmpty() && wire != null) wire.say("", false); return; }
            Bar.owner = new Bar.Owner() {
                @Override public void stop() { js("handsStop()"); }
                @Override public void answer(boolean yes) { js("handsAnswer(" + yes + ")"); }
            };
            h.say(text, ask);
        }

        /** The result, for a few seconds. */
        @JavascriptInterface
        public void handsDone(String text) {
            if (wire != null) wire.done(text);
        }

        @JavascriptInterface
        public String linkReport() { return link.report(); }

        @JavascriptInterface
        public String linkFound() { return link.found(); }

        @JavascriptInterface
        public void linkRequest(String id, String pc, String body) {
            if (!id.matches("[0-9a-f-]{36}")) return;
            pool.execute(new Runnable() { @Override public void run() {
                keep(1);
                try {
                    link.request(id, pc, body, new Link.Out() { @Override public void event(String what, byte[] d, int n) {
                        emit(id, what, what.equals("data") ? Base64.encodeToString(d, 0, n, Base64.NO_WRAP) : new String(d, 0, n, StandardCharsets.UTF_8));
                    } });
                } finally {
                    keep(-1);
                }
            } });
        }

        @JavascriptInterface
        public void cancel(String id) {
            Downloads.halt(id);
            helpers.stop(id);
            link.cancel(id);
            stopped.put(id, true);
            HttpURLConnection c = live.remove(id);
            if (c != null) hangUp(c);
        }

        @JavascriptInterface
        public void request(String id, String method, String url, String headers, String body) {
            if (!id.matches("[0-9a-f-]{36}")) return;
            pool.execute(new Runnable() { @Override public void run() {
                keep(1);
                try {
                    exchange(id, method, url, headers, body);
                } finally {
                    keep(-1);
                }
            } });
        }

        private void exchange(String id, String method, String url, String headers, String body) {
            HttpURLConnection c = null;
            try {
                URL u = new URL(url);
                if (!allowed(u)) throw new IOException("This address is not allowed. Use https, or http on your own network.");
                c = (HttpURLConnection) u.openConnection();
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(15000);
                c.setReadTimeout(300000);
                c.setRequestMethod("GET".equals(method) ? "GET" : "POST");
                c.setRequestProperty("Accept-Encoding", "identity");
                JSONObject h = new JSONObject(headers);
                for (Iterator<String> k = h.keys(); k.hasNext(); ) {
                    String name = k.next();
                    c.setRequestProperty(name, h.getString(name));
                }
                live.put(id, c);
                if (stopped.containsKey(id)) return;
                if (!"GET".equals(method)) {
                    byte[] b = body.getBytes(StandardCharsets.UTF_8);
                    c.setDoOutput(true);
                    c.setFixedLengthStreamingMode(b.length);
                    try (OutputStream o = c.getOutputStream()) {
                        o.write(b);
                    }
                }
                int status = c.getResponseCode();
                emit(id, "status", String.valueOf(status));
                try (InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream()) {
                    byte[] buf = new byte[16384];
                    for (int n; in != null && (n = in.read(buf)) > 0; ) emit(id, "data", Base64.encodeToString(buf, 0, n, Base64.NO_WRAP));
                }
                emit(id, "end", "");
            } catch (Exception e) {
                String m = e.getMessage();
                boolean offline = e instanceof java.net.UnknownHostException || e instanceof java.net.ConnectException || e instanceof java.net.SocketTimeoutException;
                emit(id, "error", offline ? "Could not connect. Check the internet connection." : m == null ? "Network error" : m);
            } finally {
                live.remove(id);
                stopped.remove(id);
                if (c != null) c.disconnect();
            }
        }

        private boolean allowed(URL u) {
            if (u.getUserInfo() != null) return false;
            if (u.getProtocol().equals("https")) return true;
            return u.getProtocol().equals("http") && u.getHost().matches("localhost|127(\\.\\d{1,3}){3}|10(\\.\\d{1,3}){3}|192\\.168(\\.\\d{1,3}){2}|172\\.(1[6-9]|2\\d|3[01])(\\.\\d{1,3}){2}");
        }

        private void emit(String id, String event, String data) {
            js("trineNet('" + id + "','" + event + "'," + JSONObject.quote(data) + ")");
        }
    }

    private final Map<String, java.util.concurrent.SynchronousQueue<Boolean>> questions = new java.util.concurrent.ConcurrentHashMap<>();

    /** Shows a question under the status bar and waits for the tap, and for the fingerprint when that is on. No answer in time means no. */
    boolean ask(String title, String text, String yes, Helpers.Gone gone) {
        String id = java.util.UUID.randomUUID().toString();
        java.util.concurrent.SynchronousQueue<Boolean> answer = new java.util.concurrent.SynchronousQueue<>();
        questions.put(id, answer);
        try {
            js("islandAsk('" + id + "'," + JSONObject.quote(title) + "," + JSONObject.quote(text) + "," + JSONObject.quote(yes) + ",80)");
            new Bridge().tell("Trine needs your answer", title);
            Boolean b = null;
            for (int i = 0; i < 400 && b == null && (gone == null || !gone.now()); i++) b = answer.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (b == null || !b) return false;
            return !guard.getBoolean("finger", true) || !hasLock() || verify(title);
        } catch (InterruptedException e) {
            return false;
        } finally {
            questions.remove(id);
            js("islandDrop('" + id + "')");
        }
    }

    // ------------------------------------------------------------ fingerprint and lock

    private static final int CONFIRM = 77;
    private static boolean unlocked;
    private android.content.SharedPreferences guard;
    private View cover;
    private boolean checking, prompted;
    private long leftAt, checkedAt;
    private Finger.Result waitingFor;

    private boolean hasLock() {
        return ((android.app.KeyguardManager) getSystemService(KEYGUARD_SERVICE)).isDeviceSecure();
    }

    /** Android's own check. The answer comes from the system, never from the page. Called on the main thread. */
    private void check(String title, final Finger.Result to) {
        if (checking) {
            to.done(false);
            return;
        }
        if (!hasLock()) {
            to.done(false);
            return;
        }
        checking = true;
        Finger.Result once = new Finger.Result() {
            @Override
            public void done(boolean yes) {
                if (!checking) return;
                checking = false;
                checkedAt = android.os.SystemClock.elapsedRealtime();
                to.done(yes);
            }
        };
        try {
            if (Build.VERSION.SDK_INT >= 29) Finger.ask(this, title, "", once);
            else {
                waitingFor = once;
                startActivityForResult(((android.app.KeyguardManager) getSystemService(KEYGUARD_SERVICE)).createConfirmDeviceCredentialIntent(title, null), CONFIRM);
            }
        } catch (RuntimeException e) {
            once.done(false);
        }
    }

    /** The same, for work off the main thread. */
    private boolean verify(final String title) throws InterruptedException {
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        final boolean[] ok = {false};
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                check(title, new Finger.Result() {
                    @Override
                    public void done(boolean yes) {
                        ok[0] = yes;
                        done.countDown();
                    }
                });
            }
        });
        return done.await(90, java.util.concurrent.TimeUnit.SECONDS) && ok[0];
    }

    private boolean locks() {
        return guard.getBoolean("open", false) && hasLock();
    }

    /** Covers the app until Android has checked the user. */
    private void lock() {
        unlocked = false;
        prompted = false;
        web.setVisibility(View.INVISIBLE);
        if (cover != null) return;
        android.widget.LinearLayout l = new android.widget.LinearLayout(this);
        l.setOrientation(android.widget.LinearLayout.VERTICAL);
        l.setGravity(android.view.Gravity.CENTER);
        l.setBackgroundColor(0xff141415);
        l.setClickable(true);
        float d = getResources().getDisplayMetrics().density;
        android.widget.ImageView mark = new android.widget.ImageView(this);
        mark.setImageResource(getResources().getIdentifier("ic_front", "drawable", getPackageName()));
        l.addView(mark, new android.widget.LinearLayout.LayoutParams((int) (132 * d), (int) (132 * d)));
        android.widget.TextView t = new android.widget.TextView(this);
        t.setText("Unlock");
        t.setTextSize(17);
        t.setTextColor(0xff141415);
        t.setGravity(android.view.Gravity.CENTER);
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setColor(0xffededed);
        g.setCornerRadius(14 * d);
        t.setBackground(g);
        t.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                open();
            }
        });
        l.addView(t, new android.widget.LinearLayout.LayoutParams((int) (168 * d), (int) (48 * d)));
        cover = l;
        frame.addView(cover, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
    }

    private void open() {
        if (cover == null) return;
        prompted = true;
        check("Unlock Trine", new Finger.Result() {
            @Override
            public void done(boolean yes) {
                if (yes) uncover();
            }
        });
    }

    private void uncover() {
        unlocked = true;
        if (cover != null) frame.removeView(cover);
        cover = null;
        web.setVisibility(View.VISIBLE);
    }

    /** With the lock on, the list of recent apps does not show the chats either. */
    private void hideInRecents() {
        boolean on = guard.getBoolean("open", false);
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(!on);
        else if (on) getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        else getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
    }

    @Override
    protected void onStart() {
        super.onStart();
        // A short look at another app, or a sign-in page, does not lock it at once.
        if (!checking && leftAt > 0 && android.os.SystemClock.elapsedRealtime() - leftAt > 30000 && locks()) lock();
        // Coming back from a cancelled PIN screen does not ask again by itself. The button does.
        if (!checking && android.os.SystemClock.elapsedRealtime() - checkedAt > 2000) prompted = false;
    }

    @Override
    protected void onStop() {
        super.onStop();
        pool.execute(new Runnable() { @Override public void run() { link.close(); } });
        if (wifi != null && wifi.isHeld()) wifi.release();
        if (!checking) leftAt = android.os.SystemClock.elapsedRealtime();
    }

    /** Asks for the fastest picture the screen offers, such as 120 or 144 Hz. When saving battery, Android decides again. */
    private void smooth() {
        boolean fast = !saving();
        android.view.Display d = getWindowManager().getDefaultDisplay();
        android.view.Display.Mode now = d.getMode(), best = now;
        for (android.view.Display.Mode m : d.getSupportedModes())
            if (m.getPhysicalWidth() == now.getPhysicalWidth() && m.getPhysicalHeight() == now.getPhysicalHeight() && m.getRefreshRate() > best.getRefreshRate()) best = m;
        android.view.WindowManager.LayoutParams a = getWindow().getAttributes();
        int id = fast ? best.getModeId() : 0;
        if (a.preferredDisplayModeId != id) {
            a.preferredDisplayModeId = id;
            a.preferredRefreshRate = fast ? best.getRefreshRate() : 0;
            getWindow().setAttributes(a);
        }
        if (Build.VERSION.SDK_INT >= 35) {
            getWindow().setFrameRatePowerSavingsBalanced(!fast);
            web.setRequestedFrameRate(fast ? best.getRefreshRate() : 0);
        }
    }

    /** The two screens of a foldable can have different speeds. */
    @Override
    public void onConfigurationChanged(android.content.res.Configuration c) {
        super.onConfigurationChanged(c);
        smooth();
    }

    /** Encrypts API keys with a key that never leaves the phone's key store. */
    private static final class Vault {
        private static SecretKey key() throws Exception {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            SecretKey k = (SecretKey) ks.getKey("trine", null);
            if (k != null) return k;
            KeyGenerator g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            g.init(new KeyGenParameterSpec.Builder("trine", KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
            return g.generateKey();
        }

        static byte[] seal(byte[] plain) throws Exception {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key());
            byte[] iv = c.getIV(), body = c.doFinal(plain), out = new byte[1 + iv.length + body.length];
            out[0] = (byte) iv.length;
            System.arraycopy(iv, 0, out, 1, iv.length);
            System.arraycopy(body, 0, out, 1 + iv.length, body.length);
            return out;
        }

        static byte[] open(byte[] b) throws Exception {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, b, 1, b[0]));
            return c.doFinal(b, 1 + b[0], b.length - 1 - b[0]);
        }
    }
}
