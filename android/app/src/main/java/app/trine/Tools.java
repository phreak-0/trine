package app.trine;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Programs that the AI may use for bigger jobs. Each comes from its makers' page on GitHub and is checked before use. */
final class Tools {
    static final String WIRE = "adb";
    private static final String GITHUB = "https://github.com/";

    private static final class Part {
        final String url, sum, as, skip;

        /** `as` is a file name, "zip:MEMBER" for one file of a zip, or "tar:FOLDER/" for a whole archive without that first folder. */
        Part(String url, String sum, String as, String skip) {
            this.url = url;
            this.sum = sum;
            this.as = as;
            this.skip = skip;
        }
    }

    private static final class Tool {
        final String name, about, needs;
        final int mb;
        final Part[] parts;

        Tool(String name, String about, String needs, int mb, Part... parts) {
            this.name = name;
            this.about = about;
            this.needs = needs;
            this.mb = mb;
            this.parts = parts;
        }
    }

    private static final Map<String, Tool> ALL = new LinkedHashMap<>();

    static {
        ALL.put("apk", new Tool("APK builder", "Makes real Android apps on this phone", "java", 74,
                new Part("https://github.com/lzhiyong/android-sdk-tools/releases/download/35.0.2/android-sdk-tools-static-aarch64.zip", "db1cea2c4454d5f9c5a802646b2d1cf560b4ee7badbe23e51ab8e1881bb50fc2", "zip:build-tools/aapt2", null),
                new Part(GITHUB + "google/bundletool/releases/download/1.18.3/bundletool-all-1.18.3.jar", "a099cfa1543f55593bc2ed16a70a7c67fe54b1747bb7301f37fdfd6d91028e29", "bundletool.jar", null),
                new Part("https://raw.githubusercontent.com/Sable/android-platforms/1e98db1a199e8f7f85541af26bfc27019501b132/android-35/android.jar", "4566663c3876e022b4fa4ced8c8697c4ab1688267f090114fd92d027b32e619b", "android.jar", null)));
        // Only for the user, under Settings, This phone. AIs do not see it.
        ALL.put(WIRE, new Tool("Wireless debugging", "Google's adb, to tap and type in other apps", null, 15,
                new Part("https://github.com/lzhiyong/android-sdk-tools/releases/download/35.0.2/android-sdk-tools-static-aarch64.zip", "db1cea2c4454d5f9c5a802646b2d1cf560b4ee7badbe23e51ab8e1881bb50fc2", "zip:platform-tools/adb", null)));
        ALL.put("exe", new Tool("EXE builder", "Makes Windows programs (.exe) on this phone", null, 68,
                new Part(GITHUB + "actions/go-versions/releases/download/1.27.5-48338844906/go-1.27.5-linux-arm64.tar.gz", "09768b1ef529e44403144086643f94a50124bad4fc27b25454e887882dfa18d4", "tar:./", "(test|api|doc|misc)/.*")));
        ALL.put("python", new Tool("Python", "Scripts, data and automation, with pip for more", null, 27,
                new Part(GITHUB + "astral-sh/python-build-standalone/releases/download/20261215/cpython-3.13.18+20261215-aarch64-unknown-linux-gnu-install_only_stripped.tar.gz", "6ba18019c976442543df14609e3c8d32943a85dff417900cea3fc9290a61748d", "tar:python/", null)));
        ALL.put("node", new Tool("Node.js", "JavaScript and websites, with npm for more", null, 59,
                new Part(GITHUB + "actions/node-versions/releases/download/24.24.0-48338632632/node-24.24.0-linux-arm64.tar.gz", "5d054188817e3f5a4f9642e5495af876c3a86b7c2c02f1b1d77bb48573168c7f", "tar:./", "(include|share)/.*|[A-Z]+\\.md")));
        ALL.put("java", new Tool("Java", "Compiles and runs Java programs", null, 206,
                new Part(GITHUB + "adoptium/temurin21-binaries/releases/download/jdk-21.0.13%2B9/OpenJDK21U-jdk_aarch64_linux_hotspot_21.0.13_9.tar.gz", "e3522e707fc7dbe2a72c30746b1e7068301a0213ecd213d4491f35a14eb55578", "tar:jdk-21.0.13+9/", "(jmods|man|demo|include)/.*|lib/src\\.zip")));
        ALL.put("more", new Tool("Package installer", "Gets almost anything else: Git, C and C++, Rust, Go, ffmpeg", null, 23,
                new Part(GITHUB + "mamba-org/micromamba-releases/releases/download/2.10.0-1/micromamba-linux-aarch64", "5f052d6b83c48b49cadd4a1819600835e8d9d33052879a9b68c9880de90e4b07", "micromamba", null)));
    }

    private final Helpers helpers;
    private final Helpers.Source assets;
    private final Executor background;
    private final File home;
    /** For the whole app: a download can outlive the screen that started it. */
    private static final Map<String, String> busy = new ConcurrentHashMap<>(), failed = new ConcurrentHashMap<>();

    Tools(Helpers helpers, Helpers.Source assets, Executor background) {
        this.helpers = helpers;
        this.assets = assets;
        this.background = background;
        home = new File(helpers.root, "opt/tools");
    }

    File wire() { return new File(home, WIRE + "/adb"); }

    private File mark(String id) {
        return new File(home, id + "/.ready");
    }

    private static String version(Tool t) {
        StringBuilder s = new StringBuilder();
        for (Part p : t.parts) s.append(p.sum, 0, 12).append('\n');
        return s.toString();
    }

    private boolean ready(String id) {
        try {
            return new String(Files.readAllBytes(mark(id).toPath()), StandardCharsets.UTF_8).equals(version(ALL.get(id)));
        } catch (IOException e) {
            return false;
        }
    }

    String info() {
        JSONArray l = new JSONArray();
        try {
            for (Map.Entry<String, Tool> e : ALL.entrySet()) {
                Tool t = e.getValue();
                l.put(new JSONObject().put("id", e.getKey()).put("name", t.name).put("about", t.about).put("mb", t.mb + (t.needs != null && !ready(t.needs) ? ALL.get(t.needs).mb : 0)).put("have", ready(e.getKey())).put("busy", busy.containsKey(e.getKey()) ? busy.get(e.getKey()) : ""));
            }
        } catch (JSONException ignored) {
            // Names and numbers only.
        }
        return l.toString();
    }

    /** Downloads a tool and what it needs. Reports progress like the other downloads. */
    void get(String id, String name, final Helpers.Out out) {
        try {
            if (!ALL.containsKey(name)) throw new IOException("There is no such tool.");
            out.send("status", Helpers.bytes("200"));
            install(id, name, out);
            out.send("end", new byte[0]);
        } catch (Exception e) {
            out.send("error", Helpers.bytes(helpers.halted(id) ? "Stopped" : String.valueOf(e.getMessage())));
        } finally {
            helpers.forget(id);
        }
    }

    private void install(String id, final String name, final Helpers.Out out) throws Exception {
        final Tool t = ALL.get(name);
        if (ready(name)) return;
        if (busy.putIfAbsent(name, "starting") != null) throw new IOException(t.name + " is already being downloaded.");
        failed.remove(name);
        File fresh = new File(home, "." + name + "-new"), done = new File(home, name);
        try {
            helpers.base(out);
            if (t.needs != null) {
                busy.put(name, "getting " + ALL.get(t.needs).name + " first");
                install(id, t.needs, out);
            }
            Helpers.Out both = new Helpers.Out() {
                @Override
                public void send(String event, byte[] data) {
                    try {
                        JSONObject j = new JSONObject(new String(data, StandardCharsets.UTF_8));
                        if (j.optLong("total") > 0) busy.put(name, j.optLong("have") / 1000000 + " of " + j.optLong("total") / 1000000 + " MB");
                    } catch (JSONException ignored) {
                        // Not a progress line.
                    }
                    out.send(event, data);
                }
            };
            Helpers.wipe(fresh);
            if (!fresh.mkdirs()) throw new IOException("There is not enough space on the phone.");
            for (int i = 0; i < t.parts.length; i++) {
                Part p = t.parts[i];
                File part = new File(home, "." + p.sum.substring(0, 16) + ".part");
                helpers.download(id, p.url, part, t.name + (t.parts.length > 1 ? " (" + (i + 1) + " of " + t.parts.length + ")" : ""), both, p.as.startsWith("tar:") ? 3 : 2);
                Helpers.progress(both, "Checking " + t.name, 0, 0);
                if (!p.sum.equals(Helpers.hash(part, "SHA-256"))) {
                    Files.deleteIfExists(part.toPath());
                    throw new IOException("The download of " + t.name + " was damaged. Try again.");
                }
                Helpers.progress(both, "Unpacking " + t.name, 0, 0);
                if (p.as.startsWith("tar:")) {
                    try (InputStream in = new GZIPInputStream(new BufferedInputStream(new FileInputStream(part), 65536), 65536)) {
                        Helpers.untar(in, fresh, null, null, p.as.substring(4), p.skip);
                    }
                } else if (p.as.startsWith("zip:")) {
                    String member = p.as.substring(4);
                    try (ZipFile z = new ZipFile(part)) {
                        ZipEntry e = z.getEntry(member);
                        if (e == null) throw new IOException("The download of " + t.name + " had an unexpected format.");
                        put(z.getInputStream(e), new File(fresh, member.substring(member.lastIndexOf('/') + 1)), true);
                    }
                } else {
                    File f = new File(fresh, p.as);
                    if (!part.renameTo(f)) throw new IOException("There is not enough space on the phone.");
                    if (!p.as.contains(".")) f.setExecutable(true, true);
                }
                Files.deleteIfExists(part.toPath());
            }
            File bin = new File(home, "bin");
            bin.mkdirs();
            if (name.equals("apk")) {
                put(assets.open("apk-tool.bin"), new File(fresh, "apk-tool.jar"), false);
                script(new File(bin, "apk"), "exec java -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Xshare:auto -Xmx512m -jar /opt/tools/apk/apk-tool.jar \"$@\"\n");
            }
            if (name.equals("exe")) {
                java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
                try (InputStream in = assets.open("exe.sh")) {
                    Helpers.copy(in, b);
                }
                script(new File(bin, "exe"), b.toString("UTF-8"));
            }
            if (name.equals("more")) script(new File(bin, "get-package"), "if [ $# = 0 ]; then echo 'get-package NAME...   installs programs from conda-forge, for example: git, clangxx, cmake, make, rust, go, ffmpeg, imagemagick, sqlite'; exit 0; fi\n"
                    + "a=$(phone tool allow \"$*\"); [ \"$a\" = yes ] || { echo \"$a\"; exit 1; }\n"
                    + "export MAMBA_ROOT_PREFIX=/opt/tools/more/root; do=install; [ -d /opt/tools/more/env/conda-meta ] || do=create\n"
                    + "exec /opt/tools/more/micromamba $do -y -p /opt/tools/more/env --override-channels -c conda-forge --always-copy \"$@\"\n");
            Files.write(new File(fresh, ".ready").toPath(), version(t).getBytes(StandardCharsets.UTF_8));
            Helpers.wipe(done);
            if (!fresh.renameTo(done)) throw new IOException("Setup could not finish.");
        } catch (Exception e) {
            failed.put(name, String.valueOf(e.getMessage()));
            throw e;
        } finally {
            Helpers.wipe(fresh);
            busy.remove(name);
        }
    }

    private static void script(File f, String text) throws IOException {
        Files.write(f.toPath(), ("#!/bin/sh\n" + text).getBytes(StandardCharsets.UTF_8));
        f.setExecutable(true, true);
    }

    private static void put(InputStream in, File f, boolean program) throws IOException {
        try (InputStream i = in; OutputStream o = new FileOutputStream(f)) {
            Helpers.copy(i, o);
        }
        if (program) f.setExecutable(true, true);
    }

    void remove(String name) {
        if (!ALL.containsKey(name) || busy.containsKey(name)) return;
        for (Map.Entry<String, Tool> e : ALL.entrySet()) if (name.equals(e.getValue().needs)) remove(e.getKey());
        Helpers.wipe(new File(home, name));
    }

    interface Ask {
        boolean allow(String title, String text);
    }

    private static final String NO = "The user did not allow it. Do not ask again unless they bring it up.";

    /** "phone tool" and "phone tool add NAME", for the AI. The user allows every download. Long ones go on in the background and are asked about again. */
    String act(String[] w, Ask user) {
        if (w.length > 2 && w[1].equals("allow")) return w[2].matches("[A-Za-z0-9 ._=<>,*-]{1,300}") && !w[2].startsWith("-") && !w[2].contains(" -")
                ? user.allow("Let the AI install this?", w[2] + "\n\nFrom conda-forge, a public package collection.") ? "yes" : NO : "Give only package names.";
        if (w.length < 3 || !w[1].equals("add")) {
            StringBuilder s = new StringBuilder();
            for (Map.Entry<String, Tool> e : ALL.entrySet()) {
                Tool t = e.getValue();
                if (e.getKey().equals(WIRE)) continue;
                s.append(e.getKey()).append("  ").append(t.name).append(". ").append(t.about).append(". ").append(ready(e.getKey()) ? "READY" : busy.containsKey(e.getKey()) ? "downloading, " + busy.get(e.getKey()) : t.mb + " MB, not installed").append('\n');
            }
            return s.append("Install one with: phone tool add NAME").toString();
        }
        final String name = w[2];
        if (!ALL.containsKey(name) || name.equals(WIRE)) return "There is no tool with that name. See: phone tool";
        if (!ready(name) && !busy.containsKey(name)) {
            Tool t = ALL.get(name);
            int mb = t.mb + (t.needs != null && !ready(t.needs) ? ALL.get(t.needs).mb : 0);
            if (!user.allow("Let the AI download " + t.name + "?", t.about + ".\n\nThe download is " + mb + " MB. You can remove it later in Settings, Tools.")) return NO;
            failed.remove(name);
            background.execute(new Runnable() {
                @Override
                public void run() {
                    get(UUID.randomUUID().toString(), name, new Helpers.Out() {
                        @Override
                        public void send(String event, byte[] data) {
                            // Asked about through busy and failed.
                        }
                    });
                }
            });
            Helpers.pause(500);
        }
        for (long end = System.currentTimeMillis() + 70000; System.currentTimeMillis() < end; Helpers.pause(500)) {
            if (ready(name)) return ALL.get(name).name + " is ready." + (name.equals("apk") ? " Run: apk help" : name.equals("exe") ? " Run: exe help" : name.equals("more") ? " Run: get-package" : "");
            if (failed.containsKey(name)) return "It did not work: " + failed.get(name);
        }
        return "Still downloading, " + busy.get(name) + ". Run the same command again to wait for it.";
    }
}
