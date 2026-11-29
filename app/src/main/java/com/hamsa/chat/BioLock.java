package com.hamsa.chat;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.CancellationSignal;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONObject;

import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Unlocking Hamsa with the fingerprint or the phone's own screen lock (pattern, PIN or password).
 * The app's data key is encrypted with a key that lives in the phone's secure key store and can only be used
 * for a few seconds after the owner has proved who they are. Nothing leaves the phone; the Hamsa passcode
 * always keeps working too.
 */
final class BioLock {
    private static final String ALIAS = "hamsa_bio";
    private static final int VALID_SECONDS = 30;
    static final int REQ = 6;

    // the operation waiting for the owner to authenticate
    private static String pendingId, pendingMode, pendingData;

    private BioLock() { }

    /** "ok" when the phone has a screen lock (pattern / PIN / password, with or without fingerprint), else "none". */
    static String state(Context c) {
        try {
            KeyguardManager km = (KeyguardManager) c.getSystemService(Context.KEYGUARD_SERVICE);
            return km != null && km.isDeviceSecure() ? "ok" : "none";
        } catch (Exception e) {
            return "none";
        }
    }

    /** true when a fingerprint (or other strong biometric) is set up, so the page can say "fingerprint". */
    static boolean hasBiometric(Context c) {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                BiometricManager bm = c.getSystemService(BiometricManager.class);
                return bm != null && bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS;
            }
            if (Build.VERSION.SDK_INT >= 29) {
                BiometricManager bm = c.getSystemService(BiometricManager.class);
                return bm != null && bm.canAuthenticate() == BiometricManager.BIOMETRIC_SUCCESS;
            }
        } catch (Exception ignored) { }
        return false;
    }

    static void forget() {
        try {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            ks.deleteEntry(ALIAS);
        } catch (Exception ignored) { }
    }

    /** mode "setup": encrypt data (the data key) after a fresh authentication; "open": decrypt it;
     *  "check": only confirm that the owner is holding the phone (used for the notes lock). */
    static void start(String mode, String data, String title, String sub, String id) {
        Engine.main(() -> {
            Activity a = Engine.ui;
            if (a == null || a.isFinishing()) { reply(id, false, "noui"); return; }
            if (!"ok".equals(state(a))) { reply(id, false, "nolock"); return; }
            if ("setup".equals(mode)) {
                try { makeKey(); } catch (Exception e) { reply(id, false, "nolock"); return; }
            }
            pendingId = id; pendingMode = mode; pendingData = data;
            if (Build.VERSION.SDK_INT >= 29) prompt(a, title, sub);
            else keyguard(a, title, sub);
        });
    }

    private static void prompt(Activity a, String title, String sub) {
        try {
            BiometricPrompt.Builder b = new BiometricPrompt.Builder(a).setTitle(title);
            if (sub != null && !sub.isEmpty()) b.setSubtitle(sub);
            if (Build.VERSION.SDK_INT >= 30) {
                b.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG | BiometricManager.Authenticators.DEVICE_CREDENTIAL);
            } else {
                //noinspection deprecation
                b.setDeviceCredentialAllowed(true);
            }
            b.build().authenticate(new CancellationSignal(), a.getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
                @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult r) { finish(true); }
                @Override public void onAuthenticationError(int code, CharSequence msg) { finish(false); }
            });
        } catch (Exception e) {
            keyguard(a, title, sub);         // some phones refuse the prompt: fall back to the screen-lock screen
        }
    }

    @SuppressWarnings("deprecation")
    private static void keyguard(Activity a, String title, String sub) {
        try {
            KeyguardManager km = (KeyguardManager) a.getSystemService(Context.KEYGUARD_SERVICE);
            Intent i = km.createConfirmDeviceCredentialIntent(title, sub);
            if (i == null) { finish(false); return; }
            a.startActivityForResult(i, REQ);
        } catch (Exception e) {
            finish(false);
        }
    }

    /** MainActivity hands the screen-lock result back here. */
    static void onResult(int resultCode) { finish(resultCode == Activity.RESULT_OK); }

    private static void finish(boolean authenticated) {
        String id = pendingId, mode = pendingMode, data = pendingData;
        pendingId = pendingMode = pendingData = null;
        if (id == null) return;
        if (!authenticated) { reply(id, false, "cancel"); return; }
        if ("check".equals(mode)) { reply(id, true, ""); return; }
        try {
            SecretKey key = getKey();
            if (key == null) { reply(id, false, "invalid"); return; }
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            if ("setup".equals(mode)) {
                c.init(Cipher.ENCRYPT_MODE, key);
                byte[] ct = c.doFinal(Base64.decode(data, Base64.NO_WRAP));
                reply(id, true, Base64.encodeToString(c.getIV(), Base64.NO_WRAP) + "." + Base64.encodeToString(ct, Base64.NO_WRAP));
            } else {
                String[] p = String.valueOf(data).split("\\.");
                c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, Base64.decode(p[0], Base64.NO_WRAP)));
                byte[] plain = c.doFinal(Base64.decode(p[1], Base64.NO_WRAP));
                reply(id, true, Base64.encodeToString(plain, Base64.NO_WRAP));
            }
        } catch (KeyPermanentlyInvalidatedException e) {
            forget();                      // a fingerprint was added or the screen lock removed: start over
            reply(id, false, "invalid");
        } catch (Exception e) {
            reply(id, false, "fail");
        }
    }

    private static SecretKey getKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        return (SecretKey) ks.getKey(ALIAS, null);
    }

    @SuppressWarnings("deprecation")
    private static void makeKey() throws Exception {
        forget();
        KeyGenParameterSpec.Builder b = new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(true);
        if (Build.VERSION.SDK_INT >= 30) {
            b.setUserAuthenticationParameters(VALID_SECONDS, KeyProperties.AUTH_BIOMETRIC_STRONG | KeyProperties.AUTH_DEVICE_CREDENTIAL);
        } else {
            b.setUserAuthenticationValidityDurationSeconds(VALID_SECONDS);
        }
        KeyGenerator g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        g.init(b.build());
        g.generateKey();
    }

    private static void reply(String id, boolean ok, String data) {
        Engine.js("window.hamsaBio && hamsaBio(" + JSONObject.quote(id) + "," + ok + "," + JSONObject.quote(data == null ? "" : data) + ")");
    }
}
