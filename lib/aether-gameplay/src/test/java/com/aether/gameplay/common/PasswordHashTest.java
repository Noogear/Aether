package com.aether.gameplay.common;

import com.aether.core.exec.BackgroundIoExecutor;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class PasswordHashTest {
    @Test
    void independentSaltsAndFailClosedVerification() {
        try (var io = new BackgroundIoExecutor("hash-test", 2)) {
            var service = new PasswordHash(io);
            String hash = service.hash("test").join();
            assertNotEquals(hash, service.hash("test").join());
            assertTrue(service.verify("test", hash).join());
            assertFalse(service.verify("other", hash).join());
            assertFalse(service.verify("test", hash.substring(2)).join());
            assertFalse(service.verify("", hash).join());
            assertFalse(service.verify("a".repeat(200), hash).join());
            assertTrue(hash.startsWith("pbkdf2-sha256:100000:"));
        }
    }
}
