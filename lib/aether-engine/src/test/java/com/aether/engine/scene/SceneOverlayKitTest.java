package com.aether.engine.scene;

import com.aether.engine.world.ChunkTemplate;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

final class SceneOverlayKitTest {
    @Test
    void enclosedBlocksAreNotRenderedAndLargePreviewsAreBounded() {
        var builder = ChunkTemplate.builder(3, 3, 3, 0, 0, 0);
        for (int i = 0; i < 27; i++) builder.set(i % 3, i / 9, (i / 3) % 3, "minecraft:stone");
        var template = builder.build();
        int[] face = SceneOverlayKit.surface(template, 100);
        assertEquals(26, face.length);
        assertFalse(Arrays.stream(face).anyMatch(i -> i == 13));
        assertEquals(6, SceneOverlayKit.surface(template, 6).length);
        var large = ChunkTemplate.builder(5, 5, 5, 0, 0, 0);
        for (int y = 0; y < 5; y++) {
            for (int z = 0; z < 5; z++) {
                for (int x = 0; x < 5; x++) large.set(x, y, z, "minecraft:stone");
            }
        }
        int[] bounded = SceneOverlayKit.surface(large.build(), 10);
        assertTrue(bounded.length > 0 && bounded.length <= 10);
    }

    @Test
    void replacingOrRetiringAnOverlayInvalidatesAllLateHandles() {
        var slot = new SceneOverlayKit.Slot();
        var closed = new java.util.concurrent.atomic.AtomicInteger();
        var first = slot.replace();
        first.onClose(closed::incrementAndGet);
        var second = slot.replace();
        assertTrue(first.isClosed());
        assertThrows(IllegalStateException.class, () -> first.onClose(closed::incrementAndGet));
        assertFalse(second.isClosed());
        assertEquals(2, closed.get());
        second.onClose(closed::incrementAndGet);
        assertTrue(slot.owns(second));
        slot.clear();
        assertFalse(slot.owns(second));
        assertTrue(second.isClosed());
        var third = slot.replace();
        slot.close();
        assertTrue(third.isClosed());
        slot.close();
        assertEquals(3, closed.get());
        assertThrows(IllegalStateException.class, slot::replace);
    }
}
