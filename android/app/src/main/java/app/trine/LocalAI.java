package app.trine;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.zip.GZIPInputStream;
import org.json.JSONException;
import org.json.JSONObject;

/** Runs an open model on the phone itself, with the llama.cpp engine that comes inside Trine. */
final class LocalAI {
    private static final String VERSION = "b13699";
    private final File dir, models;
    private final Helpers helpers;
    private final Helpers.Source assets;
    private final Object starting = new Object();
    private volatile Process process;
    private volatile String file = "", address = "", key = "";
    /** Tests put another build of the engine here. */
    File engine;

    LocalAI(File dir, Helpers helpers, Helpers.Source assets) {
        this.dir = dir;
        this.helpers = helpers;
        this.assets = assets;
        models = new File(dir, "models");
        engine = new File(dir, "engine-" + VERSION);
    }

    /** What is on the phone, and what it could hold. */
    String info(long memory) {
        try {
            JSONObject have = new JSONObject();
            File[] l = models.listFiles();
            if (l != null) for (File f : l) if (f.getName().endsWith(".gguf")) have.put(f.getName(), f.length());
            return new JSONObject().put("ram", memory / 1048576).put("free", dir.getUsableSpace() / 1000000).put("files", have).put("getting", Downloads.busy(models)).put("on", alive() ? file : "").toString();
        } catch (JSONException e) {
            return "{}";
        }
    }

    static boolean safe(String name) {
        return name.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,120}\\.gguf");
    }

    /** Hugging Face states the file's checksum before it redirects to the download. */
    static String checksum(String url) throws IOException {
        for (int hop = 0; hop < 4; hop++) {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            try {
                c.setInstanceFollowRedirects(false);
                c.setRequestMethod("HEAD");
                c.setConnectTimeout(20000);
                c.setReadTimeout(30000);
                int s = c.getResponseCode();
                String tag = c.getHeaderField("X-Linked-Etag"), to = c.getHeaderField("Location");
                if (tag != null && tag.replace("\"", "").matches("[0-9a-f]{64}")) return tag.replace("\"", "");
                if (s < 300 || s > 399 || to == null) throw new IOException("The model page did not answer (" + s + "). Try again later.");
                URL next = new URL(new URL(url), to);
                if (!next.getProtocol().equals("https") || !next.getHost().equals("huggingface.co")) break;
                url = next.toString();
            } finally {
                c.disconnect();
            }
        }
        throw new IOException("The model could not be checked, so it was not downloaded.");
    }

    void remove(String name) throws IOException {
        if (!safe(name)) return;
        if (name.equals(file)) stop();
        Files.deleteIfExists(new File(models, name).toPath());
        Files.deleteIfExists(new File(models, name + ".part").toPath());
    }

    private boolean alive() {
        Process p = process;
        return p != null && p.isAlive();
    }

    void stop() {
        Process p = process;
        process = null;
        if (p != null) p.destroyForcibly();
    }

    /** Opens the model if it is not open yet. Returns its address and the key that only Trine knows. */
    String start(String name, int context) throws Exception {
        synchronized (starting) {
            if (!alive() || !name.equals(file)) {
                Process old = process;
                boolean broke = old != null && !old.isAlive() && broken(old.exitValue());
                stop();
                File model = new File(models, name);
                if (!safe(name) || !model.isFile()) throw new IOException("This model is not on the phone any more. Download it again in Settings, Local AI.");
                unpack();
                if (broke) simplify();
                int port;
                try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
                    port = s.getLocalPort();
                }
                String secret = UUID.randomUUID().toString();
                List<String> a = new ArrayList<>(Arrays.asList(new File(engine, "llama-server").getPath(), "-m", model.getPath(), "--host", "127.0.0.1", "--port", "" + port, "-c", "" + context,
                        "-np", "1", "-t", "" + threads(), "--poll", "0", "--prio", "-1", "-b", "512", "-ub", "256", "--cache-ram", "0", "--no-ui", "--no-slots", "--offline", "--sleep-idle-seconds", "300"));
                ProcessBuilder b = new ProcessBuilder(a).directory(engine).redirectErrorStream(true);
                b.environment().put("LD_LIBRARY_PATH", engine.getPath());
                b.environment().put("LLAMA_API_KEY", secret);
                b.environment().put("TMPDIR", dir.getPath());
                Process p = b.start();
                final ByteArrayOutputStream said = new ByteArrayOutputStream();
                Thread t = drain(p, said);
                process = p;
                file = name;
                key = secret;
                address = "http://127.0.0.1:" + port;
                long end = System.currentTimeMillis() + 180000;
                while (!healthy()) {
                    if (!p.isAlive()) {
                        t.join(1000);
                        if (process != p) throw new IOException("Stopped");
                        // Some processors do not manage the fastest version, so the plain one gets a try.
                        if (broken(p.exitValue()) && simplify()) return start(name, context);
                        if (p.exitValue() == 137) throw new IOException(MEMORY);
                        throw new IOException(why(said.toString("UTF-8")));
                    }
                    if (System.currentTimeMillis() > end) {
                        stop();
                        throw new IOException("The model took too long to open.");
                    }
                    Helpers.pause(100);
                }
            }
            return new JSONObject().put("url", address + "/v1").put("key", key).toString();
        }
    }

    private static final String MEMORY = "The phone did not have enough free memory for this model. Close other apps or choose a smaller one.";

    /** Ended by an instruction or memory error of its own, not by us or by Android. */
    private static boolean broken(int exit) {
        return exit == 132 || exit == 134 || exit == 135 || exit == 139;
    }

    /** Leaves only the versions that every phone can run. False when that was done before. */
    private boolean simplify() {
        boolean changed = false;
        File[] l = engine.listFiles();
        if (l != null) for (File f : l) if (f.getName().startsWith("libggml-cpu-") && !f.getName().endsWith("v8.0_1.so") && !f.getName().endsWith("v8.2_1.so")) changed |= f.delete();
        return changed;
    }

    private static String why(String log) {
        if (log.isEmpty() || log.matches("(?si).*(out of memory|failed to allocate|bad_alloc).*")) return MEMORY;
        String[] l = log.trim().split("\n");
        for (int i = l.length - 1; i >= 0; i--) if (l[i].contains(" E ") || l[i].toLowerCase().contains("error")) return "The model could not be opened. " + l[i].trim();
        return "The model could not be opened. " + l[l.length - 1].trim();
    }

    private Thread drain(final Process p, final ByteArrayOutputStream said) {
        Thread t = new Thread() {
            @Override
            public void run() {
                byte[] b = new byte[4096];
                try (InputStream in = p.getInputStream()) {
                    for (int n; (n = in.read(b)) > 0; ) {
                        // Only the latest lines matter.
                        if (said.size() > 60000) said.reset();
                        said.write(b, 0, n);
                    }
                } catch (IOException ignored) {
                    // The program ended.
                }
            }
        };
        t.setDaemon(true);
        t.start();
        return t;
    }

    private boolean healthy() {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(address + "/health").openConnection();
            c.setConnectTimeout(1000);
            c.setReadTimeout(2000);
            return c.getResponseCode() == 200;
        } catch (IOException e) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private void unpack() throws IOException {
        File mark = new File(engine, "ready");
        if (mark.exists()) return;
        File[] old = dir.listFiles();
        if (old != null) for (File f : old) if (f.getName().startsWith("engine-")) wipe(f);
        if (!engine.mkdirs()) throw new IOException("There is not enough space on the phone.");
        try (InputStream in = assets.open("engine.bin")) {
            Helpers.untar(new GZIPInputStream(new BufferedInputStream(in, 65536), 65536), engine, null, null);
        }
        Files.write(mark.toPath(), VERSION.getBytes(StandardCharsets.UTF_8));
    }

    private static void wipe(File f) {
        File[] l = f.listFiles();
        if (l != null) for (File x : l) wipe(x);
        f.delete();
    }

    /** The fast cores only: the small ones slow the rest down, and more than four mostly makes heat. */
    private static int threads() {
        int all = Runtime.getRuntime().availableProcessors();
        List<Long> speeds = new ArrayList<>();
        long low = Long.MAX_VALUE;
        for (int i = 0; i < all; i++) {
            try {
                long v = Long.parseLong(new String(Files.readAllBytes(new File("/sys/devices/system/cpu/cpu" + i + "/cpufreq/cpuinfo_max_freq").toPath()), StandardCharsets.UTF_8).trim());
                speeds.add(v);
                low = Math.min(low, v);
            } catch (IOException | NumberFormatException ignored) {
                // This phone does not say.
            }
        }
        int fast = 0;
        for (long v : speeds) if (v > low) fast++;
        return Math.max(2, Math.min(4, fast > 0 ? fast : all));
    }
}
