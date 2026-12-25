package com.aether.gameplay.managedblock;

import com.aether.core.spatial.PackedPos;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link TempBlockWal} append-only framing, CRC32 truncation/corruption recovery,
 * compaction thresholds, and empty-compaction cleanup.
 */
final class TempBlockWalTest {

    @Test
    void appendReplayAndCompactionPreserveLatestState(@TempDir Path dir) {
        Path walFile = dir.resolve("temp-blocks.wal");
        UUID worldA = UUID.randomUUID();
        UUID worldB = UUID.randomUUID();
        long p1 = PackedPos.packBlock(10, 64, 20);
        long p2 = PackedPos.packBlock(-5, 70, 33);

        try (TempBlockWal wal = new TempBlockWal(walFile)) {
            wal.appendPut(worldA, p1, "minecraft:stone");
            wal.appendPut(worldB, p2, "minecraft:oak_planks[facing=north]");
            wal.appendRemove(worldA, p1);
            assertEquals(3, wal.appendedRecordCount());

            List<TempBlockWal.SavedBlock> replayed = TempBlockWal.replay(walFile);
            assertEquals(1, replayed.size());
            assertEquals(worldB, replayed.getFirst().worldId());
            assertEquals(p2, replayed.getFirst().packedPos());
            assertEquals(-5, replayed.getFirst().x());
            assertEquals(70, replayed.getFirst().y());
            assertEquals(33, replayed.getFirst().z());
            assertEquals("minecraft:oak_planks[facing=north]", replayed.getFirst().blockData());

            wal.compact(replayed);
            assertEquals(1, wal.appendedRecordCount());
            assertEquals(replayed, TempBlockWal.replay(walFile));

            wal.compact(List.of());
            assertEquals(0, wal.appendedRecordCount());
            assertFalse(Files.exists(walFile));
        }
    }

    @Test
    void replayStopsCleanlyAtTruncatedTailOrBitFlip(@TempDir Path dir) throws Exception {
        Path walFile = dir.resolve("corrupt.wal");
        UUID worldId = UUID.randomUUID();
        long p1 = PackedPos.packBlock(1, 64, 1);
        long p2 = PackedPos.packBlock(2, 64, 2);

        try (TempBlockWal wal = new TempBlockWal(walFile)) {
            wal.appendPut(worldId, p1, "minecraft:stone");
            wal.appendPut(worldId, p2, "minecraft:glass");
        }
        byte[] intact = Files.readAllBytes(walFile);

        // Truncate inside second frame -> recovers only first frame
        Path truncated = dir.resolve("truncated.wal");
        byte[] cut = new byte[intact.length - 5];
        System.arraycopy(intact, 0, cut, 0, cut.length);
        Files.write(truncated, cut, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        List<TempBlockWal.SavedBlock> fromTruncated = TempBlockWal.replay(truncated);
        assertEquals(1, fromTruncated.size());
        assertEquals(p1, fromTruncated.getFirst().packedPos());

        // Flip a single byte inside second frame payload -> CRC mismatch stops cleanly after frame 1
        byte[] flipped = intact.clone();
        flipped[intact.length - 6] ^= 0x55;
        Files.write(walFile, flipped, StandardOpenOption.TRUNCATE_EXISTING);
        List<TempBlockWal.SavedBlock> fromFlipped = TempBlockWal.replay(walFile);
        assertEquals(1, fromFlipped.size());
        assertEquals("minecraft:stone", fromFlipped.getFirst().blockData());
    }

    @Test
    void highCardinalityAppendTriggersBloatCompactionThreshold(@TempDir Path dir) {
        Path walFile = dir.resolve("scale.wal");
        UUID worldId = UUID.randomUUID();
        try (TempBlockWal wal = new TempBlockWal(walFile)) {
            long first = PackedPos.packBlock(0, 64, 0);
            for (int i = 0; i < 100; i++) {
                wal.appendPut(worldId, first, "minecraft:stone");
                wal.appendRemove(worldId, first);
            }
            assertTrue(wal.needsCompaction(0));
            List<TempBlockWal.SavedBlock> live = new ArrayList<>();
            long keepPos = PackedPos.packBlock(12, 64, -9);
            live.add(new TempBlockWal.SavedBlock(worldId, keepPos, "minecraft:dirt"));
            wal.compact(live);
            assertFalse(wal.needsCompaction(1));
            assertEquals(live, TempBlockWal.replay(walFile));
        }
    }
}
