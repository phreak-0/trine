package app.trine;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/** The phone side of the link, driven by lines, so that tests use the real code: seek, found, close, cancel id, request id pc base64. */
final class LinkLines {
    private static synchronized void say(String s) { System.out.println(s); System.out.flush(); }

    public static void main(String[] a) throws Exception {
        final Link link = new Link();
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        for (String l; (l = in.readLine()) != null; ) {
            final String[] w = l.split(" ", -1);
            if (w[0].equals("seek")) new Thread(new Runnable() { @Override public void run() { link.seek(); } }).start();
            else if (w[0].equals("found")) say("found " + link.found());
            else if (w[0].equals("close")) link.close();
            else if (w[0].equals("deaf")) {          // a network that does not carry the question
                java.lang.reflect.Field f = Link.class.getDeclaredField("QUESTION");
                f.setAccessible(true);
                ((byte[]) f.get(null))[13] = (byte) (w[1].equals("1") ? 120 : 95);
            }
            else if (w[0].equals("cancel")) link.cancel(w[1]);
            else if (w[0].equals("request")) new Thread(new Runnable() { @Override public void run() {
                link.request(w[1], w[2].equals("-") ? "" : w[2], new String(Base64.getDecoder().decode(w[3]), StandardCharsets.UTF_8), new Link.Out() { @Override public void event(String what, byte[] d, int n) {
                    say("event " + w[1] + " " + what + " " + Base64.getEncoder().encodeToString(java.util.Arrays.copyOf(d, n)));
                } });
            } }).start();
        }
        System.exit(0);
    }
}
