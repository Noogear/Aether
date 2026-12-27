package com.aether.sky.app.snapshot;

import com.aether.sky.api.IslandSpot;
import com.aether.sky.app.storage.IslandSpotCodec;
import org.bukkit.entity.EntityType;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class SnapshotEntityTest {
    @Test
    void originalColumnsHaveNoEntitySectionAndCorruptCountsAreRejected() throws IOException {
        try (var in = new DataInputStream(new ByteArrayInputStream(new byte[0]))) {
            assertTrue(SnapshotEntity.read(in, "world", 0, 0).isEmpty());
        }
        try (var in = new DataInputStream(new ByteArrayInputStream(new byte[]{0, 1, 0, 1}))) {
            assertThrows(IOException.class, () -> SnapshotEntity.read(in, "world", 0, 0));
        }
    }

    @Test
    void rejectForeignOrMisplacedEntitiesBeforeDecodingPayload() throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeInt(1);
            IslandSpotCodec.writeSpot(out, new IslandSpot("world", -0.1, 64, 2, 0, 0));
            out.writeInt(1);
            out.writeByte(0);
        }
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            assertThrows(IOException.class, () -> SnapshotEntity.read(in, "world", 0, 0));
        }
    }

    @Test
    void spotRoundTripPreservesFacingAndRejectsNonFiniteInput() throws IOException {
        var spot = new IslandSpot("aethersky:sky_end", -10.5, 64.25, 8, 90, -10);
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            IslandSpotCodec.writeSpot(out, spot);
        }
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            assertEquals(spot, IslandSpotCodec.readSpot(in));
        }
        assertThrows(IllegalArgumentException.class, () -> new IslandSpot("w", Double.NaN, 0, 0, 0, 0));
    }

    @Test
    void eligibleTypeMatchesSnapshotRulesAcrossPaper263Types() {
        assertFalse(SnapshotEntity.eligibleType(EntityType.PLAYER));
        assertFalse(SnapshotEntity.eligibleType(EntityType.ITEM));
        assertFalse(SnapshotEntity.eligibleType(EntityType.ARROW));
        assertFalse(SnapshotEntity.eligibleType(EntityType.SPLASH_POTION));
        assertFalse(SnapshotEntity.eligibleType(EntityType.LINGERING_POTION));
        assertFalse(SnapshotEntity.eligibleType(EntityType.WIND_CHARGE));
        assertFalse(SnapshotEntity.eligibleType(EntityType.BREEZE_WIND_CHARGE));
        assertFalse(SnapshotEntity.eligibleType(EntityType.ENDER_DRAGON));

        assertTrue(SnapshotEntity.eligibleType(EntityType.VILLAGER));
        assertTrue(SnapshotEntity.eligibleType(EntityType.ARMOR_STAND));
        assertTrue(SnapshotEntity.eligibleType(EntityType.OAK_CHEST_BOAT));
        assertTrue(SnapshotEntity.eligibleType(EntityType.EXPERIENCE_ORB));
    }
}
