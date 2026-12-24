package com.aether.gameplay.common;

import com.aether.core.exec.BackgroundIoExecutor;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;

/** Salted PBKDF2 password hashes executed on a bounded background lane. */
public final class PasswordHash {
    private static final String PREFIX = "pbkdf2-sha256:600000:";
    private final SecureRandom random = new SecureRandom();
    private final BackgroundIoExecutor lane;

    public PasswordHash(BackgroundIoExecutor io) {
        lane = io.bulkhead("password", 2);
    }

    public CompletableFuture<String> hash(String password) {
        return lane.supply(() -> {
            byte[] salt = new byte[16];
            random.nextBytes(salt);
            Base64.Encoder encoder = Base64.getEncoder();
            return PREFIX + encoder.encodeToString(salt) + ":" + encoder.encodeToString(derive(password, salt));
        });
    }

    public CompletableFuture<Boolean> verify(String password, String encoded) {
        return lane.supply(() -> {
            if (!encoded.startsWith(PREFIX) || encoded.length() != PREFIX.length() + 69) return false;
            String[] parts = encoded.substring(PREFIX.length()).split(":", -1);
            if (parts.length != 2) return false;
            try {
                byte[] salt = Base64.getDecoder().decode(parts[0]);
                byte[] expected = Base64.getDecoder().decode(parts[1]);
                return salt.length == 16 && expected.length == 32 && MessageDigest.isEqual(expected, derive(password, salt));
            } catch (IllegalArgumentException invalid) {
                return false;
            }
        });
    }

    private static byte[] derive(String password, byte[] salt) {
        if (password.isEmpty() || password.length() > 128) throw new IllegalArgumentException("Password length must be 1..128");
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, 600_000, 256);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        } finally {
            spec.clearPassword();
        }
    }
}
