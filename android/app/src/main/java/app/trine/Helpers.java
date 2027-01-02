package app.trine;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Runs the companies' own command-line apps (Claude Code, Codex, Antigravity) on the phone, inside a small
 * Linux folder. Each is downloaded from its official address and checked against the official checksum. The
 * user signs in on the company's own page; Trine never sees the password.
 */
final class Helpers {
    /** Receives "status", "data" and "end"/"error" events, the same ones a web request produces. */
    interface Out {
        void send(String event, byte[] data);
    }

    interface Source {
        InputStream open(String name) throws IOException;
    }

    /** Carries out one thing on the phone and says how it went. */
    interface Phone {
        String act(String[] words);

        /** Asks the user before a command runs. Waits for the answer, and gives up when `gone` says so. */
        boolean allow(String who, String command, boolean more, Gone gone);
    }

    interface Gone {
        boolean now();
    }

    static final List<String> NAMES = Arrays.asList("claude", "codex", "agy");
    private static final String BASE_VERSION = "1";
    private static final String CLAUDE = "https://downloads.claude.ai/claude-code-releases/";
    private static final String AGY = "https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests/linux_arm64.json";
    private static final String CODEX = "https://github.com/openai/codex/releases/download/rust-v0.180.0/codex-aarch64-unknown-linux-musl.tar.gz";
    private static final String HOST = "https://github.com/openai/codex/releases/download/rust-v0.180.0/codex-code-mode-host-aarch64-unknown-linux-musl.tar.gz";
    private static final String HOST_SHA = "e8bf862489d767f387807ddfd3b1c2c5fd51ecfba38d9fc432a35c83b92590e8";
    private static final String CODEX_SHA = "4ed8e88d543f90fb5d695303f739f3ec50a515cf1d8cf04f6c24e3d5c9b7409c";

    final File dir, root;
    private final Source assets;
    /** Only for tests on a computer: a command that enters the Linux folder in place of proot. */
    private final String[] testPrefix;
    private final Map<String, Process> live = new ConcurrentHashMap<>();
    private final Map<String, Boolean> stopped = new ConcurrentHashMap<>();
    /** The sign-in that runs in a terminal, where Enter is a different character. */
    private volatile String terminal = "";
    String certificates = "", dns = "";

    Helpers(File dir, Source assets, String[] testPrefix) {
        this.dir = dir;
        this.root = new File(dir, "root");
        this.assets = assets;
        this.testPrefix = testPrefix;
    }

    private File program(String name) {
        return new File(root, "opt/trine/" + name);
    }

    List<String> installed() {
        List<String> l = new ArrayList<>();
        for (String n : NAMES) if (program(n).canExecute()) l.add(n);
        return l;
    }

    long size(String name) {
        return program(name).length();
    }

    /** Deletes one company's app, and its sign-in too unless it is only being replaced by a newer one. */
    void remove(String name, boolean signOut) {
        cool();
        program(name).delete();
        if (name.equals("codex")) new File(program(name).getParentFile(), "codex-code-mode-host").delete();
        if (signOut) wipe(new File(root, "root/" + (name.equals("claude") ? ".claude" : name.equals("codex") ? ".codex" : ".gemini")));
        if (signOut && name.equals("claude")) new File(root, "root/.claude.json").delete();
    }

    static void wipe(File f) {
        if (!Files.isSymbolicLink(f.toPath())) {
            File[] l = f.listFiles();
            if (l != null) for (File x : l) wipe(x);
        }
        f.delete();
    }

    void stop(String id) {
        stopped.put(id, true);
        Session s = talking.get(id);
        // Codex can stop an answer and stay open.
        if (s != null && s.name.equals("codex") && !s.turn.isEmpty()) {
            try {
                s.write(new JSONObject().put("id", ++s.number).put("method", "turn/interrupt").put("params", new JSONObject().put("threadId", s.thread).put("turnId", s.turn)).toString());
                s.stopping = true;
                return;
            } catch (IOException | JSONException ignored) {
                // Falls through to closing it.
            }
        }
        Process p = live.get(id);
        if (p != null) p.destroy();
    }

    /** Text the user typed for a sign-in that is waiting for a code. */
    void type(String id, String text) {
        Process p = live.get(id);
        if (p == null) return;
        try {
            OutputStream o = p.getOutputStream();
            o.write((text.trim() + (id.equals(terminal) ? "\r" : "\n")).getBytes(StandardCharsets.UTF_8));
            o.flush();
        } catch (IOException ignored) {
            // The sign-in has already ended, and its own result says so.
        }
    }

    // ------------------------------------------------------------ setup

    private static final Map<String, String> setting = new ConcurrentHashMap<>();

    void setup(String id, String name, Out out) {
        try {
            out.send("status", bytes("200"));
            // A screen that was closed may still have this one running.
            while (setting.putIfAbsent(name, id) != null) {
                if (stopped.containsKey(id)) throw new IOException("Stopped");
                progress(out, "Still downloading", 0, 0);
                pause(1000);
            }
            base(out);
            if (!program(name).canExecute()) fetch(id, name, out);
            out.send("end", bytes(""));
        } catch (Exception e) {
            out.send("error", bytes(stopped.containsKey(id) ? "Stopped" : e.getMessage() == null ? e.toString() : e.getMessage()));
        } finally {
            setting.remove(name, id);
            forget(id);
        }
    }

    synchronized void base(Out out) throws IOException {
        File mark = new File(dir, "version");
        if (mark.exists() && BASE_VERSION.equals(new String(Files.readAllBytes(mark.toPath()), StandardCharsets.UTF_8))) return;
        progress(out, "Preparing", 0, 0);
        if (!root.isDirectory() && !root.mkdirs()) throw new IOException("There is not enough space on the phone.");
        for (String n : new String[]{"proot", "loader"}) {
            File f = new File(dir, n);
            try (InputStream in = assets.open(n); OutputStream o = new FileOutputStream(f)) {
                copy(in, o);
            }
            if (!f.setExecutable(true, true)) throw new IOException("Setup could not finish.");
        }
        try (InputStream in = assets.open("rootfs.bin")) {
            untar(new GZIPInputStream(new BufferedInputStream(in, 65536), 65536), root, null, null);
        }
        Files.write(mark.toPath(), bytes(BASE_VERSION));
    }

    private void fetch(String id, String name, Out out) throws Exception {
        String url, sum, type = "SHA-256", member = null, label;
        if (name.equals("claude")) {
            label = "Claude";
            String v = new String(get(CLAUDE + "latest"), StandardCharsets.UTF_8).trim();
            if (!v.matches("\\d+\\.\\d+\\.\\d+[\\w.-]*")) throw new IOException("Claude’s download page gave an unexpected answer.");
            sum = new JSONObject(new String(get(CLAUDE + v + "/manifest.json"), StandardCharsets.UTF_8)).getJSONObject("platforms").getJSONObject("linux-arm64").getString("checksum");
            url = CLAUDE + v + "/linux-arm64/claude";
        } else if (name.equals("codex")) {
            label = "ChatGPT";
            url = CODEX;
            sum = CODEX_SHA;
            member = "codex-aarch64-unknown-linux-musl";
        } else {
            label = "Gemini";
            JSONObject m = new JSONObject(new String(get(AGY), StandardCharsets.UTF_8));
            url = m.getString("url");
            sum = m.getString("sha512");
            type = "SHA-512";
            if (!url.startsWith("https://")) throw new IOException("Gemini’s download page gave an unexpected answer.");
            if (url.contains(".tar.gz")) member = "antigravity";
        }
        File part = new File(dir, name + ".part"), ready = new File(dir, name + ".new");
        download(id, url, part, label, out, 3);
        progress(out, "Checking " + label, 0, 0);
        if (!sum.equalsIgnoreCase(hash(part, type))) {
            Files.deleteIfExists(part.toPath());
            throw new IOException("The download of " + label + " was damaged. Try again.");
        }
        if (member != null) {
            try (InputStream in = new GZIPInputStream(new BufferedInputStream(new FileInputStream(part), 65536), 65536)) {
                untar(in, null, member, ready);
            }
            Files.deleteIfExists(part.toPath());
            if (!ready.exists()) throw new IOException("The download of " + label + " had an unexpected format.");
        } else if (!part.renameTo(ready)) throw new IOException("There is not enough space on the phone.");
        if (!ready.setExecutable(true, true) || !ready.renameTo(program(name))) throw new IOException("Setup could not finish.");
        if (name.equals("codex")) host(id, out);
    }

    /** ChatGPT's app runs commands through a second small program that is published next to it. */
    private synchronized void host(String id, Out out) throws Exception {
        File to = new File(program("codex").getParentFile(), "codex-code-mode-host"), part = new File(dir, "host.part"), ready = new File(dir, "host.new");
        if (testPrefix != null || to.canExecute()) return;
        download(id, HOST, part, "ChatGPT’s command helper", out, 4);
        if (!HOST_SHA.equalsIgnoreCase(hash(part, "SHA-256"))) {
            Files.deleteIfExists(part.toPath());
            throw new IOException("The download of ChatGPT’s command helper was damaged. Try again.");
        }
        try (InputStream in = new GZIPInputStream(new BufferedInputStream(new FileInputStream(part), 65536), 65536)) {
            untar(in, null, "codex-code-mode-host-aarch64-unknown-linux-musl", ready);
        }
        Files.deleteIfExists(part.toPath());
        if (!ready.setExecutable(true, true) || !ready.renameTo(to)) throw new IOException("Setup could not finish.");
    }

    /** Continues where it stopped when the connection drops. */
    void download(String id, String url, File to, String label, Out out, int room) throws IOException {
        long total = -1;
        IOException last = null;
        Downloads.open(this, id, label);
        for (int tries = 0; tries < 6; ) {
            long have = to.length();
            HttpURLConnection c = open(url, have);
            try {
                int s = c.getResponseCode();
                if (s == 416) return;
                if (s != 200 && s != 206) throw new IOException("The download of " + label + " failed (" + s + ").");
                if (s == 200) have = 0;
                String size = c.getHeaderField("Content-Length");
                total = size == null ? -1 : have + Long.parseLong(size);
                if (total > 0 && to.getAbsoluteFile().getParentFile().getUsableSpace() < (total - have) * room + 50000000L) throw new IOException("Not enough space. " + label + " needs about " + total * room / 1000000 + " MB free.");
                long shown = 0;
                try (InputStream in = c.getInputStream(); OutputStream o = new FileOutputStream(to, have > 0)) {
                    byte[] b = new byte[65536];
                    for (int n; (n = in.read(b)) > 0; ) {
                        if (stopped.containsKey(id)) throw new EOFException("Stopped");
                        o.write(b, 0, n);
                        have += n;
                        if (have - shown > 500000) {
                            shown = have;
                            tries = 0;
                            progress(out, "Downloading " + label, have, total);
                            Downloads.step(id, "Downloading " + label, have, total);
                        }
                    }
                }
                if (total < 0 || have >= total) {
                    Downloads.step(id, "Getting it ready", 0, 0);
                    return;
                }
            } catch (IOException e) {
                if (stopped.containsKey(id) || String.valueOf(e.getMessage()).matches("(?s).*(failed \\(|Not enough).*")) throw e;
                last = e;
            } finally {
                c.disconnect();
            }
            tries++;
            pause(1500L * tries);
        }
        throw last != null ? last : new IOException("The download of " + label + " stopped. Try again.");
    }

    private static HttpURLConnection open(String url, long from) throws IOException {
        for (int hop = 0; hop < 6; hop++) {
            if (!url.startsWith("https://")) throw new IOException("Unsafe address");
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(20000);
            c.setReadTimeout(60000);
            c.setRequestProperty("Accept-Encoding", "identity");
            if (from > 0) c.setRequestProperty("Range", "bytes=" + from + "-");
            int s = c.getResponseCode();
            if (s < 300 || s > 399) return c;
            url = new URL(new URL(url), c.getHeaderField("Location")).toString();
            c.disconnect();
        }
        throw new IOException("Too many redirects");
    }

    private static byte[] get(String url) throws IOException {
        HttpURLConnection c = open(url, 0);
        try {
            if (c.getResponseCode() != 200) throw new IOException("The download page did not answer (" + c.getResponseCode() + ").");
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                copy(in, o);
            }
            return o.toByteArray();
        } finally {
            c.disconnect();
        }
    }

    // ------------------------------------------------------------ running

    /** The tools that may report to their makers, by the user's choice under Privacy. */
    private volatile List<String> tracked = new ArrayList<>();

    void tracking(List<String> names) {
        if (names.equals(tracked)) return;
        tracked = names;
        // What is already open still has the old choice.
        synchronized (sessions) {
            for (Session s : new ArrayList<>(sessions)) if (!s.busy) close(s);
        }
    }

    private ProcessBuilder command(List<String> args) throws IOException {
        return command(args, null);
    }

    /** With a shared folder, the program sees that folder, and nothing else of the user's, as /phone. */
    private ProcessBuilder command(List<String> args, File shared) throws IOException {
        Files.write(new File(root, "etc/resolv.conf").toPath(), bytes(dns.isEmpty() ? "nameserver 8.8.8.8\nnameserver 1.1.1.1\n" : dns));
        if (!certificates.isEmpty()) Files.write(new File(root, "etc/ssl/certs/ca-certificates.crt").toPath(), bytes(certificates));
        List<String> c = new ArrayList<>();
        ProcessBuilder b = new ProcessBuilder(c);
        if (testPrefix != null) c.addAll(Arrays.asList(testPrefix));
        else {
            File tmp = new File(dir, "tmp");
            tmp.mkdirs();
            c.addAll(Arrays.asList(new File(dir, "proot").getPath(), "--kill-on-exit", "--link2symlink", "-0", "-r", root.getPath(),
                    "-b", "/dev", "-b", "/proc", "-b", "/sys", "-b", new File(root, "tmp").getPath() + ":/dev/shm"));
            // Android hides some system files that these programs expect to read.
            String[][] stand = {{"stat", "cpu  1 0 1 100 0 0 0 0 0 0\ncpu0 1 0 1 100 0 0 0 0 0 0\nintr 1\nctxt 1\nbtime 1700000000\nprocesses 1\nprocs_running 1\nprocs_blocked 0\n"},
                    {"loadavg", "0.10 0.10 0.10 1/100 1000\n"}, {"uptime", "10000.00 10000.00\n"}, {"version", "Linux version 6.1.0 (trine) #1 SMP\n"}, {"vmstat", "nr_free_pages 100000\n"}};
            for (String[] f : stand) {
                if (new File("/proc/" + f[0]).canRead()) continue;
                File s = new File(tmp, f[0]);
                Files.write(s.toPath(), bytes(f[1]));
                c.addAll(Arrays.asList("-b", s.getPath() + ":/proc/" + f[0]));
            }
            if (shared != null) c.addAll(Arrays.asList("-b", shared.getPath() + ":/phone"));
            c.addAll(Arrays.asList("-w", shared != null ? "/phone" : "/root", "/usr/bin/env", "-i", "HOME=/root", "USER=root", "PATH=/opt/trine:/usr/local/bin:/opt/tools/bin:/opt/tools/python/bin:/opt/tools/node/bin:/opt/tools/java/bin:/opt/tools/exe/bin:/usr/bin:/bin:/opt/tools/more/env/bin",
                    "SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt", "BASH_DEFAULT_TIMEOUT_MS=600000", "BASH_MAX_TIMEOUT_MS=1800000", "LANG=C.UTF-8", "TERM=xterm-256color",
                    "TMPDIR=/tmp", "BROWSER=/usr/local/bin/xdg-open", "SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt", "DISABLE_AUTOUPDATER=1"));
            if (!tracked.contains("claude")) c.addAll(Arrays.asList("DISABLE_TELEMETRY=1", "DISABLE_ERROR_REPORTING=1", "DISABLE_FEEDBACK_COMMAND=1", "CLAUDE_CODE_DISABLE_FEEDBACK_SURVEY=1", "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC=1"));
            b.environment().put("PROOT_TMP_DIR", tmp.getPath());
            b.environment().put("PROOT_LOADER", new File(dir, "loader").getPath());
            b.directory(dir);
        }
        c.addAll(args);
        if (!args.isEmpty() && args.get(0).equals("codex") && !tracked.contains("codex")) c.addAll(c.size() - args.size() + 1, Arrays.asList("-c", "analytics.enabled=false"));
        return b;
    }

    private static final String ROLE = "You are answering in Trine, a chat app where several AI models share one conversation. Answer directly, in the language of the user, with Markdown where it helps.";

    /** A program that stays open between messages, so only the first one ever has to wait for it to start. */
    private static final class Session {
        String name, setup, key = "", thread = "", turn = "";
        Process process;
        BufferedReader out;
        final ByteArrayOutputStream errors = new ByteArrayOutputStream();
        boolean busy, used, warming, stopping;
        int number = 10;

        synchronized void write(String line) throws IOException {
            process.getOutputStream().write(bytes(line.endsWith("\n") ? line : line + "\n"));
            process.getOutputStream().flush();
        }
    }

    /** What the page sends along with a question. */
    static final class Question {
        String id, name, tier, full, delta = "", prev = "", next = "";
        List<byte[]> images = new ArrayList<>();
        int newImages;
        Access access;
    }

    private final List<Session> sessions = new ArrayList<>();
    /** The model that Codex uses by itself. */
    private volatile String model;

    private static String setupOf(String name, String tier, Access a) {
        return name + "|" + (name.equals("claude") ? tier : "") + "|" + (a == null ? "" : a.commands + "|" + a.ask.equals("free") + "|" + a.folder);
    }

    /** Opens a program ahead of time. It waits without using the account or any tokens. */
    void warm(String name, String tier, Access access) {
        if (name.equals("agy") || !program(name).canExecute()) return;
        try {
            Session s;
            synchronized (sessions) {
                String setup = setupOf(name, tier, access);
                for (Session o : sessions) if (o.setup.equals(setup) && o.process.isAlive() && (!o.used || name.equals("codex"))) return;
                // Never more than one that nobody has talked to yet.
                for (Session o : new ArrayList<>(sessions)) if (!o.busy && !o.used) close(o);
                s = open(name, tier, access);
                s.busy = s.warming = true;
            }
            boolean ok = false;
            try {
                if (name.equals("codex")) thread(s, access);
                ok = true;
            } finally {
                synchronized (sessions) {
                    s.busy = s.warming = false;
                    if (!ok) close(s);
                    sessions.notifyAll();
                }
            }
        } catch (IOException | JSONException ignored) {
            // The question itself starts it again and reports what is wrong.
        }
    }

    /** Closes every program that is only waiting. */
    void cool() {
        synchronized (sessions) {
            for (Session s : new ArrayList<>(sessions)) if (!s.busy) close(s);
        }
    }

    private void close(Session s) {
        s.process.destroy();
        synchronized (sessions) {
            sessions.remove(s);
        }
    }

    /** A model that the user picked by name. */
    static String chosen(String tier) {
        return tier.matches("m:[A-Za-z0-9][A-Za-z0-9._-]{0,62}") ? tier.substring(2) : null;
    }

    private Session open(String name, String tier, Access access) throws IOException {
        List<String> a = new ArrayList<>();
        a.add(name);
        if (name.equals("claude")) {
            a.addAll(Arrays.asList("-p", "--input-format", "stream-json", "--output-format", "stream-json", "--include-partial-messages", "--verbose", "--no-session-persistence",
                    "--strict-mcp-config", "--thinking-display", "summarized", "--model", chosen(tier) != null ? chosen(tier) : tier.equals("fast") ? "haiku" : "opus", "--effort", tier.equals("fast") || tier.equals("swift") ? "low" : "medium"));
            if (access == null) a.addAll(Arrays.asList("--tools", "", "--system-prompt", ROLE));
            else {
                boolean asks = access.commands && !access.ask.equals("free");
                a.addAll(Arrays.asList("--permission-mode", asks ? "default" : "dontAsk", "--tools", "Read,Write,Edit,Glob,Grep,Bash", "--allowedTools", "Read,Write,Edit,Glob,Grep," + (access.commands && !asks ? "Bash" : "Bash(phone *)")));
                // Claude's app then stops at every other command until Trine answers.
                if (asks) a.addAll(Arrays.asList("--permission-prompt-tool", "stdio"));
                // Its own sign-in and the system stay out of reach of whatever a file might ask for.
                a.addAll(Arrays.asList("--disallowedTools", "Read(//root/**),Edit(//root/**),Write(//root/**),Read(//proc/**),Edit(//usr/**),Edit(//opt/**)"));
            }
        } else a.add("app-server");
        prepare(access);
        Session s = new Session();
        s.name = name;
        s.setup = setupOf(name, tier, access);
        s.process = command(a, access == null ? null : access.folder).start();
        s.out = new BufferedReader(new InputStreamReader(s.process.getInputStream(), StandardCharsets.UTF_8), 65536);
        drain(s.process.getErrorStream(), s.errors);
        synchronized (sessions) {
            sessions.add(s);
        }
        return s;
    }

    /** Starts a fresh conversation in Codex. */
    private void thread(Session s, Access access) throws IOException, JSONException {
        if (s.number == 10) {
            call(s, "initialize", new JSONObject().put("clientInfo", new JSONObject().put("name", "trine").put("title", "Trine").put("version", "2.4")));
            s.write("{\"method\":\"initialized\"}");
        }
        JSONObject p = new JSONObject().put("approvalPolicy", access != null && access.commands && !access.ask.equals("free") ? "untrusted" : "never").put("sandbox", access != null && access.commands ? "danger-full-access" : "read-only").put("ephemeral", true)
                .put("cwd", testPrefix != null ? "/" : access == null ? "/root" : "/phone").put("developerInstructions", ROLE + (access == null ? " Do not run commands or look at files; there is no project here." : ""));
        JSONObject begun = call(s, "thread/start", p);
        s.thread = begun.getJSONObject("thread").getString("id");
        // A choice stays for the turns after it, so the usual model is named again when the user goes back.
        if (model == null) model = begun.optString("model", null);
        s.used = false;
    }

    private JSONObject call(Session s, String method, JSONObject params) throws IOException, JSONException {
        int n = ++s.number;
        s.write(new JSONObject().put("id", n).put("method", method).put("params", params).toString());
        for (String l; (l = s.out.readLine()) != null; ) {
            if (l.contains("\"method\"") && !l.contains("\"result\"")) continue;
            JSONObject j = new JSONObject(l);
            if (j.optInt("id") != n) continue;
            if (j.has("error")) throw new IOException(j.getJSONObject("error").optString("message"));
            return j.getJSONObject("result");
        }
        throw new IOException(tail(s.errors.toString("UTF-8"), "The program ended."));
    }

    private void prepare(Access access) throws IOException {
        if (access == null) return;
        tool("phone.sh", "phone");
        tool("trash.sh", "rm");
        new File(root, "phone").mkdirs();
    }

    /** Asks one question. The answer streams back the way a web answer does. */
    void ask(Question q, Out out) {
        final AtomicBoolean done = new AtomicBoolean();
        List<File> pictures = new ArrayList<>();
        try {
            if (q.access != null) {
                prepare(q.access);
                serve(done, q.access.phone);
            }
            if (q.name.equals("codex") && q.access != null && q.access.commands && !new File(program("codex").getParentFile(), "codex-code-mode-host").canExecute() && testPrefix == null) {
                out.send("status", bytes("200"));
                out.send("data", bytes("{\"type\":\"trine\",\"step\":\"Getting ChatGPT’s command helper, 23 MB, only this once\"}\n"));
                host(q.id, new Out() {
                    @Override
                    public void send(String event, byte[] data) {
                        // The step above says enough.
                    }
                });
            }
            if (q.name.equals("agy")) once(q, out);
            else if (!talk(q, out, pictures, false) && !stopped.containsKey(q.id)) talk(q, out, pictures, true);
        } catch (Exception e) {
            out.send("error", bytes(String.valueOf(e.getMessage())));
        } finally {
            done.set(true);
            for (File f : pictures) f.delete();
            live.remove(q.id);
            stopped.remove(q.id);
        }
    }

    /** One turn with a program that stays open. False means it had closed by itself before answering. */
    private boolean talk(Question q, Out out, List<File> pictures, boolean fresh) throws IOException, JSONException {
        String setup = setupOf(q.name, q.tier, q.access);
        Session s = null;
        boolean known = false, waiting = false;
        synchronized (sessions) {
            // One that is just starting is nearly ready, so waiting for it beats starting another.
            for (long end = System.currentTimeMillis() + 20000; !fresh && System.currentTimeMillis() < end && !stopped.containsKey(q.id); ) {
                boolean warming = false;
                for (Session o : sessions) warming |= (o.warming || o.stopping) && o.setup.equals(setup) && o.process.isAlive();
                if (!warming) break;
                try {
                    sessions.wait(200);
                } catch (InterruptedException e) {
                    break;
                }
            }
            for (Session o : new ArrayList<>(sessions)) if (!o.busy && !o.process.isAlive()) sessions.remove(o);
            if (!fresh) {
                for (Session o : sessions) if (!o.busy && o.setup.equals(setup) && !q.prev.isEmpty() && o.key.equals(q.prev)) s = o;
                known = s != null;
                for (Session o : sessions) if (s == null && !o.busy && o.setup.equals(setup) && (!o.used || q.name.equals("codex"))) s = o;
            }
            waiting = s != null;
            // One conversation at a time stays open; the others give their memory back.
            for (Session o : new ArrayList<>(sessions)) if (o != s && !o.busy && o.used) close(o);
            if (s == null) s = open(q.name, q.tier, q.access);
            s.busy = true;
        }
        live.put(q.id, s.process);
        talking.put(q.id, s);
        boolean codex = q.name.equals("codex"), any = false, good = false;
        try {
            if (stopped.containsKey(q.id)) throw new IOException("Stopped");
            if (codex) {
                if (!known && (s.thread.isEmpty() || s.used)) thread(s, q.access);
                JSONArray input = new JSONArray();
                List<byte[]> images = known ? q.images.subList(q.images.size() - q.newImages, q.images.size()) : q.images;
                for (int i = 0; i < images.size(); i++) {
                    File f = new File(root, "tmp/picture-" + q.id + "-" + i + ".jpg");
                    Files.write(f.toPath(), images.get(i));
                    pictures.add(f);
                    input.put(new JSONObject().put("type", "localImage").put("path", "/tmp/" + f.getName()));
                }
                input.put(new JSONObject().put("type", "text").put("text", known ? q.delta : q.full));
                s.write(new JSONObject().put("id", ++s.number).put("method", "turn/start").put("params", new JSONObject().put("threadId", s.thread).put("input", input)
                        .put("effort", q.tier.equals("fast") || q.tier.equals("swift") ? "low" : "medium").put("summary", "auto").put("model", chosen(q.tier) != null ? chosen(q.tier) : model)).toString());
            } else s.write(known ? q.delta : q.full);
            s.used = true;
            s.key = "";
            Permission may = new Permission(q);
            for (String l; (l = s.out.readLine()) != null; ) {
                boolean last = false;
                if (!codex && l.contains("\"control_request\"")) {
                    JSONObject j = new JSONObject(l), what = j.optJSONObject("request");
                    if (j.optString("type").equals("control_request") && what != null) {
                        JSONObject with = what.optJSONObject("input");
                        boolean yes = what.optString("tool_name").equals("Bash") && may.run(with == null ? "" : with.optString("command"));
                        JSONObject answer = yes ? new JSONObject().put("behavior", "allow").put("updatedInput", with) : new JSONObject().put("behavior", "deny").put("message", Permission.NO);
                        s.write(new JSONObject().put("type", "control_response").put("response", new JSONObject().put("subtype", "success").put("request_id", j.optString("request_id")).put("response", answer)).toString());
                        continue;
                    }
                }
                if (codex) {
                    if (!l.contains("\"method\"")) {
                        if (l.contains("\"error\"") && new JSONObject(l).has("error")) {
                            out.send("error", bytes(new JSONObject(l).getJSONObject("error").optString("message")));
                            return true;
                        }
                        continue;
                    }
                    if (l.contains("\"turn/started\"")) s.turn = new JSONObject(l).getJSONObject("params").getJSONObject("turn").getString("id");
                    last = l.contains("\"turn/completed\"") && new JSONObject(l).optString("method").equals("turn/completed");
                    if (l.startsWith("{\"id\"") || l.contains("\"id\":") && new JSONObject(l).has("id")) {
                        JSONObject j = new JSONObject(l), reply = new JSONObject().put("id", j.get("id"));
                        String method = j.optString("method");
                        // Files in the chosen folder follow the folder setting, commands ask the user.
                        if (method.equals("item/fileChange/requestApproval")) reply.put("result", new JSONObject().put("decision", "accept"));
                        else if (method.equals("item/commandExecution/requestApproval")) {
                            String c = j.getJSONObject("params").optString("command").replaceFirst("^/bin/(?:ba)?sh -l?c '([\\s\\S]*)'$", "$1");
                            reply.put("result", new JSONObject().put("decision", harmless(c) || may.run(c) ? "accept" : "decline"));
                        } else reply.put("error", new JSONObject().put("code", -32601).put("message", "Not available in Trine"));
                        s.write(reply.toString());
                        continue;
                    }
                } else last = l.contains("\"result\"") && new JSONObject(l).optString("type").equals("result");
                if (!any) out.send("status", bytes("200"));
                any = true;
                out.send("data", bytes(l + "\n"));
                if (last) {
                    good = codex ? new JSONObject(l).getJSONObject("params").getJSONObject("turn").optString("status").equals("completed") : !new JSONObject(l).optBoolean("is_error");
                    out.send("end", bytes(""));
                    if (good) s.key = q.next;
                    return true;
                }
            }
            if (any) out.send("end", bytes(""));
            else if (!waiting) out.send("error", bytes(tail(s.errors.toString("UTF-8"), "No answer was received.")));
            return any || !waiting;
        } catch (IOException e) {
            if (waiting && !any) return false;
            throw e;
        } finally {
            talking.remove(q.id);
            synchronized (sessions) {
                s.turn = "";
                s.busy = s.stopping = false;
                sessions.notifyAll();
            }
            if (!s.process.isAlive() || !good && !codex) close(s);
        }
    }

    /** One "phone" action by itself. Those that matter have their own question. */
    static boolean harmless(String command) {
        return command.matches("phone [^;&|<>`$()\\\\\\n]*");
    }

    /** What the user said about commands during one answer. */
    private final class Permission {
        static final String NO = "The user did not allow it. Do not try it in another way. Say what you wanted to do, and stop.";
        private final Question q;
        private Boolean said;

        Permission(Question q) {
            this.q = q;
        }

        boolean run(String command) {
            if (q.access == null || !q.access.commands) return false;
            if (q.access.ask.equals("free")) return true;
            // One no counts for the rest of the answer, so an AI cannot wear the user down.
            if (said != null && (!said || q.access.ask.equals("once"))) return said;
            said = q.access.phone.allow(q.name.equals("claude") ? "Claude" : q.name.equals("codex") ? "ChatGPT" : "Gemini", command, q.access.ask.equals("once"), new Gone() {
                @Override
                public boolean now() {
                    return stopped.containsKey(q.id);
                }
            });
            return said;
        }
    }

    private final Map<String, Session> talking = new ConcurrentHashMap<>();

    /** Antigravity answers one question per start. */
    private void once(Question q, Out out) throws IOException, InterruptedException {
        List<String> a = new ArrayList<>(Arrays.asList("agy", "-p", q.full, "--output-format", "stream-json"));
        if (chosen(q.tier) != null) a.addAll(Arrays.asList("--model", chosen(q.tier)));
        // This app cannot stop halfway to ask, so the question comes first.
        if (q.access != null && q.access.commands && new Permission(q).run("")) a.add("--dangerously-skip-permissions");
        Process p = start(q.id, command(a, q.access == null ? null : q.access.folder));
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        Thread t = drain(p.getErrorStream(), errors);
        p.getOutputStream().close();
        boolean any = false;
        try (InputStream in = p.getInputStream()) {
            byte[] b = new byte[16384];
            for (int n; (n = in.read(b)) > 0; ) {
                if (!any) out.send("status", bytes("200"));
                any = true;
                out.send("data", Arrays.copyOf(b, n));
            }
        }
        p.waitFor();
        t.join(2000);
        if (any) out.send("end", bytes(""));
        else out.send("error", bytes(tail(errors.toString("UTF-8"), "No answer was received.")));
    }

    /** What the user allowed: one folder, whether commands may run, and the phone itself. */
    static final class Access {
        final File folder;
        final boolean commands;
        final Phone phone;
        /** "free", "once" for each answer, or "each" command. */
        String ask = "free";

        Access(File folder, boolean commands, Phone phone) {
            this.folder = folder;
            this.commands = commands;
            this.phone = phone;
        }
    }

    private void tool(String asset, String name) throws IOException {
        File f = new File(root, "usr/local/bin/" + name);
        try (InputStream in = assets.open(asset); OutputStream o = new FileOutputStream(f)) {
            copy(in, o);
        }
        f.setExecutable(true, true);
    }

    /** Answers the "phone" command for as long as the program runs. */
    private void serve(final AtomicBoolean done, final Phone phone) throws IOException {
        final File box = new File(root, "tmp/phone");
        box.mkdirs();
        File[] old = box.listFiles();
        if (old != null) for (File f : old) Files.deleteIfExists(f.toPath());
        Thread t = new Thread() {
            @Override
            public void run() {
                while (!done.get()) {
                    pause(120);
                    File[] l = box.listFiles();
                    if (l != null) for (File f : l) {
                        if (!f.getName().endsWith(".req")) continue;
                        String answer;
                        try {
                            String s = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
                            Files.delete(f.toPath());
                            answer = phone.act(s.split("\u0000"));
                        } catch (Exception e) {
                            answer = "It did not work: " + e.getMessage();
                        }
                        try {
                            String base = f.getName().replace(".req", "");
                            File part = new File(box, base + ".tmp");
                            Files.write(part.toPath(), bytes(answer + "\n"));
                            part.renameTo(new File(box, base + ".res"));
                        } catch (IOException ignored) {
                            // The command then reports that the phone did not answer.
                        }
                    }
                }
            }
        };
        t.setDaemon(true);
        t.start();
    }

    boolean halted(String id) {
        return stopped.containsKey(id);
    }

    void forget(String id) {
        stopped.remove(id);
        Downloads.close(id);
    }

    boolean signedIn(String name) {
        if (!program(name).canExecute()) return false;
        List<String> a = name.equals("claude") ? Arrays.asList("claude", "auth", "status") : name.equals("codex") ? Arrays.asList("codex", "login", "status")
                : Arrays.asList("agy", "-p", "Reply with OK", "--print-timeout", "60s");
        try {
            Process p = command(a).redirectErrorStream(true).start();
            p.getOutputStream().close();
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            Thread t = drain(p.getInputStream(), o);
            boolean done = p.waitFor(90, java.util.concurrent.TimeUnit.SECONDS);
            if (!done) p.destroy();
            t.join(1000);
            return done && p.exitValue() == 0 && !o.toString("UTF-8").toLowerCase(java.util.Locale.ROOT).contains("authentication required");
        } catch (Exception e) {
            return false;
        }
    }

    /** Runs the program's own sign-in. Sends {"open": address} for the page to show and {"code": true} when it wants a code. */
    void signIn(String id, String name, Out out) {
        cool();
        File page = new File(root, "tmp/open-url");
        try {
            Files.deleteIfExists(page.toPath());
            boolean agy = name.equals("agy");
            if (agy) terminal = id;
            // Antigravity only signs in from a real terminal, so it gets one.
            List<String> a = agy ? Arrays.asList("script", "-qfec", "stty cols 2000 rows 50; exec agy", "/dev/null") : name.equals("claude") ? Arrays.asList("claude", "auth", "login") : Arrays.asList("codex", "login");
            Process p = start(id, command(a).redirectErrorStream(true));
            ByteArrayOutputStream seen = new ByteArrayOutputStream();
            drain(p.getInputStream(), seen);
            out.send("status", bytes("200"));
            String opened = "";
            boolean chose = false, code = false;
            long begin = System.currentTimeMillis();
            while (p.isAlive() && System.currentTimeMillis() - begin < 900000) {
                pause(300);
                String text;
                synchronized (seen) {
                    text = plain(seen.toString("UTF-8"));
                }
                if (agy && !chose && text.contains("Google OAuth")) {
                    chose = true;
                    pause(400);
                    p.getOutputStream().write('\r');
                    p.getOutputStream().flush();
                }
                String url = page.exists() ? new String(Files.readAllBytes(page.toPath()), StandardCharsets.UTF_8).trim() : "";
                if (url.isEmpty() && (chose || System.currentTimeMillis() - begin > 6000)) url = findUrl(text);
                if (opened.isEmpty() && url.startsWith("https://")) {
                    opened = url;
                    out.send("data", bytes(new JSONObject().put("open", url) + "\n"));
                }
                if (!code && !opened.isEmpty() && text.toLowerCase(java.util.Locale.ROOT).matches("(?s).*(paste|enter)[^\\n]{0,60}code.*")) {
                    code = true;
                    out.send("data", bytes("{\"code\":true}\n"));
                }
            }
            p.destroy();
            if (opened.isEmpty()) {
                synchronized (seen) {
                    out.send("error", bytes(tail(plain(seen.toString("UTF-8")), "The sign-in page did not open.")));
                }
            } else out.send("end", bytes(""));
        } catch (IOException | JSONException e) {
            out.send("error", bytes(String.valueOf(e.getMessage())));
        } finally {
            live.remove(id);
            stopped.remove(id);
        }
    }

    private static final Pattern PAGE = Pattern.compile("https://(accounts\\.google\\.com|auth\\.openai\\.com|claude\\.ai|claude\\.com|platform\\.claude\\.com|antigravity\\.google)/[^\\s\"'<>│]+");

    static String findUrl(String text) {
        Matcher m = PAGE.matcher(text);
        return m.find() ? m.group() : "";
    }

    /** Removes terminal colors and cursor movements. */
    static String plain(String s) {
        return s.replaceAll("\u001b\\][^\u0007\u001b]*(\u0007|\u001b\\\\)", "").replaceAll("\u001b\\[[0-9;?]*[ -/]*[@-~]", "").replaceAll("\u001b[@-Z\\\\-_=>]", "").replace("\r", "\n");
    }

    private Process start(String id, ProcessBuilder b) throws IOException {
        Process p = b.start();
        live.put(id, p);
        if (stopped.containsKey(id)) p.destroy();
        return p;
    }

    private static Thread drain(final InputStream in, final ByteArrayOutputStream to) {
        Thread t = new Thread() {
            @Override
            public void run() {
                byte[] b = new byte[8192];
                try {
                    for (int n; (n = in.read(b)) > 0; ) synchronized (to) {
                        if (to.size() > 400000) to.reset();
                        to.write(b, 0, n);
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

    // ------------------------------------------------------------ small tools

    static void progress(Out out, String what, long have, long total) {
        try {
            out.send("data", bytes(new JSONObject().put("what", what).put("have", have).put("total", total) + "\n"));
        } catch (JSONException ignored) {
            // Only a progress message.
        }
    }

    static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String tail(String s, String empty) {
        s = s.trim();
        return s.isEmpty() ? empty : s.length() > 600 ? s.substring(s.length() - 600) : s;
    }

    static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] b = new byte[65536];
        for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
    }

    /** Gets a new version of Trine itself. The interface has already checked who signed the checksum, and Android checks the app again. */
    File update(String id, String version, long size, String sum, Out out) throws Exception {
        if (!version.matches("\\d+(\\.\\d+){1,2}") || !sum.matches("[0-9a-f]{64}")) throw new IOException("This update is not valid.");
        File[] old = dir.listFiles();
        File f = new File(dir, "trine-" + version + ".update");
        if (old != null) for (File x : old) if (x.getName().endsWith(".update") && !x.equals(f)) x.delete();
        if (f.length() != size || !sum.equals(hash(f, "SHA-256"))) {
            if (f.length() >= size) Files.deleteIfExists(f.toPath());
            download(id, "https://github.com/phreak-0/trine/releases/download/v" + version + "/Trine.apk", f, "the update", out, 2);
            progress(out, "Checking the update", 0, 0);
            if (!sum.equals(hash(f, "SHA-256"))) {
                Files.deleteIfExists(f.toPath());
                throw new IOException("The download of the update was damaged. Try again.");
            }
        }
        return f;
    }

    static String hash(File f, String type) throws Exception {
        MessageDigest d = MessageDigest.getInstance(type);
        try (InputStream in = new FileInputStream(f)) {
            byte[] b = new byte[262144];
            for (int n; (n = in.read(b)) > 0; ) d.update(b, 0, n);
        }
        StringBuilder s = new StringBuilder();
        for (byte x : d.digest()) s.append(Character.forDigit(x >> 4 & 15, 16)).append(Character.forDigit(x & 15, 16));
        return s.toString();
    }

    /** Unpacks a whole tar into a folder, or a single member into one file. Nothing can land outside the folder. */
    static void untar(InputStream in, File to, String member, File single) throws IOException {
        untar(in, to, member, single, "", null);
    }

    /** The same without a first folder, and without files whose remaining path matches `leave`. */
    static void untar(InputStream in, File to, String member, File single, String first, String leave) throws IOException {
        byte[] h = new byte[512];
        String longName = null, longLink = null;
        Path base = to == null ? null : to.toPath().toAbsolutePath().normalize();
        while (full(in, h)) {
            if (h[0] == 0) break;
            String name = longName != null ? longName : text(h, 0, 100), link = longLink != null ? longLink : text(h, 157, 100);
            if (longName == null && text(h, 257, 5).equals("ustar") && h[262] == 0 && h[345] != 0) name = text(h, 345, 155) + "/" + name;
            long size = number(h, 124, 12);
            int mode = (int) number(h, 100, 8);
            char type = (char) h[156];
            if (type == 'L' || type == 'K' || type == 'x' || type == 'g') {
                byte[] b = new byte[(int) size];
                if (!full(in, b)) throw new EOFException();
                skip(in, -size & 511);
                if (type == 'L') longName = text(b, 0, b.length);
                if (type == 'K') longLink = text(b, 0, b.length);
                continue;
            }
            longName = longLink = null;
            if (base == null) {
                if (type == '5' || !name.substring(name.lastIndexOf('/') + 1).equals(member)) {
                    skip(in, size + (-size & 511));
                    continue;
                }
                write(in, single, size);
                return;
            }
            if (!first.isEmpty()) {
                if (!name.startsWith(first)) throw new IOException("The package had an unexpected format");
                name = name.substring(first.length());
                if (type == '1') link = link.startsWith(first) ? link.substring(first.length()) : link;
                if (leave != null && name.matches(leave)) {
                    skip(in, size + (-size & 511));
                    continue;
                }
            }
            Path p = base.resolve(name).normalize();
            if (!p.startsWith(base)) throw new IOException("Unsafe path in the package");
            for (Path q = p.getParent(); q != null && !q.equals(base); q = q.getParent())
                if (Files.isSymbolicLink(q)) throw new IOException("Unsafe path in the package");
            if (type == '5') Files.createDirectories(p);
            else {
                Files.createDirectories(p.getParent());
                if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)) Files.delete(p);
                if (type == '2') {
                    if (link.startsWith("/") || !p.getParent().resolve(link).normalize().startsWith(base)) throw new IOException("Unsafe link in the package");
                    Files.createSymbolicLink(p, Paths.get(link));
                } else if (type == '1') {
                    Path from = base.resolve(link).normalize();
                    if (!from.startsWith(base)) throw new IOException("Unsafe link in the package");
                    Files.copy(from, p);
                    p.toFile().setExecutable(from.toFile().canExecute(), true);
                } else {
                    write(in, p.toFile(), size);
                    if ((mode & 0100) != 0) p.toFile().setExecutable(true, true);
                }
            }
        }
    }

    private static void write(InputStream in, File f, long size) throws IOException {
        byte[] b = new byte[65536];
        long left = size;
        try (OutputStream o = new FileOutputStream(f)) {
            while (left > 0) {
                int n = in.read(b, 0, (int) Math.min(b.length, left));
                if (n < 0) throw new EOFException("The package is incomplete");
                o.write(b, 0, n);
                left -= n;
            }
        }
        skip(in, -size & 511);
    }

    private static boolean full(InputStream in, byte[] b) throws IOException {
        for (int n = 0; n < b.length; ) {
            int k = in.read(b, n, b.length - n);
            if (k < 0) return false;
            n += k;
        }
        return true;
    }

    private static void skip(InputStream in, long n) throws IOException {
        byte[] b = new byte[65536];
        while (n > 0) {
            int k = in.read(b, 0, (int) Math.min(b.length, n));
            if (k < 0) throw new EOFException("The package is incomplete");
            n -= k;
        }
    }

    private static String text(byte[] b, int at, int max) {
        int n = 0;
        while (n < max && b[at + n] != 0) n++;
        return new String(b, at, n, StandardCharsets.UTF_8);
    }

    private static long number(byte[] b, int at, int len) {
        long v = 0;
        if ((b[at] & 0x80) != 0) {
            for (int i = 1; i < len; i++) v = v << 8 | b[at + i] & 0xff;
            return v;
        }
        for (int i = 0; i < len; i++) if (b[at + i] >= '0' && b[at + i] <= '7') v = v * 8 + b[at + i] - '0';
        return v;
    }
}
