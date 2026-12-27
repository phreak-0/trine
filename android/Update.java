import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.Base64;

/** Signs the note that tells Trine about a new version. usage: java Update.java key.jks note.json update.json   or: java Update.java key.jks public */
public class Update {
    public static void main(String[] a) throws Exception {
        char[] pass = System.getenv("TRINE_KEY_PASSWORD").toCharArray();
        KeyStore k = KeyStore.getInstance("PKCS12");
        try (InputStream in = new FileInputStream(a[0])) { k.load(in, pass); }
        PublicKey open = k.getCertificate("trine").getPublicKey();
        if (a[1].equals("public")) { System.out.println(Base64.getEncoder().encodeToString(open.getEncoded())); return; }
        byte[] note = Files.readAllBytes(Paths.get(a[1]));
        Signature s = Signature.getInstance("SHA256withRSA");
        s.initSign((PrivateKey) k.getKey("trine", pass));
        s.update(note);
        byte[] sig = s.sign();
        s.initVerify(open);
        s.update(note);
        if (!s.verify(sig)) throw new IllegalStateException("The signature is wrong.");
        Files.write(Paths.get(a[2]), ("{\"note\":\"" + Base64.getEncoder().encodeToString(note) + "\",\"sig\":\"" + Base64.getEncoder().encodeToString(sig) + "\"}\n").getBytes(StandardCharsets.UTF_8));
    }
}
