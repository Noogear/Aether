package com.aether.core.io;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Objects;

/**
 * Single source of truth for crash-safe atomic file writes (temp-file creation + {@code ATOMIC_MOVE}
 * with fallback to {@code REPLACE_EXISTING}) shared across YAML sync, compiled binary pack caches,
 * and LZ4 chunk templates.
 */
public final class AtomicFiles {

    private AtomicFiles() {}

    /** Atomically writes {@code bytes} to {@code target}, cleaning up any temporary file on failure. */
    public static void writeAtomic(Path target, byte[] bytes) throws IOException {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(bytes, "bytes");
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

    /** Unchecked variant of {@link #writeAtomic(Path, byte[])} wrapping {@link IOException} in {@link UncheckedIOException}. */
    public static void writeAtomicUnchecked(Path target, byte[] bytes) {
        try {
            writeAtomic(target, bytes);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed writing file atomically: " + target, ex);
        }
    }

    /** Deletes {@code file} if present without throwing on transient I/O errors. */
    public static boolean deleteQuietly(Path file) {
        Objects.requireNonNull(file, "file");
        try {
            return Files.deleteIfExists(file);
        } catch (IOException ex) {
            return false;
        }
    }
}
