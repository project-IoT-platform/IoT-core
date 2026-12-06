package com.iotplatform.iotcore.http;

import com.iotplatform.iotcore.db.DatabaseUtils;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.*;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Stable account key, encrypted at rest; caller must use a database transaction. */
final class AccountProvisioningKey {
    private static byte[] master;
    private static synchronized byte[] master() throws Exception {
        if (master != null) return master;
        String configured = System.getenv("IOT_PROVISIONING_MASTER_KEY");
        byte[] key;
        if (configured != null && !configured.isBlank()) {
            key = HexFormat.of().parseHex(configured.strip());
        } else {
            Path dir = Path.of(System.getProperty("user.home"), ".iot-core");
            Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            Path file = dir.resolve("provisioning-master.key");
            if (!Files.exists(file)) {
                byte[] fresh = new byte[32]; new SecureRandom().nextBytes(fresh);
                Path temp = Files.createTempFile(dir, "master-", ".tmp", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                try {
                    Files.writeString(temp, HexFormat.of().formatHex(fresh));
                    try { Files.createLink(file, temp); } catch (FileAlreadyExistsException ignored) { }
                } finally { Files.deleteIfExists(temp); }
            }
            key = HexFormat.of().parseHex(Files.readString(file).strip());
        }
        if (key.length != 32) throw new IllegalStateException("Invalid provisioning master key length");
        return master = key;
    }
    private static String encrypt(String value, UUID owner) throws Exception {
        byte[] nonce = new byte[12]; new SecureRandom().nextBytes(nonce);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(master(), "AES"), new GCMParameterSpec(128, nonce));
        cipher.updateAAD(owner.toString().getBytes(StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(nonce) + ":" + Base64.getEncoder().encodeToString(cipher.doFinal(value.getBytes(StandardCharsets.UTF_8)));
    }
    private static String decrypt(String value, UUID owner) throws Exception {
        String[] parts = value.split(":", -1);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(master(), "AES"), new GCMParameterSpec(128, Base64.getDecoder().decode(parts[0])));
        cipher.updateAAD(owner.toString().getBytes(StandardCharsets.UTF_8));
        return new String(cipher.doFinal(Base64.getDecoder().decode(parts[1])), StandardCharsets.UTF_8);
    }
    static String get(DatabaseUtils db, UUID owner) {
        try {
            // Serialize first access and migration for the same account.
            if (db.query("SELECT id FROM users WHERE id=? FOR UPDATE", r -> r.getObject(1, UUID.class), owner).isEmpty()) throw new IllegalStateException("Account missing");
            var rows = db.query("SELECT encrypted_key FROM provisioning_key WHERE user_id=?", r -> r.getString(1), owner);
            if (!rows.isEmpty() && rows.get(0) != null) return decrypt(rows.get(0), owner);
            String key = ProvisioningApi.token();
            db.update("INSERT INTO provisioning_key(user_id,key_hash,encrypted_key) VALUES (?,?,?) ON CONFLICT(user_id) DO UPDATE SET key_hash=excluded.key_hash, encrypted_key=excluded.encrypted_key", owner, ProvisioningApi.hash(key), encrypt(key, owner));
            return key;
        } catch (Exception e) { throw new IllegalStateException("Account provisioning key unavailable", e); }
    }
}
