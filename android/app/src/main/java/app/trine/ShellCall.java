package app.trine;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/** One question to {@link Shell}. */
final class ShellCall {
    static byte[] ask(int port, String secret, String line) throws IOException {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), 1500);
            s.setSoTimeout(15000);
            s.setTcpNoDelay(true);
            DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(s.getInputStream(), 1 << 16));
            DataOutputStream out = new DataOutputStream(s.getOutputStream());
            byte[] once = new byte[32];
            in.readFully(once);
            try {
                out.write(Shell.seal(secret.getBytes(StandardCharsets.UTF_8), once));
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException("The helper could not be used.");
            }
            out.writeUTF(line);
            out.flush();
            boolean ok = in.readBoolean();
            int n = in.readInt();
            if (n < 0 || n > 64 << 20) throw new IOException("The helper sent something unexpected.");
            byte[] b = new byte[n];
            in.readFully(b);
            if (!ok) throw new IOException(new String(b, StandardCharsets.UTF_8));
            return b;
        }
    }
}
