package com.aether.engine.scene;

import com.aether.core.spatial.PackedPos;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

final class SceneSpatialIndexTest {
    @Test
    void petAndDecorRangesStayInTheLocalGrid() {
        var world = UUID.randomUUID();
        var scenes = new SceneSpatialIndex<String>();
        scenes.add(world, PackedPos.packChunk(6, 0), 96, "decor");
        scenes.add(world, PackedPos.packChunk(-8, 0), 128, "pet");
        scenes.add(world, PackedPos.packChunk(-20, 0), 128, "far");
        assertNull(scenes.longRangeOf(world));
        var nearby = new HashSet<String>();
        scenes.forEachRingBucket(world, 0, 0, (key, values) -> {
            nearby.addAll(values);
            return true;
        });
        assertEquals(Set.of("decor", "pet"), nearby);
        long remote = PackedPos.packChunk(15, 0);
        scenes.add(world, remote, 256, "landmark");
        assertEquals(Set.of("landmark"), scenes.longRangeOf(world));
        scenes.remove(world, remote, 256, "landmark");
        assertNull(scenes.longRangeOf(world));
    }
}
