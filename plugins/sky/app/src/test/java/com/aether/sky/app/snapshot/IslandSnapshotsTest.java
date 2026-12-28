package com.aether.sky.app.snapshot;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class IslandSnapshotsTest {
    @Test void labelsNeverBecomePathsAndDoNotAffectOrdering() {
        String name = "1735278826000-10-backup_v1-02";
        assertTrue(IslandSnapshots.validName(name));
        assertTrue(IslandSnapshots.compareSnapshotNames(name, "1735278826000-3-backup") < 0);
        assertTrue(IslandSnapshots.compareSnapshotNames("1735278826001", name) < 0);
        assertFalse(IslandSnapshots.validName(name + "/../data"));
        assertFalse(IslandSnapshots.validName("1735278826000-1-" + "x".repeat(33)));
        assertFalse(IslandSnapshots.validName("1735278826000-11111111111-a"));
    }
}
