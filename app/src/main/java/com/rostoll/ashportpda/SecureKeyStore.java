package com.rostoll.ashportpda;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

public class SecureKeyStore {
    private static final String KEYSTORE_PROVIDER = "AndroidKeyStore";
    private static final String KEY_ALIAS = "AshportPDA_MasterKey_v1";
    private static final String PREFS_NAME = "AshportPDA_SecureVault";
    private static final String PREF_CIPHERTEXT = "api_key_cipher";
    private static final String PREF_IV = "api_key_iv";

    private static final String PREF_MAILBOX_TOKEN_CIPHER = "mailbox_token_cipher";
    private static final String PREF_MAILBOX_TOKEN_IV = "mailbox_token_iv";
    private static final String PREF_MAILBOX_ASHPORT_ID = "mailbox_ashport_id";
    private static final String PREF_MAILBOX_ASHPORT_NAME = "mailbox_ashport_name";
    private static final String PREF_MAILBOX_FACTION_TAG = "mailbox_faction_tag";
    private static final String PREF_MAILBOX_IS_ADMIN = "mailbox_is_admin";

    public static class MailboxSession {
        public final String token;
        public final int ashportId;
        public final String ashportName;
        public final String factionTag;
        public final boolean isAdmin;

        public MailboxSession(String token, int ashportId, String ashportName, String factionTag, boolean isAdmin) {
            this.token = token != null ? token : "";
            this.ashportId = ashportId;
            this.ashportName = ashportName != null ? ashportName : "";
            this.factionTag = factionTag != null ? factionTag : "";
            this.isAdmin = isAdmin;
        }

        public boolean isValid() {
            return !token.isEmpty() && ashportId > 0;
        }
    }

    private final SharedPreferences prefs;

    public SecureKeyStore(Context context) {
        this.prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        ensureKeyExists();
    }

    private void ensureKeyExists() {
        try {
            KeyStore ks = KeyStore.getInstance(KEYSTORE_PROVIDER);
            ks.load(null);
            if (!ks.containsAlias(KEY_ALIAS)) {
                KeyGenerator keyGenerator = KeyGenerator.getInstance(
                        KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER);
                KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                        KEY_ALIAS,
                        KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build();
                keyGenerator.init(spec);
                keyGenerator.generateKey();
            }
        } catch (Exception ignored) {}
    }

    private SecretKey getSecretKey() throws Exception {
        KeyStore ks = KeyStore.getInstance(KEYSTORE_PROVIDER);
        ks.load(null);
        return ((KeyStore.SecretKeyEntry) ks.getEntry(KEY_ALIAS, null)).getSecretKey();
    }

    private void saveEncryptedString(String cipherPrefKey, String ivPrefKey, String plainText) {
        if (plainText == null || plainText.trim().isEmpty()) {
            prefs.edit().remove(cipherPrefKey).remove(ivPrefKey).apply();
            return;
        }
        String clean = plainText.trim();
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, getSecretKey());
            byte[] iv = cipher.getIV();
            byte[] encrypted = cipher.doFinal(clean.getBytes(StandardCharsets.UTF_8));

            prefs.edit()
                    .putString(cipherPrefKey, Base64.encodeToString(encrypted, Base64.NO_WRAP))
                    .putString(ivPrefKey, Base64.encodeToString(iv, Base64.NO_WRAP))
                    .apply();
        } catch (Exception e) {
            // Fallback obfuscation if device KeyStore is unavailable
            prefs.edit()
                    .putString(cipherPrefKey, Base64.encodeToString(clean.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP))
                    .remove(ivPrefKey)
                    .apply();
        }
    }

    private String readEncryptedString(String cipherPrefKey, String ivPrefKey) {
        String cipherB64 = prefs.getString(cipherPrefKey, null);
        String ivB64 = prefs.getString(ivPrefKey, null);
        if (cipherB64 == null) return "";

        try {
            byte[] encrypted = Base64.decode(cipherB64, Base64.NO_WRAP);
            if (ivB64 == null) {
                return new String(encrypted, StandardCharsets.UTF_8);
            }
            byte[] iv = Base64.decode(ivB64, Base64.NO_WRAP);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, getSecretKey(), new GCMParameterSpec(128, iv));
            byte[] decrypted = cipher.doFinal(encrypted);
            return new String(decrypted, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    public void saveApiKey(String plainKey) {
        if (plainKey == null || plainKey.trim().isEmpty()) {
            clearApiKey();
            return;
        }
        String trimmed = plainKey.trim();
        String existing = getApiKey();
        if (!trimmed.equals(existing)) {
            clearMailboxSession();
        }
        saveEncryptedString(PREF_CIPHERTEXT, PREF_IV, trimmed);
    }

    public String getApiKey() {
        return readEncryptedString(PREF_CIPHERTEXT, PREF_IV);
    }

    public boolean hasApiKey() {
        return !getApiKey().isEmpty();
    }

    public void clearApiKey() {
        prefs.edit().remove(PREF_CIPHERTEXT).remove(PREF_IV).apply();
        clearMailboxSession();
    }

    public void saveMailboxSession(String rawToken, int ashportId, String ashportName, String factionTag, boolean isAdmin) {
        if (rawToken == null || rawToken.trim().isEmpty() || ashportId <= 0) {
            clearMailboxSession();
            return;
        }
        saveEncryptedString(PREF_MAILBOX_TOKEN_CIPHER, PREF_MAILBOX_TOKEN_IV, rawToken.trim());
        prefs.edit()
                .putInt(PREF_MAILBOX_ASHPORT_ID, ashportId)
                .putString(PREF_MAILBOX_ASHPORT_NAME, ashportName != null ? ashportName.trim() : "")
                .putString(PREF_MAILBOX_FACTION_TAG, factionTag != null ? factionTag.trim() : "")
                .putBoolean(PREF_MAILBOX_IS_ADMIN, isAdmin)
                .apply();
    }

    public void updateMailboxSessionMeta(String ashportName, String factionTag, boolean isAdmin) {
        if (!hasMailboxSession()) return;
        prefs.edit()
                .putString(PREF_MAILBOX_ASHPORT_NAME, ashportName != null ? ashportName.trim() : "")
                .putString(PREF_MAILBOX_FACTION_TAG, factionTag != null ? factionTag.trim() : "")
                .putBoolean(PREF_MAILBOX_IS_ADMIN, isAdmin)
                .apply();
    }

    public String getMailboxToken() {
        return readEncryptedString(PREF_MAILBOX_TOKEN_CIPHER, PREF_MAILBOX_TOKEN_IV);
    }

    public MailboxSession getMailboxSession() {
        String token = getMailboxToken();
        int ashId = prefs.getInt(PREF_MAILBOX_ASHPORT_ID, 0);
        if (token.isEmpty() || ashId <= 0) return null;
        return new MailboxSession(
                token,
                ashId,
                prefs.getString(PREF_MAILBOX_ASHPORT_NAME, ""),
                prefs.getString(PREF_MAILBOX_FACTION_TAG, ""),
                prefs.getBoolean(PREF_MAILBOX_IS_ADMIN, false)
        );
    }

    public boolean hasMailboxSession() {
        return getMailboxSession() != null;
    }

    public void clearMailboxSession() {
        prefs.edit()
                .remove(PREF_MAILBOX_TOKEN_CIPHER)
                .remove(PREF_MAILBOX_TOKEN_IV)
                .remove(PREF_MAILBOX_ASHPORT_ID)
                .remove(PREF_MAILBOX_ASHPORT_NAME)
                .remove(PREF_MAILBOX_FACTION_TAG)
                .remove(PREF_MAILBOX_IS_ADMIN)
                .apply();
    }
}
