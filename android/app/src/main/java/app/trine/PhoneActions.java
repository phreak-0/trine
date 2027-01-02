package app.trine;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.AudioManager;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.provider.AlarmClock;
import android.provider.CalendarContract;
import android.provider.Settings;

import java.io.File;
import java.io.IOException;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** The things an AI may do on the phone. Calls, messages, events and links always end with the user's own tap. */
final class PhoneActions implements Helpers.Phone {
    private final Activity app;
    private final File folder;

    PhoneActions(Activity app, File folder) {
        this.app = app;
        this.folder = folder;
    }

    @Override
    public String act(String[] w) {
        String what = w.length > 0 ? w[0] : "", one = w.length > 1 ? w[1] : "", rest = join(w, 1), label = join(w, 2);
        try {
            switch (what) {
                case "info": return info();
                case "apps": return android.text.TextUtils.join("\n", apps().keySet());
                case "open-app": return openApp(rest);
                case "open-url":
                    if (!one.startsWith("https://")) return "Only https links can be opened.";
                    if (!confirm("Open this link?", one)) return "The user said no.";
                    return start(new Intent(Intent.ACTION_VIEW, Uri.parse(one)), "Opened the link.");
                case "alarm": {
                    if (!one.matches("([01]?\\d|2[0-3]):[0-5]\\d")) return "Give the time as HH:MM.";
                    String[] t = one.split(":");
                    return start(new Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, Integer.parseInt(t[0])).putExtra(AlarmClock.EXTRA_MINUTES, Integer.parseInt(t[1]))
                            .putExtra(AlarmClock.EXTRA_MESSAGE, label).putExtra(AlarmClock.EXTRA_SKIP_UI, true), "Alarm set for " + one + ".");
                }
                case "timer": {
                    if (!one.matches("\\d{1,5}")) return "Give the time in seconds.";
                    return start(new Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, Integer.parseInt(one)).putExtra(AlarmClock.EXTRA_MESSAGE, label).putExtra(AlarmClock.EXTRA_SKIP_UI, true), "Timer started.");
                }
                case "event": {
                    Date at = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).parse(w.length > 2 ? w[2] : "");
                    long minutes = w.length > 3 && w[3].matches("\\d{1,5}") ? Long.parseLong(w[3]) : 60;
                    return start(new Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI).putExtra(CalendarContract.Events.TITLE, one)
                            .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, at.getTime()).putExtra(CalendarContract.EXTRA_EVENT_END_TIME, at.getTime() + minutes * 60000), "The calendar is open. The user has to save it.");
                }
                case "call": return start(new Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", one, null)), "The dialer is open. The user has to call.");
                case "sms": return start(new Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", one, null)).putExtra("sms_body", label), "The message is ready. The user has to send it.");
                case "share": return start(Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, rest), null), "The user is choosing where to share it.");
                case "copy": return copy(rest);
                case "notify": return notice(rest);
                case "maps": return start(new Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(rest))), "Opened the map.");
                case "torch": return torch(one.equals("on"));
                case "volume": return volume(one);
                case "settings": return start(new Intent(page(one)), "Opened settings.");
                case "show": return show(one);
                default: return "Unknown action. Run: phone help";
            }
        } catch (ParseException e) {
            return "Give the date as \"YYYY-MM-DD HH:MM\".";
        } catch (RuntimeException e) {
            return "Android did not allow it: " + e.getMessage();
        }
    }

    private static String join(String[] w, int from) {
        StringBuilder b = new StringBuilder();
        for (int i = from; i < w.length; i++) b.append(i > from ? " " : "").append(w[i]);
        return b.toString();
    }

    private String start(Intent i, String done) {
        try {
            app.startActivity(i);
            return done;
        } catch (ActivityNotFoundException e) {
            return "No app on this phone can do that.";
        }
    }

    private String info() {
        BatteryManager b = (BatteryManager) app.getSystemService(Context.BATTERY_SERVICE);
        return Build.MANUFACTURER + " " + Build.MODEL + ", Android " + Build.VERSION.RELEASE + "\nBattery " + b.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) + "%" + (b.isCharging() ? ", charging" : "")
                + "\nFree space " + folder.getUsableSpace() / 1000000000 + " of " + folder.getTotalSpace() / 1000000000 + " GB\nTime " + new SimpleDateFormat("yyyy-MM-dd HH:mm EEEE", Locale.ENGLISH).format(new Date()) + "\nLanguage " + Locale.getDefault().toLanguageTag();
    }

    private TreeMap<String, String> apps() {
        TreeMap<String, String> m = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        List<ResolveInfo> l = app.getPackageManager().queryIntentActivities(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0);
        for (ResolveInfo r : l) m.put(r.loadLabel(app.getPackageManager()).toString(), r.activityInfo.packageName);
        return m;
    }

    private String openApp(String name) {
        TreeMap<String, String> m = apps();
        String id = m.get(name);
        for (java.util.Map.Entry<String, String> e : m.entrySet()) if (id == null && e.getKey().toLowerCase(Locale.ROOT).contains(name.toLowerCase(Locale.ROOT))) id = e.getValue();
        Intent i = id == null || name.isEmpty() ? null : app.getPackageManager().getLaunchIntentForPackage(id);
        return i == null ? "No app with that name. Run: phone apps" : start(i, "Opened " + name + ".");
    }

    private boolean confirm(String title, String text) {
        return confirm(title, text, "Open");
    }

    @Override
    public boolean allow(String who, String command, boolean more, Helpers.Gone gone) {
        String c = command.replaceAll("[\\p{Cntrl}&&[^\n\t]]", "");
        if (c.length() > 1500) c = c.substring(0, 1500) + " … (" + (c.length() - 1500) + " more characters)";
        return ((MainActivity) app).ask("Let " + who + (c.isEmpty() ? " run commands?" : " run this?"), (c.isEmpty() ? "" : "\1" + c + "\2") + (more ? "Counts for all commands of this answer." : ""), "Allow", gone);
    }

    /** Shows the question on the page. Only a tap on it says yes. */
    boolean confirm(String title, String text, String yesLabel) {
        return ((MainActivity) app).ask(title, text, yesLabel, null);
    }

    private String copy(final String text) {
        app.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                ((ClipboardManager) app.getSystemService(Context.CLIPBOARD_SERVICE)).setPrimaryClip(ClipData.newPlainText("Trine", text));
            }
        });
        return "Copied.";
    }

    private String notice(String text) {
        NotificationManager m = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
        m.createNotificationChannel(new NotificationChannel("ai", "Messages from your AI", NotificationManager.IMPORTANCE_DEFAULT));
        Keep.init(app);
        Keep.show(m, (int) (System.currentTimeMillis() / 1000), "ai", android.R.drawable.stat_notify_chat, "Trine", text, "Message", android.app.PendingIntent.getActivity(app, 0, new Intent(app, MainActivity.class), android.app.PendingIntent.FLAG_IMMUTABLE));
        return m.areNotificationsEnabled() ? "Shown." : "Notifications from Trine are turned off on this phone.";
    }

    private String torch(boolean on) {
        CameraManager c = (CameraManager) app.getSystemService(Context.CAMERA_SERVICE);
        try {
            for (String id : c.getCameraIdList()) {
                if (!Boolean.TRUE.equals(c.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE))) continue;
                c.setTorchMode(id, on);
                return on ? "The torch is on." : "The torch is off.";
            }
        } catch (CameraAccessException e) {
            return "The camera is busy.";
        }
        return "This phone has no torch.";
    }

    private String volume(String v) {
        if (!v.matches("\\d{1,3}")) return "Give a number from 0 to 100.";
        AudioManager a = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        a.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(a.getStreamMaxVolume(AudioManager.STREAM_MUSIC) * Math.min(100, Integer.parseInt(v)) / 100f), AudioManager.FLAG_SHOW_UI);
        return "Volume set to " + v + "%.";
    }

    private static String page(String p) {
        switch (p) {
            case "wifi": return Settings.ACTION_WIFI_SETTINGS;
            case "bluetooth": return Settings.ACTION_BLUETOOTH_SETTINGS;
            case "display": return Settings.ACTION_DISPLAY_SETTINGS;
            case "sound": return Settings.ACTION_SOUND_SETTINGS;
            case "battery": return Settings.ACTION_BATTERY_SAVER_SETTINGS;
            case "apps": return Settings.ACTION_APPLICATION_SETTINGS;
            default: return Settings.ACTION_SETTINGS;
        }
    }

    private String show(String path) {
        File f;
        try {
            f = new File(folder, path.replaceFirst("^/phone/?", "")).getCanonicalFile();
            if (!f.getPath().startsWith(folder.getCanonicalPath() + "/") || !f.isFile()) return "That file is not there anymore.";
        } catch (IOException e) {
            return "That file could not be opened.";
        }
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicReference<Uri> uri = new AtomicReference<>();
        MediaScannerConnection.scanFile(app, new String[]{f.getPath()}, null, new MediaScannerConnection.OnScanCompletedListener() {
            @Override
            public void onScanCompleted(String p, Uri u) {
                uri.set(u);
                done.countDown();
            }
        });
        try {
            done.await(6, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            // Handled below: there is no address to open.
        }
        if (uri.get() == null) return "Android could not open that file from here. Look for it in your file manager.";
        String type = f.getName().toLowerCase(Locale.ROOT).endsWith(".apk") ? "application/vnd.android.package-archive" : app.getContentResolver().getType(uri.get());
        return start(new Intent(Intent.ACTION_VIEW).setDataAndType(uri.get(), type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Opened " + f.getName() + ".");
    }
}
