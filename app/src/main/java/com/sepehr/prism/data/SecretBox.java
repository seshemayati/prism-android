package com.sepehr.prism.data;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Encrypts stored credentials (download/proxy passwords) with an
 * AndroidKeyStore AES-256-GCM key that never leaves the device.
 * Stored form: "enc1:" + base64(iv || ciphertext). Phase 1 plain-text
 * values (no prefix) are read as-is and re-encrypted on next write.
 * If the Keystore is unavailable the value is stored with a "plain:"
 * prefix so the failure is visible in the DB, never silently ambiguous.
 * (Same helper Phase 5 will use for the Hugging Face token.)
 */
public final class SecretBox {
    private SecretBox() {}
    private static final String ALIAS = "prism-secrets";
    private static SecretKey key;
    private static boolean keyFailed;

    private static synchronized SecretKey key() {
        if (key != null || keyFailed) return key;
        try {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            if (ks.containsAlias(ALIAS)) {
                key = (SecretKey) ks.getKey(ALIAS, null);
            } else {
                KeyGenerator gen = KeyGenerator.getInstance(
                        KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
                gen.init(new KeyGenParameterSpec.Builder(ALIAS,
                        KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build());
                key = gen.generateKey();
            }
        } catch (Exception e) {
            keyFailed = true;
        }
        return key;
    }

    public static String encrypt(String plain) {
        if (plain == null || plain.isEmpty()) return "";
        SecretKey k = key();
        if (k == null) return "plain:" + plain;
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, k);
            byte[] iv = cipher.getIV();
            byte[] ct = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] all = new byte[iv.length + ct.length];
            System.arraycopy(iv, 0, all, 0, iv.length);
            System.arraycopy(ct, 0, all, iv.length, ct.length);
            return "enc1:" + Base64.encodeToString(all, Base64.NO_WRAP);
        } catch (Exception e) {
            return "plain:" + plain;
        }
    }

    public static String decrypt(String stored) {
        if (stored == null || stored.isEmpty()) return "";
        if (stored.startsWith("plain:")) return stored.substring(6);
        if (!stored.startsWith("enc1:")) return stored; // Phase 1 plain text
        SecretKey k = key();
        if (k == null) return "";
        try {
            byte[] all = Base64.decode(stored.substring(5), Base64.NO_WRAP);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, k,
                    new GCMParameterSpec(128, all, 0, 12));
            return new String(cipher.doFinal(all, 12, all.length - 12),
                    StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    public static boolean isEncrypted(String stored) {
        return stored != null && stored.startsWith("enc1:");
    }
}
