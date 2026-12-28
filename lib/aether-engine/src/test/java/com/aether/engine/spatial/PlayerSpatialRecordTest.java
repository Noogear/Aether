package com.aether.engine.spatial;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class PlayerSpatialRecordTest {
    @Test
    void snapshotsPublishOnePoseAndInputVersionAcrossWorldChanges() {
        UUID world = UUID.randomUUID(), nextWorld = UUID.randomUUID();
        var record = new PlayerSpatialRecord(UUID.randomUUID(), null, null, world);
        record.updatePose(world, 1, 2, 3, 90, 15, true);
        var first = record.readSnapshot();
        record.updateInput(PlayerPose.INPUT_JUMP, true);
        var second = record.readSnapshot();
        assertEquals(0, first.inputFlags());
        assertEquals(PlayerPose.INPUT_JUMP, second.inputFlags());
        assertEquals(1, second.jumpSeq());
        assertTrue(second.poseSeq() > first.poseSeq());
        record.updatePose(nextWorld, 20, 2, 30, 0, 0, false);
        var next = record.readSnapshot();
        assertEquals(nextWorld, next.worldId());
        assertEquals(20, next.x());
        assertTrue(next.poseSeq() > second.poseSeq());
    }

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

    @Test
    void reusablePoseFollowsItsCurrentReaderAndWorld() {
        var a = UUID.randomUUID();
        var b = UUID.randomUUID();
        var world = UUID.randomUUID();
        var other = UUID.randomUUID();
        var first = new PlayerSpatialRecord(a, null, null, world);
        var second = new PlayerSpatialRecord(b, null, null, world);
        var pose = new PlayerPose();
        first.updatePose(world, 1, 2, 3, 0, 0, true);
        assertTrue(first.readPose(pose));
        assertEquals(a, pose.playerId());
        second.updatePose(world, 2, 3, 4, 0, 0, true);
        assertTrue(second.readPose(pose));
        assertEquals(b, pose.playerId());
        second.updatePose(other, 3, 4, 5, 0, 0, true);
        assertTrue(second.readPose(pose));
        assertEquals(other, pose.worldId());
        assertEquals(3, pose.x());
    }

    @Test
    void descentHistoryIsLocalToTheWorld() {
        UUID world = UUID.randomUUID();
        var record = new PlayerSpatialRecord(UUID.randomUUID(), null, null, world);
        assertTrue(Double.isNaN(record.updatePose(world, 1, -80, 3, 0, 0, false)));
        assertEquals(-80, record.updatePose(UUID.fromString(world.toString()), 2, -82, 4, 0, 0, false));
        assertTrue(Double.isNaN(record.updatePose(UUID.randomUUID(), 0, -70, 0, 0, 0, false)));
    }

    @Test
    void queuedInitialPoseNeverOverwritesPacketsOrAReset() {
        UUID world = UUID.randomUUID();
        var rec = new PlayerSpatialRecord(UUID.randomUUID(), null, null, world);
        assertTrue(rec.seedPose(world, 1, 2, 3, 0, 0, true));
        rec.updatePose(world, 4, 5, 6, 0, 0, true);
        rec.updateInput(PlayerPose.INPUT_JUMP, true);
        assertFalse(rec.seedPose(world, 7, 8, 9, 0, 0, true));
        assertEquals(4, rec.readSnapshot().x());
        assertEquals(1, rec.readSnapshot().jumpSeq());
        rec.resetWorld(world);
        assertFalse(rec.seedPose(world, 7, 8, 9, 0, 0, true));
        assertNull(rec.readSnapshot());
        rec.updatePose(world, 10, 5, 6, 0, 0, true);
        assertEquals(10, rec.readSnapshot().x());
    }
}
