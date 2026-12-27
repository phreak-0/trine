import com.android.apksig.*;
import java.io.*;
import java.security.*;
import java.security.cert.X509Certificate;
import java.util.Collections;

/** Signs an APK and checks the result. */
public class Sign {
    public static void main(String[] a) throws Exception {
        String word = System.getenv("TRINE_KEY_PASSWORD");
        if (word == null) throw new IllegalArgumentException("Set TRINE_KEY_PASSWORD to the password of your signing key.");
        char[] pass = word.toCharArray();
        KeyStore k = KeyStore.getInstance("PKCS12");
        try (InputStream in = new FileInputStream(a[0])) { k.load(in, pass); }
        ApkSigner.SignerConfig c = new ApkSigner.SignerConfig.Builder("trine", (PrivateKey) k.getKey("trine", pass),
                Collections.singletonList((X509Certificate) k.getCertificate("trine"))).build();
        new ApkSigner.Builder(Collections.singletonList(c)).setInputApk(new File(a[1])).setOutputApk(new File(a[2]))
                .setV1SigningEnabled(true).setV2SigningEnabled(true).setV3SigningEnabled(true).build().sign();
        ApkVerifier.Result r = new ApkVerifier.Builder(new File(a[2])).build().verify();
        System.out.println("signature valid: " + r.isVerified() + ", v2 " + r.isVerifiedUsingV2Scheme() + ", v3 " + r.isVerifiedUsingV3Scheme() + " " + r.getErrors());
        if (!r.isVerified()) System.exit(1);
    }
}
