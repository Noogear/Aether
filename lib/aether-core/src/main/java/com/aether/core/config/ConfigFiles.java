package com.aether.core.config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Package-private filesystem primitives shared across {@link YamlSync}, {@link CompiledPackCache},
 * {@link ConfigDirectoryHandle}, and {@link LazyConfigDirectory} (single source of truth for
 * crash-safe atomic replacement and filesystem mtime-granularity cache guards).
 */
final class ConfigFiles {

    /** Guard window defending against 1-second mtime granularity filesystems on same-second equal-size edits. */
    static final long MTIME_GUARD_MILLIS = 2_000L;

    private ConfigFiles() {}

    static boolean isFreshFingerprint(
            long cachedMtime, long cachedSize, long diskMtime, long diskSize, long nowMillis
    ) {
        return cachedMtime == diskMtime
                && cachedSize == diskSize
                && (nowMillis - diskMtime) > MTIME_GUARD_MILLIS;
    }

    static void writeAtomic(Path target, byte[] bytes) throws IOException {
        Path parent = target.getParent();
        Path dir = parent != null ? parent : Path.of(".");
        Files.createDirectories(dir);
        Path tmp = Files.createTempFile(dir, "." + target.getFileName() + ".", ".tmp");
        try {
            Files.write(tmp, bytes);
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    static void writeAtomicUnchecked(Path target, byte[] bytes) {
        try {
            writeAtomic(target, bytes);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed writing file atomically: " + target, ex);
        }
    }

    static boolean deleteQuietly(Path file) {
        try {
            return Files.deleteIfExists(file);
        } catch (IOException ex) {
            return false;
        }
    }
}
