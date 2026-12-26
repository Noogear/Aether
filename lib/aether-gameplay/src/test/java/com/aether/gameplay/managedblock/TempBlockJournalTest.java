package com.aether.gameplay.managedblock;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.spatial.PackedPos;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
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

        var journal = new TempBlockJournal(null, file);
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
        AtomicReference<List<TempBlockJournal.SavedBlock>> live = new AtomicReference<>(List.of());

        try (BackgroundIoExecutor io = new BackgroundIoExecutor("journal-test", 2)) {
            TempBlockJournal journal = new TempBlockJournal(io, file);
            for (int i = 0; i < 20; i++) {
                live.set(List.of(new TempBlockJournal.SavedBlock(
                        worldId, PackedPos.packBlock(i, 64, i), "minecraft:stone"
                )));
                journal.scheduleFlush(live::get);
            }
            io.run(() -> {}).get(5, TimeUnit.SECONDS);
            // Allow follow-up drain loop if scheduled right after prior submit
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (System.nanoTime() < deadline) {
                List<TempBlockJournal.SavedBlock> read = TempBlockJournal.read(file);
                if (read.size() == 1 && read.getFirst().x() == 19) {
                    break;
                }
                Thread.onSpinWait();
            }
            List<TempBlockJournal.SavedBlock> persisted = TempBlockJournal.read(file);
            assertEquals(1, persisted.size());
            assertEquals(19, persisted.getFirst().x());
            assertEquals(19, persisted.getFirst().z());
            journal.closeAndFlush();
            assertFalse(Files.exists(file));
        }
    }
}
