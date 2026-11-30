package com.iotplatform.iotcore.service;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

public final class PasswordRecoveryKeys {
    private static final SecureRandom RANDOM = new SecureRandom();

    private final String activeVersion;
    private final Map<String, SecretKey> keys;

    private PasswordRecoveryKeys(String activeVersion, Map<String, SecretKey> keys) {
        this.activeVersion = activeVersion;
        this.keys = Map.copyOf(keys);
    }

    public static PasswordRecoveryKeys fromEnvironment(Map<String, String> environment) {
        String active = environment.get("PASSWORD_RESET_ACTIVE_KEY");
        String entries = environment.get("PASSWORD_RESET_KEYS");
        if (active == null && entries == null) {
            return new PasswordRecoveryKeys(null, Map.of());
        }
        if (active == null || entries == null) {
            throw invalidConfiguration();
        }

        Map<String, SecretKey> keys = new HashMap<>();
        for (String entry : entries.split(",", -1)) {
            String[] pair = entry.split(":", 2);
            if (pair.length != 2 || !pair[0].matches("[A-Za-z0-9_-]{1,32}")) {
                throw invalidConfiguration();
            }
            byte[] key;
            try {
                key = Base64.getDecoder().decode(pair[1]);
            } catch (IllegalArgumentException invalidBase64) {
                throw invalidConfiguration();
            }
            if (key.length != 32 || keys.putIfAbsent(pair[0], new SecretKeySpec(key, "AES")) != null) {
                throw invalidConfiguration();
            }
        }
        if (!keys.containsKey(active)) {
            throw invalidConfiguration();
        }
        return new PasswordRecoveryKeys(active, keys);
    }

    public boolean isConfigured() {
        return activeVersion != null;
    }

    EncryptedToken encrypt(UUID requestId, String token) {
        byte[] nonce = new byte[12];
        RANDOM.nextBytes(nonce);
        byte[] ciphertext = crypt(Cipher.ENCRYPT_MODE, requestId, activeVersion, nonce,
                token.getBytes(StandardCharsets.US_ASCII));
        return new EncryptedToken(activeVersion, nonce, ciphertext);
    }

    String decrypt(UUID requestId, String version, byte[] nonce, byte[] ciphertext) {
        return new String(crypt(Cipher.DECRYPT_MODE, requestId, version, nonce, ciphertext),
                StandardCharsets.US_ASCII);
    }

    private byte[] crypt(int operation, UUID requestId, String version, byte[] nonce, byte[] input) {
        SecretKey key = keys.get(version);
        if (key == null) {
            throw new IllegalStateException("Недоступен ключ восстановления пароля");
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(operation, key, new GCMParameterSpec(128, nonce));
            cipher.updateAAD((requestId + ":" + version).getBytes(StandardCharsets.US_ASCII));
            return cipher.doFinal(input);
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Ошибка обработки материала восстановления пароля");
        }
    }

    private static IllegalArgumentException invalidConfiguration() {
        return new IllegalArgumentException("Некорректная конфигурация ключей восстановления пароля");
    }

    record EncryptedToken(String version, byte[] nonce, byte[] ciphertext) {}
}
