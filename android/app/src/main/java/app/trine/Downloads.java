package app.trine;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Everything that is being downloaded, for the whole app and not for one screen.
 * A model belongs to no screen at all: it goes on when Trine is swiped away, waits when the internet drops,
 * and leaves a note on the phone so that it can go on after Android closed the app.
 */
final class Downloads {
    /** Told when the notification has something new to show. */
    interface Watch {
        void changed();

        void ended(String name, String problem);
    }

    interface Net {
        boolean on();
    }

    /** Gets one model once. Tests put their own here. */
    interface Fetch {
        void run(Item it) throws Exception;
    }

    static final class Item {
        final String id;
        final Helpers helpers;
        /** Set for a model only. */
        String file, url;
        File folder;
        volatile String name, what = "Starting";
        volatile long have, total;
        volatile boolean halted;
        private volatile long moved = System.currentTimeMillis(), since, sinceHave;
        private final List<Listener> listeners = new ArrayList<>();

        Item(String id, Helpers helpers, String name) {
            this.id = id;
            this.helpers = helpers;
            this.name = name;
        }

        /** Seconds left at the speed so far, or -1 when it is too early to say. */
        long left() {
            long t = System.currentTimeMillis() - since, got = have - sinceHave;
            return since == 0 || t < 5000 || got <= 0 || total <= have ? -1 : (total - have) * t / got / 1000;
        }
    }

    private static final class Listener {
        final String id;
        final Helpers.Out out;
        final CountDownLatch done = new CountDownLatch(1);

        Listener(String id, Helpers.Out out) {
            this.id = id;
            this.out = out;
        }
    }

    static volatile Watch watch;
    static volatile Fetch fetch;
    /** How long to wait for the internet to come back, and how often to look. */
    static long patience = 30 * 60000L, step = 5000;
    private static final Map<String, Item> items = new LinkedHashMap<>();

    private Downloads() {
    }

    // ------------------------------------------------------------ all downloads

    static void open(Helpers h, String id, String name) {
        synchronized (items) {
            Item it = items.get(id);
            if (it == null) items.put(id, new Item(id, h, name));
            else if (it.file == null) it.name = name;
        }
        changed();
    }

    static void step(String id, String what, long have, long total) {
        Item it;
        synchronized (items) {
            it = items.get(id);
        }
        if (it == null) return;
        // The speed is measured from where this part, or this try, began.
        if (it.since == 0 || have < it.have || total != it.total) {
            it.since = System.currentTimeMillis();
            it.sinceHave = have;
        }
        it.what = what;
        it.have = have;
        it.total = total;
        it.moved = System.currentTimeMillis();
        changed();
    }

    /** The job of this download has ended. A model closes itself. */
    static void close(String id) {
        synchronized (items) {
            Item it = items.get(id);
            if (it == null || it.file != null) return;
            items.remove(id);
        }
        changed();
    }

    static List<Item> all() {
        synchronized (items) {
            List<Item> l = new ArrayList<>();
            for (Item it : items.values()) if (!it.halted) l.add(it);
            return l;
        }
    }

    /** Stops a download by its own number or by that of a screen that follows it. */
    static void halt(String id) {
        List<Item> l = new ArrayList<>();
        synchronized (items) {
            for (Item it : items.values()) {
                boolean mine = it.id.equals(id);
                for (Listener x : it.listeners) mine |= x.id.equals(id);
                if (mine && !it.halted) l.add(it);
            }
            for (Item it : l) {
                it.halted = true;
                if (it.file != null) note(it.folder).delete();
            }
        }
        for (Item it : l) it.helpers.stop(it.id);
        if (!l.isEmpty()) changed();
    }

    private static void changed() {
        Watch w = watch;
        if (w != null) w.changed();
    }

    // ------------------------------------------------------------ models

    private static File note(File folder) {
        return new File(folder, "pending");
    }

    private static Item model() {
        for (Item it : items.values()) if (it.file != null) return it;
        return null;
    }

    /** The file that is on its way, or that still waits to go on. Empty when there is none. */
    static String busy(File folder) {
        synchronized (items) {
            Item it = model();
            if (it != null) return it.halted ? "" : it.file;
        }
        String[] n = read(folder);
        return n == null ? "" : n[0];
    }

    private static String[] read(File folder) {
        try {
            String[] n = new String(Files.readAllBytes(note(folder).toPath()), StandardCharsets.UTF_8).split("\n");
            return n.length == 3 && allowed(n[0], n[2]) ? n : null;
        } catch (IOException e) {
            return null;
        }
    }

    private static boolean allowed(String file, String url) {
        return LocalAI.safe(file) && url.matches("https://huggingface\\.co/[A-Za-z0-9._-]+/[A-Za-z0-9._-]+/resolve/main/" + java.util.regex.Pattern.quote(file));
    }

    /** Starts a model download, or follows the one that is already running, and returns when it has ended or the screen has gone. */
    static void follow(Helpers h, File folder, String id, String file, String name, String url, Helpers.Out out, Net net) {
        Listener me = new Listener(id, out);
        try {
            if (!allowed(file, url)) throw new IOException("This model address is not allowed.");
            out.send("status", Helpers.bytes("200"));
            Item it;
            synchronized (items) {
                // One that was just cancelled needs a moment to end.
                for (long end = System.currentTimeMillis() + 70000; (it = model()) != null && it.halted && System.currentTimeMillis() < end; ) items.wait(500);
                if (it != null && !it.file.equals(file)) throw new IOException("One model at a time. Wait for the other download.");
                if (it == null && new File(folder, file).isFile()) {
                    out.send("end", new byte[0]);
                    return;
                }
                if (it == null) it = begin(h, folder, file, name, url, net);
                it.listeners.add(me);
            }
            if (it.total > 0) Helpers.progress(out, it.what, it.have, it.total);
            me.done.await();
        } catch (Exception e) {
            out.send("error", Helpers.bytes(String.valueOf(e.getMessage())));
        }
    }

    /** Goes on with a download that was cut off. False when there is none. */
    static boolean resume(Helpers h, File folder, Net net) {
        synchronized (items) {
            if (model() != null) return true;
            String[] n = read(folder);
            if (n == null) return false;
            if (new File(folder, n[0]).isFile()) {
                note(folder).delete();
                return false;
            }
            try {
                begin(h, folder, n[0], n[1], n[2], net);
                return true;
            } catch (IOException e) {
                return false;
            }
        }
    }

    /** The screen that listened is gone. The downloads go on. */
    static void detach() {
        synchronized (items) {
            for (Item it : items.values()) {
                for (Listener l : it.listeners) l.done.countDown();
                it.listeners.clear();
            }
        }
    }

    private static Item begin(Helpers h, File folder, String file, String name, String url, final Net net) throws IOException {
        if (!folder.isDirectory() && !folder.mkdirs()) throw new IOException("There is not enough space on the phone.");
        name = name.replaceAll("[\\p{Cntrl}]", "").trim();
        if (name.isEmpty()) name = "Local AI";
        final Item it = new Item(UUID.randomUUID().toString(), h, name);
        it.file = file;
        it.url = url;
        it.folder = folder;
        Files.write(note(folder).toPath(), (file + "\n" + name + "\n" + url).getBytes(StandardCharsets.UTF_8));
        items.put(it.id, it);
        Thread t = new Thread("model download") {
            @Override
            public void run() {
                work(it, net);
            }
        };
        t.start();
        changed();
        return it;
    }

    private static void work(Item it, Net net) {
        String problem = null;
        boolean later = false;
        try {
            while (true) {
                try {
                    if (fetch != null) fetch.run(it);
                    else get(it);
                    break;
                } catch (IOException e) {
                    if (it.halted || !passing(e)) throw e;
                    if (System.currentTimeMillis() - it.moved > patience) {
                        later = true;
                        throw new IOException("There was no internet for a long time. It goes on where it stopped when you open Trine again.");
                    }
                    tell(it, "Waiting for the internet", 0, 0, false);
                    for (int i = 0; !it.halted && System.currentTimeMillis() - it.moved <= patience && (i == 0 || !net.on()); i++) Helpers.pause(step);
                    if (it.halted) throw e;
                }
            }
        } catch (Throwable e) {
            problem = it.halted ? "Stopped" : e.getMessage() == null ? e.toString() : e.getMessage();
        }
        List<Listener> l;
        synchronized (items) {
            if (!later) note(it.folder).delete();
            items.remove(it.id);
            l = new ArrayList<>(it.listeners);
            items.notifyAll();
        }
        it.helpers.forget(it.id);
        for (Listener x : l) {
            if (problem == null) x.out.send("end", new byte[0]);
            else x.out.send("error", Helpers.bytes(problem));
            x.done.countDown();
        }
        Watch w = watch;
        if (w != null && !it.halted) w.ended(it.name, problem);
        changed();
    }

    /** Trouble with the connection, which a later try can fix. */
    private static boolean passing(IOException e) {
        return e instanceof java.net.UnknownHostException || e instanceof java.net.SocketException || e instanceof java.net.SocketTimeoutException || e instanceof java.net.ProtocolException
                || e instanceof javax.net.ssl.SSLException || e instanceof java.io.EOFException || String.valueOf(e.getMessage()).matches("(?s).*(unexpected end of stream|stopped\\. Try again).*");
    }

    private static void get(final Item it) throws Exception {
        String sum = LocalAI.checksum(it.url);
        File part = new File(it.folder, it.file + ".part");
        it.helpers.download(it.id, it.url, part, it.name, new Helpers.Out() {
            @Override
            public void send(String event, byte[] data) {
                pass(it, event, data);
            }
        }, 1);
        tell(it, "Checking the model", 0, 0, true);
        if (!sum.equalsIgnoreCase(Helpers.hash(part, "SHA-256"))) {
            Files.deleteIfExists(part.toPath());
            throw new IOException("The download was damaged. Try again.");
        }
        if (it.halted) throw new IOException("Stopped");
        if (!part.renameTo(new File(it.folder, it.file))) throw new IOException("There is not enough space on the phone.");
    }

    /** To the notification and to the screen, if there is one. */
    static void tell(Item it, String what, long have, long total, boolean moved) {
        long before = it.moved;
        step(it.id, what, have, total);
        if (!moved) it.moved = before;
        try {
            pass(it, "data", Helpers.bytes(new JSONObject().put("what", what).put("have", have).put("total", total) + "\n"));
        } catch (JSONException ignored) {
            // Only a progress message.
        }
    }

    private static void pass(Item it, String event, byte[] data) {
        List<Listener> l;
        synchronized (items) {
            l = new ArrayList<>(it.listeners);
        }
        for (Listener x : l) x.out.send(event, data);
    }
}
