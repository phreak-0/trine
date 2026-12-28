package app.trine;

import java.io.File;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/** The helper behind wireless debugging, with stand-ins for Android's commands in PATH: port, secret, file that must exist, log of the commands. */
final class ShellTest {
    private static String said(int port, String secret, String line) {
        try { return new String(ShellCall.ask(port, secret, line), StandardCharsets.UTF_8).trim(); } catch (IOException e) { return "! " + e.getMessage(); }
    }

    private static void is(Object a, Object b) { if (!a.equals(b)) throw new AssertionError(a + " is not " + b); }

    public static void main(String[] a) throws Exception {
        final int p = Integer.parseInt(a[0]);
        final String s = a[1];
        for (int i = 0; i < 40 && !said(p, s, "hello").equals("1"); i++) Thread.sleep(100);
        is(said(p, s, "hello"), "1");
        is(said(p, "wrong", "hello").startsWith("!"), true);
        is(said(p, "wrong", "tap 1 2").startsWith("!"), true);
        is(ShellCall.ask(p, s, "shot").length, 16 + 2 * 3 * 4);
        is(said(p, s, "tap 10 20"), "");
        is(said(p, s, "swipe 1 2 3 4 380"), "");
        is(said(p, s, "text Hello a;b $(id) \"x\""), "");
        is(said(p, s, "front"), "com.example.shop");
        is(said(p, s, "field"), "81");
        is(said(p, s, "start com.example.shop"), "Events injected: 1");
        for (String bad : new String[]{"tap 10", "tap 10 20; reboot", "key 66 67", "key -1", "text ă", "start a b", "start com.x;id", "sh id", "reboot"}) is(said(p, s, bad).startsWith("!"), true);
        is(said(p, s, "tap 99 99").contains("Security settings"), true);
        // Somebody without the secret who only connects does not stop the others.
        Socket idle = new Socket("127.0.0.1", p);
        is(said(p, s, "hello"), "1");
        idle.close();
        String log = new String(java.nio.file.Files.readAllBytes(new File(a[3]).toPath()), StandardCharsets.UTF_8);
        is(log.contains("reboot"), false);
        is(log.contains("input [text] [Hello%sa;b%s$(id)%s\"x\"]"), true);
        said(p, s, "quit");
        Thread.sleep(400);
        is(said(p, s, "hello").startsWith("!"), true);
        System.out.println("ok  the helper does what it should, and nothing else");
    }
}
