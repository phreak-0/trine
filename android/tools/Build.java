import com.android.apksig.ApkSigner;
import com.android.tools.r8.*;
import com.android.tools.r8.origin.Origin;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.stream.*;
import java.util.zip.*;
import javax.tools.*;

/** Makes an installable Android app from a small folder, without Gradle or the Android SDK. Runs inside Trine on the phone. */
public class Build {
    static final Path HERE = Paths.get(System.getProperty("apk.home", "/opt/tools/apk"));
    static final String HELP = """
            apk new DIR "App name" com.example.app         a small app in Java
            apk new DIR "App name" com.example.app --web   an app made of HTML, CSS and JavaScript, in assets/
            apk build DIR                                  makes DIR/build/NAME.apk, signed, and copies it to /phone when there is one

            DIR holds AndroidManifest.xml, java/, res/, assets/ and libs/*.jar. All folders but the manifest are optional.
            Java 17 with lambdas works. The Android API is level 35, the oldest supported phone is Android 7 (24) unless the manifest says otherwise.
            There is no Kotlin, no Gradle and no AndroidX. Use the classes of Android itself, or put a .jar into libs/.
            Work in /root/work, because programs cannot run from /phone. Show the finished file with: phone show /phone/NAME.apk""";

    static final class Stop extends RuntimeException {
        Stop(String m) { super(m); }
    }

    public static void main(String[] a) throws Exception {
        try {
            if (a.length >= 4 && a[0].equals("new")) make(Paths.get(a[1]), a[2], a[3], a.length > 4 && a[4].equals("--web"));
            else if (a.length == 2 && a[0].equals("build")) build(Paths.get(a[1]).toAbsolutePath().normalize());
            else System.out.println(HELP);
        } catch (Stop e) {
            System.err.println(e.getMessage());
            System.exit(1);
        }
    }

    static void make(Path dir, String name, String id, boolean web) throws IOException {
        if (!id.matches("[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)+")) throw new Stop("The app id must look like com.example.app, in small letters.");
        if (Files.exists(dir.resolve("AndroidManifest.xml"))) throw new Stop(dir + " already holds an app.");
        String label = name.replace("&", "&amp;").replace("<", "&lt;").replace("'", "\\'");
        put(dir.resolve("AndroidManifest.xml"), """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="%s" android:versionCode="1" android:versionName="1.0">
                    <uses-sdk android:minSdkVersion="24" android:targetSdkVersion="35" />
                    <application android:label="@string/app_name" android:icon="@drawable/icon" android:theme="@android:style/Theme.Material.Light.NoActionBar">
                        <activity android:name=".MainActivity" android:exported="true">
                            <intent-filter>
                                <action android:name="android.intent.action.MAIN" />
                                <category android:name="android.intent.category.LAUNCHER" />
                            </intent-filter>
                        </activity>
                    </application>
                </manifest>
                """.formatted(id));
        put(dir.resolve("res/values/strings.xml"), "<resources>\n    <string name=\"app_name\">" + label + "</string>\n</resources>\n");
        put(dir.resolve("res/drawable/icon.xml"), """
                <vector xmlns:android="http://schemas.android.com/apk/res/android" android:width="48dp" android:height="48dp" android:viewportWidth="48" android:viewportHeight="48">
                    <path android:fillColor="#1F6B70" android:pathData="M10,0h28a10,10 0 0 1 10,10v28a10,10 0 0 1 -10,10h-28a10,10 0 0 1 -10,-10v-28a10,10 0 0 1 10,-10z" />
                    <path android:fillColor="#FFFFFF" android:pathData="M24,12a12,12 0 1 0 0.01,0z" />
                </vector>
                """);
        String java = dir + "/java/" + id.replace('.', '/') + "/MainActivity.java";
        if (web) {
            put(Paths.get(java), """
                    package %s;

                    import android.app.Activity;
                    import android.os.Bundle;
                    import android.webkit.WebChromeClient;
                    import android.webkit.WebView;

                    public class MainActivity extends Activity {
                        private WebView web;

                        @Override
                        protected void onCreate(Bundle state) {
                            super.onCreate(state);
                            web = new WebView(this);
                            web.setFitsSystemWindows(true);
                            web.getSettings().setJavaScriptEnabled(true);
                            web.getSettings().setDomStorageEnabled(true);
                            web.setWebChromeClient(new WebChromeClient());
                            setContentView(web);
                            web.loadUrl("file:///android_asset/index.html");
                        }

                        @Override
                        public void onBackPressed() {
                            if (web.canGoBack()) web.goBack();
                            else super.onBackPressed();
                        }
                    }
                    """.formatted(id));
            put(dir.resolve("assets/index.html"), "<!DOCTYPE html>\n<html>\n<head>\n<meta charset=\"utf-8\">\n<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">\n<title>" + label + "</title>\n</head>\n<body>\n<h1>" + label + "</h1>\n</body>\n</html>\n");
        } else {
            put(Paths.get(java), """
                    package %s;

                    import android.app.Activity;
                    import android.os.Bundle;
                    import android.widget.Button;

                    public class MainActivity extends Activity {
                        private int taps;

                        @Override
                        protected void onCreate(Bundle state) {
                            super.onCreate(state);
                            setContentView(R.layout.main);
                            Button b = findViewById(R.id.button);
                            b.setOnClickListener(v -> b.setText("Taps: " + ++taps));
                        }
                    }
                    """.formatted(id));
            put(dir.resolve("res/layout/main.xml"), """
                    <?xml version="1.0" encoding="utf-8"?>
                    <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
                        android:layout_width="match_parent"
                        android:layout_height="match_parent"
                        android:fitsSystemWindows="true"
                        android:gravity="center"
                        android:orientation="vertical">

                        <Button
                            android:id="@+id/button"
                            android:layout_width="wrap_content"
                            android:layout_height="wrap_content"
                            android:text="@string/app_name" />
                    </LinearLayout>
                    """);
        }
        System.out.println("Made " + dir + ". Change it, then run: apk build " + dir);
    }

    static void put(Path p, String s) throws IOException {
        Files.createDirectories(p.getParent());
        Files.writeString(p, s);
    }

    static List<Path> files(Path dir, String end) throws IOException {
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> s = Files.walk(dir)) {
            return s.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(end)).sorted().collect(Collectors.toList());
        }
    }

    static void run(String what, List<String> command) throws IOException, InterruptedException {
        List<String> c = new ArrayList<>(command);
        if (System.getenv("TRINE_RUN") != null) c.add(0, System.getenv("TRINE_RUN"));
        Process p = new ProcessBuilder(c).redirectErrorStream(true).start();
        String said = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        if (p.waitFor() != 0) throw new Stop(what + ":\n" + said);
    }

    static void wipe(Path p) throws IOException {
        if (!Files.exists(p)) return;
        try (Stream<Path> s = Files.walk(p)) {
            for (Path x : s.sorted(Comparator.reverseOrder()).collect(Collectors.toList())) Files.delete(x);
        }
    }

    static void build(Path dir) throws Exception {
        Path manifest = dir.resolve("AndroidManifest.xml"), out = dir.resolve("build"), work = out.resolve("work"), android = HERE.resolve("android.jar");
        if (!Files.exists(manifest)) throw new Stop("There is no AndroidManifest.xml in " + dir + ". Start with: apk help");
        long began = System.nanoTime();
        wipe(work);
        Files.createDirectories(work.resolve("classes"));
        Files.createDirectories(work.resolve("gen"));
        Files.createDirectories(work.resolve("dex"));

        String aapt = HERE.resolve("aapt2").toString();
        Path base = work.resolve("base.apk"), compiled = work.resolve("res.zip");
        List<String> link = new ArrayList<>(List.of(aapt, "link", "-o", base.toString(), "-I", android.toString(), "--manifest", manifest.toString(), "--java", work.resolve("gen").toString(),
                "--auto-add-overlay", "--min-sdk-version", "24", "--target-sdk-version", "35", "--version-code", "1", "--version-name", "1.0"));
        if (Files.isDirectory(dir.resolve("assets"))) link.addAll(List.of("-A", dir.resolve("assets").toString()));
        if (Files.isDirectory(dir.resolve("res"))) {
            run("Something in res/ is not right", List.of(aapt, "compile", "--dir", dir.resolve("res").toString(), "-o", compiled.toString()));
            link.add(compiled.toString());
        }
        run("The manifest or a resource is not right", link);

        List<Path> jars = files(dir.resolve("libs"), ".jar"), sources = new ArrayList<>(files(dir.resolve("java"), ".java"));
        sources.addAll(files(dir.resolve("src"), ".java"));
        sources.addAll(files(work.resolve("gen"), ".java"));
        String path = Stream.concat(Stream.of(android), jars.stream()).map(Path::toString).collect(Collectors.joining(":"));
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> notes = new DiagnosticCollector<>();
        if (!sources.isEmpty()) try (StandardJavaFileManager m = javac.getStandardFileManager(notes, null, StandardCharsets.UTF_8)) {
            boolean ok = javac.getTask(null, m, notes, List.of("-d", work.resolve("classes").toString(), "-classpath", path, "-source", "17", "-target", "17", "-g:source,lines", "-nowarn", "-proc:none"), null,
                    m.getJavaFileObjectsFromPaths(sources)).call();
            if (!ok) throw new Stop(notes.getDiagnostics().stream().filter(d -> d.getKind() == javax.tools.Diagnostic.Kind.ERROR).limit(30)
                    .map(d -> (d.getSource() == null ? "" : dir.relativize(Paths.get(d.getSource().getName()).toAbsolutePath()) + ":" + d.getLineNumber() + ": ") + d.getMessage(Locale.ENGLISH)).collect(Collectors.joining("\n")));
        }

        StringBuilder wrong = new StringBuilder();
        D8Command.Builder d8 = D8Command.builder(new DiagnosticsHandler() {
            @Override
            public void error(com.android.tools.r8.Diagnostic d) {
                wrong.append(d.getDiagnosticMessage()).append('\n');
            }

            @Override
            public void warning(com.android.tools.r8.Diagnostic d) {
            }

            @Override
            public void info(com.android.tools.r8.Diagnostic d) {
            }
        });
        d8.addLibraryFiles(android).addProgramFiles(files(work.resolve("classes"), ".class")).addProgramFiles(jars).setMinApiLevel(minimum(base)).setMode(CompilationMode.RELEASE).setOutput(work.resolve("dex"), OutputMode.DexIndexed);
        try {
            D8.run(d8.build());
        } catch (CompilationFailedException e) {
            throw new Stop("The code could not be turned into Android's format:\n" + wrong);
        }

        String name = dir.getFileName().toString().replaceAll("[^A-Za-z0-9._-]", "-");
        Path raw = work.resolve("raw.apk"), done = out.resolve(name + ".apk");
        zip(base, files(work.resolve("dex"), ".dex"), dir.resolve("lib"), raw);
        KeyStore k = key();
        ApkSigner.SignerConfig who = new ApkSigner.SignerConfig.Builder("app", (PrivateKey) k.getKey("app", PASS), List.of((X509Certificate) k.getCertificate("app"))).build();
        new ApkSigner.Builder(List.of(who)).setInputApk(raw.toFile()).setOutputApk(done.toFile()).setMinSdkVersion(24).setV1SigningEnabled(true).setV2SigningEnabled(true).build().sign();
        wipe(work);
        System.out.printf("Built %s, %d KB, in %d s%n", done, Files.size(done) / 1024, (System.nanoTime() - began) / 1000000000);
        Path phone = Paths.get("/phone");
        if (Files.isDirectory(phone) && System.getenv("APK_NO_COPY") == null) {
            Files.copy(done, phone.resolve(done.getFileName()), StandardCopyOption.REPLACE_EXISTING);
            System.out.println("Copied to /phone/" + done.getFileName() + ". To install it: phone show /phone/" + done.getFileName());
        }
    }

    /** The oldest Android that the manifest allows. */
    static int minimum(Path base) throws IOException, InterruptedException {
        List<String> c = new ArrayList<>(List.of(HERE.resolve("aapt2").toString(), "dump", "badging", base.toString()));
        if (System.getenv("TRINE_RUN") != null) c.add(0, System.getenv("TRINE_RUN"));
        Process p = new ProcessBuilder(c).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?:sdkVersion|minSdkVersion):'(\\d+)'").matcher(new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        p.waitFor();
        return m.find() ? Integer.parseInt(m.group(1)) : 24;
    }

    /** Android wants some files uncompressed and at round positions, so it can use them without unpacking. */
    static void zip(Path base, List<Path> dex, Path libs, Path to) throws IOException {
        try (ZipFile in = new ZipFile(base.toFile()); Counter count = new Counter(new BufferedOutputStream(Files.newOutputStream(to))); ZipOutputStream z = new ZipOutputStream(count)) {
            for (ZipEntry e : Collections.list(in.entries())) add(z, count, e.getName(), in.getInputStream(e).readAllBytes(), e.getMethod() == ZipEntry.STORED, 4);
            for (Path d : dex) add(z, count, d.getFileName().toString(), Files.readAllBytes(d), false, 4);
            for (Path l : files(libs, ".so")) add(z, count, "lib/" + libs.relativize(l), Files.readAllBytes(l), true, 16384);
        }
    }

    static void add(ZipOutputStream z, Counter count, String name, byte[] b, boolean stored, int round) throws IOException {
        ZipEntry e = new ZipEntry(name);
        e.setTimeLocal(java.time.LocalDateTime.of(2026, 1, 1, 0, 0));
        if (stored) {
            CRC32 c = new CRC32();
            c.update(b);
            e.setMethod(ZipEntry.STORED);
            e.setSize(b.length);
            e.setCompressedSize(b.length);
            e.setCrc(c.getValue());
            z.flush();
            int gap = (int) ((round - (count.n + 30 + name.getBytes(StandardCharsets.UTF_8).length + 4) % round) % round);
            byte[] x = new byte[4 + gap];
            x[0] = 0x35;
            x[1] = (byte) 0xd9;
            x[2] = (byte) gap;
            x[3] = (byte) (gap >> 8);
            e.setExtra(x);
        }
        z.putNextEntry(e);
        z.write(b);
        z.closeEntry();
    }

    static final class Counter extends FilterOutputStream {
        long n;

        Counter(OutputStream o) {
            super(o);
        }

        @Override
        public void write(int b) throws IOException {
            out.write(b);
            n++;
        }

        @Override
        public void write(byte[] b, int from, int length) throws IOException {
            out.write(b, from, length);
            n += length;
        }
    }

    static final char[] PASS = "trine-apps".toCharArray();

    /** One key for all apps made on this phone, so a newer version installs over the older one. */
    static KeyStore key() throws Exception {
        Path p = Paths.get(System.getProperty("user.home", "/root"), ".apk-key.p12");
        if (!Files.exists(p)) run("The signing key could not be made", List.of(System.getProperty("java.home") + "/bin/keytool", "-genkeypair", "-keystore", p.toString(), "-storetype", "PKCS12", "-storepass", new String(PASS),
                "-alias", "app", "-keyalg", "RSA", "-keysize", "2048", "-validity", "12000", "-dname", "CN=Made with Trine"));
        KeyStore k = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(p)) {
            k.load(in, PASS);
        }
        return k;
    }
}
