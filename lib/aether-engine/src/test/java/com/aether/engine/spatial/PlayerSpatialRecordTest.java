package com.aether.engine.spatial;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class PlayerSpatialRecordTest {
    @Test
    void distanceSquaredAndResolveReflectUpdatedPoseAndSnapshotFallback() {
        UUID worldId = UUID.randomUUID();
        UUID playerId = UUID.randomUUID();
        PlayerSpatialRecord record = new PlayerSpatialRecord(playerId, null, null, worldId);
        assertTrue(Double.isNaN(record.distanceSquared2D(0, 0, null)));
        assertTrue(Double.isNaN(record.resolveX(null)));
        assertTrue(Double.isNaN(record.resolveZ(null)));

        record.updatePose(worldId, 10.0, 64.0, 20.0, 90.0F, 15.0F, true);
        assertEquals(10.0, record.resolveX(null), 1e-6);
        assertEquals(20.0, record.resolveZ(null), 1e-6);
        assertEquals(25.0, record.distanceSquared2D(13.0, 24.0, null), 1e-6);

        PlayerSpatialSnapshot snap = record.readSnapshot();
        assertEquals(10.0, snap.x(), 1e-6);
        assertEquals(20.0, snap.z(), 1e-6);

        record.disconnected = true;
        assertTrue(Double.isNaN(record.distanceSquared2D(13.0, 24.0, null)));
    }
}
