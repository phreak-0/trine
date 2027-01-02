package app.trine;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import java.io.File;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Keeps Trine alive while it has something to finish, and shows downloads with their progress.
 * With nothing to do it is not there, so it costs no battery.
 * Android closes an app that stops such a service before it has shown its notification,
 * so an early stop waits until then. The fields are used from the main thread only.
 */
public class Keep extends Service {
    private static final String STOP = "stop", HIDE = "hide";
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final AtomicBoolean due = new AtomicBoolean();
    private static Context app;
    private static Helpers helpers;
    private static boolean working, wanted, up, sticky, hidden;
    private static long shown;
    private static PowerManager.WakeLock wake;
    private static WifiManager.WifiLock wifi;
    static boolean onScreen;

    static void init(Context c) {
        if (app != null) return;
        app = c.getApplicationContext();
        helpers = new Helpers(new File(app.getFilesDir(), "linux"), null, null);
        Downloads.watch = new Downloads.Watch() {
            @Override
            public void changed() {
                // At most one update a second: more is not visible and only costs battery.
                if (due.compareAndSet(false, true)) main.postDelayed(refresh, Math.max(50, Math.min(1000, shown + 1000 - System.currentTimeMillis())));
            }

            @Override
            public void ended(final String name, final String problem) {
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        result(name, problem);
                    }
                });
            }
        };
    }

    /** One set of helpers for the downloads that belong to no screen. */
    static Helpers helpers() {
        return helpers;
    }

    static File models(Context c) {
        return new File(c.getFilesDir(), "models");
    }

    static final Downloads.Net NET = new Downloads.Net() {
        @Override
        public boolean on() {
            try {
                ConnectivityManager m = (ConnectivityManager) app.getSystemService(CONNECTIVITY_SERVICE);
                NetworkCapabilities n = m.getNetworkCapabilities(m.getActiveNetwork());
                return n != null && n.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
            } catch (RuntimeException e) {
                return true;
            }
        }
    };

    /** Unfinished answers while Trine is not on the screen. */
    static void work(boolean on) {
        working = on;
        apply();
    }

    private static final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            due.set(false);
            shown = System.currentTimeMillis();
            apply();
        }
    };

    private static void apply() {
        List<Downloads.Item> l = Downloads.all();
        boolean loads = !l.isEmpty(), model = false, on = working || loads;
        for (Downloads.Item it : l) model |= it.file != null;
        locks(on, loads);
        if (!loads) hidden = false;
        try {
            // Started once more for a model, so that Android starts it again if it ever closes it.
            if (on && (!wanted || model && !sticky)) {
                wanted = true;
                sticky = model;
                app.startForegroundService(new Intent(app, Keep.class));
            } else if (!on && wanted) {
                wanted = false;
                sticky = false;
                if (up) app.stopService(new Intent(app, Keep.class));
            } else if (on && up && !hidden) ((NotificationManager) app.getSystemService(NOTIFICATION_SERVICE)).notify(1, notification());
        } catch (RuntimeException e) {
            // Android may refuse this; the work still continues.
            wanted = false;
        }
    }

    /** The processor and Wi-Fi stay on only while something is unfinished. */
    private static void locks(boolean on, boolean loads) {
        try {
            if (wake == null) {
                wake = ((PowerManager) app.getSystemService(POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "trine:work");
                wake.setReferenceCounted(false);
                wifi = ((WifiManager) app.getSystemService(WIFI_SERVICE)).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "trine:download");
                wifi.setReferenceCounted(false);
            }
            if (loads) wake.acquire(10 * 60000L);
            else if (on && !wanted) wake.acquire(15 * 60000L);
            else if (!on && wake.isHeld()) wake.release();
            if (loads && !wifi.isHeld()) wifi.acquire();
            else if (!loads && wifi.isHeld()) wifi.release();
        } catch (RuntimeException ignored) {
            // Slower with the screen off, but it still works.
        }
    }

    private static PendingIntent screen() {
        return PendingIntent.getActivity(app, 0, new Intent(app, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
    }

    private static PendingIntent self(String action, String id) {
        return PendingIntent.getService(app, action.equals(STOP) ? 1 : 2, new Intent(app, Keep.class).setAction(action).putExtra("id", id), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private static NotificationManager channel(String id, String name, int weight) {
        NotificationManager m = (NotificationManager) app.getSystemService(NOTIFICATION_SERVICE);
        m.createNotificationChannel(new NotificationChannel(id, name, weight));
        return m;
    }

    private static Notification notification() {
        List<Downloads.Item> l = Downloads.all();
        if (l.isEmpty()) {
            channel("work", "Working", NotificationManager.IMPORTANCE_LOW);
            return Island.dress(app, new Notification.Builder(app, "work").setSmallIcon(android.R.drawable.stat_notify_sync).setContentTitle("Trine is working").setContentIntent(screen()).setOngoing(true), "Trine is working", "It goes on while you use other apps", "Working", true).build();
        }
        channel("downloads", "Downloads", NotificationManager.IMPORTANCE_LOW);
        Downloads.Item it = l.get(0);
        long have = it.have, total = it.total, left = it.left();
        String text = total <= 0 ? it.what : String.format("%,d of %,d MB", have / 1000000, total / 1000000) + (left < 0 ? "" : left < 60 ? ", less than a minute left" : left < 5400 ? ", about " + (left + 30) / 60 + " min left" : ", about " + (left + 1800) / 3600 + " h left");
        Notification.Builder b = new Notification.Builder(app, "downloads").setSmallIcon(android.R.drawable.stat_sys_download).setContentTitle("Downloading " + it.name + (l.size() > 1 ? " and " + (l.size() - 1) + " more" : ""))
                .setContentText(text).setProgress(1000, total > 0 ? (int) (have * 1000 / total) : 0, total <= 0).setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false).setCategory(Notification.CATEGORY_PROGRESS)
                .setContentIntent(screen()).setDeleteIntent(self(HIDE, "")).addAction(new Notification.Action.Builder(null, "Cancel", self(STOP, it.id)).build());
        if (total > 0) b.setSubText(have * 100 / total + "%");
        Island.dress(app, b, "Downloading " + it.name, text, total > 0 ? have * 100 / total + "%" : "…", true);
        // Without this, newer Androids wait ten seconds before they show it.
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        return b.build();
    }

    /** One notification about something that happened. On Android 16 it sits in the status bar for a moment first. */
    static void show(final NotificationManager m, final int id, final String channel, final int icon, final String title, final String text, String brief, final PendingIntent open) {
        final Context c = app;
        Notification.Builder b = plain(c, channel, icon, title, text, open);
        m.notify(id, Island.dress(c, b, title, text, brief, false).build());
        if (!Island.settles()) return;
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() { @Override public void run() {
            // Only when the user has not put it away.
            for (android.service.notification.StatusBarNotification n : m.getActiveNotifications()) if (n.getId() == id) { m.notify(id, plain(c, channel, icon, title, text, open).build()); return; }
        } }, 10000);
    }

    private static Notification.Builder plain(Context c, String channel, int icon, String title, String text, PendingIntent open) {
        return new Notification.Builder(c, channel).setSmallIcon(icon).setContentTitle(title).setContentText(text).setStyle(new Notification.BigTextStyle().bigText(text)).setContentIntent(open).setAutoCancel(true).setOnlyAlertOnce(true);
    }

    private static void result(String name, String problem) {
        if (onScreen) return;
        NotificationManager m = channel("finished", "Finished downloads", NotificationManager.IMPORTANCE_DEFAULT);
        String text = problem == null ? "You can use it without internet now." : problem;
        show(m, 3, "finished", problem == null ? android.R.drawable.stat_sys_download_done : android.R.drawable.stat_notify_error, problem == null ? name + " is ready" : name + " was not downloaded", text, problem == null ? "Ready" : "Failed", screen());
    }

    @Override
    public int onStartCommand(Intent i, int flags, int id) {
        init(this);
        String action = i == null ? null : i.getAction();
        if (HIDE.equals(action)) hidden = true;
        else startForeground(1, notification());
        up = true;
        if (STOP.equals(action)) Downloads.halt(String.valueOf(i.getStringExtra("id")));
        // Android closed Trine and has now started this again: an unfinished model goes on.
        if (i == null && Downloads.resume(helpers, models(this), NET)) wanted = sticky = true;
        if (!wanted) {
            stopForeground(true);
            stopSelf(id);
        }
        return sticky ? START_STICKY : START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        up = false;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent i) {
        return null;
    }
}
