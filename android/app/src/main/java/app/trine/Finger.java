package app.trine;

import android.app.Activity;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.CancellationSignal;

/** Android's own fingerprint and face check, with the phone's PIN as the way in when the sensor fails. Only loaded on Android 10 and newer. */
final class Finger {
    interface Result {
        void done(boolean yes);
    }

    static CancellationSignal ask(Activity a, String title, String text, final Result to) {
        BiometricPrompt.Builder b = new BiometricPrompt.Builder(a).setTitle(title).setConfirmationRequired(false);
        if (!text.isEmpty()) b.setDescription(text);
        if (Build.VERSION.SDK_INT >= 30) b.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK | BiometricManager.Authenticators.DEVICE_CREDENTIAL);
        else b.setDeviceCredentialAllowed(true);
        CancellationSignal stop = new CancellationSignal();
        b.build().authenticate(stop, a.getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
            @Override
            public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult r) {
                to.done(true);
            }

            @Override
            public void onAuthenticationError(int code, CharSequence why) {
                to.done(false);
            }
        });
        return stop;
    }
}
