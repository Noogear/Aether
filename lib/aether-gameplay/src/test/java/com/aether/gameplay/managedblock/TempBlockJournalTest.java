package com.aether.gameplay.managedblock;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.spatial.PackedPos;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Verifies {@link TempBlockJournal} round-trip serialization, CRC32 corruption/truncation
 * handling, empty-journal deletion, and coalesced single-flight async flushing.
 */
final class TempBlockJournalTest {

    @Test
    void roundTripEmptyDeleteAndCorruptionSafety(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("temp-blocks.bin");
        UUID worldA = UUID.randomUUID();
        UUID worldB = UUID.randomUUID();
        List<TempBlockJournal.SavedBlock> entries = List.of(
                new TempBlockJournal.SavedBlock(worldA, PackedPos.packBlock(12, 64, -8), "minecraft:stone"),
                new TempBlockJournal.SavedBlock(worldB, PackedPos.packBlock(-5, 100, 3), "minecraft:glass")
        );

        TempBlockJournal.write(file, entries);
        assertTrue(Files.exists(file));
        assertEquals(entries, TempBlockJournal.read(file));

        // Flip a byte in payload
        byte[] bytes = Files.readAllBytes(file);
        bytes[10] ^= 0x01;
        Files.write(file, bytes);
        assertThrows(IllegalStateException.class, () -> TempBlockJournal.read(file));

        // Truncated file
        byte[] truncated = new byte[Math.max(1, bytes.length - 7)];
        System.arraycopy(bytes, 0, truncated, 0, truncated.length);
        Files.write(file, truncated);
        assertThrows(IllegalStateException.class, () -> TempBlockJournal.read(file));

        var journal = new TempBlockJournal(null, file, List::of);
        assertThrows(IllegalStateException.class, () -> journal.recoverFromDisk((world, entry) -> {}, () -> {}));
        journal.closeAndFlush();
        org.junit.jupiter.api.Assertions.assertArrayEquals(truncated, Files.readAllBytes(file));

        // Writing empty list removes the journal file
        TempBlockJournal.write(file, List.of());
        assertFalse(Files.exists(file));
    }

    @Test
    void coalescedAsyncFlushAlwaysPersistsLatestSnapshot(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("temp-blocks.bin");
        UUID worldId = UUID.randomUUID();
        var live = new AtomicReference<>(List.of(new TempBlockJournal.SavedBlock(
                worldId, PackedPos.packBlock(0, 64, 0), "minecraft:stone")));
        var captured = new CompletableFuture<Void>();
        var release = new CompletableFuture<Void>();
        var snapshots = new AtomicInteger();
        TempBlockJournal journal;
        try (BackgroundIoExecutor io = new BackgroundIoExecutor("journal-test", 2)) {
            journal = new TempBlockJournal(io, file, () -> {
                var snapshot = live.get();
                if (snapshots.incrementAndGet() == 1) {
                    captured.complete(null);
                    release.join();
                }
                return snapshot;
            });
            journal.scheduleFlush();
            try {
                captured.get(5, TimeUnit.SECONDS);
                for (int i = 1; i < 20; i++) {
                    live.set(List.of(new TempBlockJournal.SavedBlock(
                            worldId, PackedPos.packBlock(i, 64, i), "minecraft:stone")));
                    journal.scheduleFlush();
                }
            } finally {
                release.complete(null);
            }
        }
        assertEquals(2, snapshots.get());
        assertEquals(live.get(), TempBlockJournal.read(file));
        journal.closeAndFlush();
        assertFalse(Files.exists(file));
    }
}
