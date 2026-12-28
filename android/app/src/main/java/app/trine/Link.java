package app.trine;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Finds Trine on the user's computers and talks to it. The phone only asks around; the computer
 * makes the connection. That way a firewall on the computer is not in the way.
 * Everything inside the connection is encrypted by the interface.
 */
final class Link {
    static final int PORT = 47617, SHOUT = 47616;
    /** A normal mDNS question for "_trine._tcp.local". Firewalls usually let these through. */
    private static final byte[] QUESTION = question();

    interface Out { void event(String what, byte[] data, int n); }

    private static final class Pc { String id, name, ip; long seen; final ArrayDeque<Socket> idle = new ArrayDeque<>(); }

    private final Map<String, Pc> pcs = new LinkedHashMap<>();
    private final Map<String, Socket> busy = new ConcurrentHashMap<>();
    private final Map<String, Boolean> stopped = new ConcurrentHashMap<>();
    private ServerSocket server;
    private volatile long heard;

    private static byte[] question() {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(new byte[]{0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0}, 0, 12);
        for (String s : new String[]{"_trine", "_tcp", "local"}) {
            b.write(s.length());
            b.write(s.getBytes(StandardCharsets.US_ASCII), 0, s.length());
        }
        b.write(new byte[]{0, 0, 12, 0, 1}, 0, 5);
        return b.toByteArray();
    }

    /** Asks around once. Takes a moment, so not on the main thread. */
    void seek() {
        open();
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                try {
                    if (!n.isUp() || n.isLoopback() || n.isPointToPoint()) continue;
                    for (InterfaceAddress a : n.getInterfaceAddresses()) {
                        if (!(a.getAddress() instanceof Inet4Address) || !near(a.getAddress())) continue;
                        try (MulticastSocket s = new MulticastSocket(new InetSocketAddress(a.getAddress(), 0))) {
                            s.setNetworkInterface(n);
                            s.setTimeToLive(1);
                            s.send(new DatagramPacket(QUESTION, QUESTION.length, InetAddress.getByAddress(new byte[]{(byte) 224, 0, 0, (byte) 251}), 5353));
                        } catch (IOException ignored) { }
                        if (a.getBroadcast() != null) try (DatagramSocket s = new DatagramSocket(new InetSocketAddress(a.getAddress(), 0))) {
                            s.setBroadcast(true);
                            s.send(new DatagramPacket(QUESTION, QUESTION.length, a.getBroadcast(), SHOUT));
                        } catch (IOException ignored) { }
                    }
                } catch (IOException ignored) { }
            }
        } catch (IOException ignored) { }
    }

    private static boolean near(InetAddress a) { return a.isSiteLocalAddress() || a.isLinkLocalAddress(); }

    private synchronized void open() {
        if (server != null) return;
        try {
            final ServerSocket s = new ServerSocket();
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(PORT));
            server = s;
            Thread t = new Thread(new Runnable() { @Override public void run() {
                while (!s.isClosed()) try {
                    final Socket c = s.accept();
                    if (!near(c.getInetAddress()) && !c.getInetAddress().isLoopbackAddress()) { quiet(c); continue; }
                    Thread h = new Thread(new Runnable() { @Override public void run() { greet(c); } });
                    h.setDaemon(true);
                    h.start();
                } catch (IOException e) {
                    if (!s.isClosed()) try { Thread.sleep(200); } catch (InterruptedException x) { return; }
                }
            } });
            t.setDaemon(true);
            t.start();
        } catch (IOException ignored) { }
    }

    /** The computer says who it is: "TRINE 1 id name". */
    private void greet(Socket c) {
        try {
            c.setSoTimeout(4000);
            c.setTcpNoDelay(true);
            InputStream in = c.getInputStream();
            StringBuilder b = new StringBuilder();
            for (int x; (x = in.read()) != '\n'; ) {
                if (x < 32 || x > 126 || b.length() > 300) throw new IOException("not Trine");
                b.append((char) x);
            }
            String[] w = b.toString().split(" ", 4);
            if (w.length != 4 || !w[0].equals("TRINE") || !w[2].matches("[A-Za-z0-9]{6,40}")) throw new IOException("not Trine");
            synchronized (pcs) {
                Pc p = pcs.get(w[2]);
                if (p == null) {
                    if (pcs.size() > 20) throw new IOException("too many");
                    pcs.put(w[2], p = new Pc());
                }
                heard = System.currentTimeMillis();
                p.id = w[2];
                p.name = w[3].replaceAll("[^A-Za-z0-9 ._-]", "");
                p.ip = c.getInetAddress().getHostAddress();
                p.seen = System.currentTimeMillis();
                p.idle.add(c);
                while (p.idle.size() > 4) quiet(p.idle.poll());
                pcs.notifyAll();
            }
        } catch (IOException e) {
            quiet(c);
        }
    }

    /** The computers that answered, as JSON. The names hold no characters that need care. */
    String found() {
        StringBuilder b = new StringBuilder("[");
        synchronized (pcs) {
            for (Pc p : pcs.values()) {
                while (!p.idle.isEmpty() && gone(p.idle.peek())) quiet(p.idle.poll());
                if (p.idle.isEmpty() && System.currentTimeMillis() - p.seen > 6000) continue;
                if (b.length() > 1) b.append(',');
                b.append("{\"id\":\"").append(p.id).append("\",\"name\":\"").append(p.name).append("\",\"ip\":\"").append(p.ip).append("\"}");
            }
        }
        return b.append(']').toString();
    }

    /** A computer says nothing until it is asked, so anything to read means that it hung up. */
    private static boolean gone(Socket s) {
        try {
            s.setSoTimeout(1);
            s.getInputStream().read();
            return true;
        } catch (java.net.SocketTimeoutException e) {
            return false;
        } catch (IOException e) {
            return true;
        }
    }

    /** What this phone knows when no computer answers: its Wi-Fi address, whether it can listen, and how long ago any computer called. */
    String report() {
        String at = "";
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces()))
                if (n.isUp() && !n.isLoopback() && !n.isPointToPoint())
                    for (InetAddress a : Collections.list(n.getInetAddresses()))
                        if (a instanceof Inet4Address && near(a) && (at.isEmpty() || n.getName().startsWith("wlan"))) at = a.getHostAddress();
        } catch (IOException ignored) { }
        boolean open;
        synchronized (this) { open = server != null; }
        return at + " " + (open ? 1 : 0) + " " + (heard == 0 ? -1 : (System.currentTimeMillis() - heard) / 1000);
    }

    /** An open connection from this computer, or from any when the id is empty. */
    private Socket take(String pc, long wait) throws IOException {
        long end = System.currentTimeMillis() + wait, ask = 0;
        for (;;) {
            synchronized (pcs) {
                for (Pc p : pcs.values()) if (pc.isEmpty() || pc.equals(p.id))
                    while (!p.idle.isEmpty()) {
                        Socket s = p.idle.poll();
                        if (!gone(s)) { p.seen = System.currentTimeMillis(); return s; }
                        quiet(s);
                    }
            }
            long now = System.currentTimeMillis();
            if (now >= end) throw new IOException("The computer did not answer.");
            if (now - ask > 700) { ask = now; seek(); }
            synchronized (pcs) {
                try { pcs.wait(60); } catch (InterruptedException e) { throw new IOException("Stopped"); }
            }
        }
    }

    void request(String id, String pc, String body, Out out) {
        Socket s = null;
        try {
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            InputStream in = null;
            int status = 0;
            // The computer may hang up in the very moment that it is asked. The second one is then fresh.
            for (int again = 0; status == 0; again++) {
                s = take(pc, 6000);
                busy.put(id, s);
                if (stopped.containsKey(id)) return;
                try {
                    s.setSoTimeout(300000);
                    OutputStream o = s.getOutputStream();
                    o.write(("POST /link HTTP/1.0\r\nHost: trine\r\nContent-Type: text/plain\r\nContent-Length: " + b.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    o.write(b);
                    o.flush();
                    in = new java.io.BufferedInputStream(s.getInputStream(), 16384);
                    String[] w = line(in).split(" ");
                    status = Integer.parseInt(w[1]);
                } catch (IOException | RuntimeException e) {
                    quiet(s);
                    if (again > 1 || stopped.containsKey(id)) throw new IOException("The connection was lost.");
                }
            }
            while (!line(in).isEmpty()) { }
            byte[] st = String.valueOf(status).getBytes(StandardCharsets.US_ASCII);
            out.event("status", st, st.length);
            byte[] buf = new byte[16384];
            for (int n; (n = in.read(buf)) > 0; ) out.event("data", buf, n);
            out.event("end", buf, 0);
        } catch (IOException e) {
            byte[] m = String.valueOf(e.getMessage()).getBytes(StandardCharsets.UTF_8);
            out.event("error", m, m.length);
        } finally {
            busy.remove(id);
            stopped.remove(id);
            if (s != null) quiet(s);
        }
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        for (int x; (x = in.read()) != '\n'; ) {
            if (x < 0 || b.length() > 8000) throw new IOException("The connection was lost.");
            if (x != '\r') b.append((char) x);
        }
        return b.toString();
    }

    void cancel(String id) {
        Socket s = busy.get(id);
        if (s == null) return;
        stopped.put(id, true);
        quiet(s);
    }

    /** Nothing stays open while nobody uses Trine. Running answers go on. */
    synchronized void close() {
        if (server != null) try { server.close(); } catch (IOException ignored) { }
        server = null;
        synchronized (pcs) {
            for (Pc p : pcs.values()) while (!p.idle.isEmpty()) quiet(p.idle.poll());
        }
    }

    private static void quiet(Socket s) { try { s.close(); } catch (IOException ignored) { } }
}
