package com.aether.gameplay.common;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.exec.BackgroundIoExecutor;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;

/** Salted PBKDF2 password hashes executed on a bounded background lane. */
@ThreadSafe
public final class PasswordHash {
    public static final int DEFAULT_ITERATIONS = 100_000;
    private static final int MIN_ITERATIONS = 10_000;
    private static final int MAX_ITERATIONS = 1_000_000;
    private static final String ALGO_PREFIX = "pbkdf2-sha256:";
    private final SecureRandom random = new SecureRandom();
    private final BackgroundIoExecutor lane;

    public PasswordHash(BackgroundIoExecutor io) {
        lane = io.bulkhead("password", 2);
    }

    public CompletableFuture<String> hash(String password) {
        return hash(password, DEFAULT_ITERATIONS);
    }

    public CompletableFuture<String> hash(String password, int iterations) {
        if (iterations < MIN_ITERATIONS || iterations > MAX_ITERATIONS) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Iterations out of bounds: " + iterations));
        }
        if (password.isEmpty() || password.length() > 128) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Password length must be 1..128"));
        }
        return lane.supply(() -> {
            byte[] salt = new byte[16];
            random.nextBytes(salt);
            Base64.Encoder encoder = Base64.getEncoder();
            return ALGO_PREFIX + iterations + ":" + encoder.encodeToString(salt) + ":"
                    + encoder.encodeToString(derive(password, salt, iterations));
        });
    }

    public CompletableFuture<Boolean> verify(String password, String encoded) {
        if (password.isEmpty() || password.length() > 128 || !encoded.startsWith(ALGO_PREFIX)) {
            return CompletableFuture.completedFuture(false);
        }
        return lane.supply(() -> verifySync(password, encoded));
    }

    private static boolean verifySync(String password, String encoded) {
        String[] parts = encoded.substring(ALGO_PREFIX.length()).split(":", -1);
        if (parts.length != 3) return false;
        try {
            int iterations = Integer.parseInt(parts[0]);
            if (iterations < MIN_ITERATIONS || iterations > MAX_ITERATIONS) return false;
            byte[] salt = Base64.getDecoder().decode(parts[1]);
            byte[] expected = Base64.getDecoder().decode(parts[2]);
            return salt.length == 16 && expected.length == 32
                    && MessageDigest.isEqual(expected, derive(password, salt, iterations));
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static byte[] derive(String password, byte[] salt, int iterations) {
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, iterations, 256);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        } finally {
            spec.clearPassword();
        }
    }
}
