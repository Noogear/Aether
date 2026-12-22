package com.aether.gameplay.map;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link BlueMapHook} desired-state snapshot replay and cleanup lifecycle.
 */
final class BlueMapHookTest {

    @Test
    void blueMapHookReplaysDesiredSnapshotOnReloadAndCleansUpOnClose() {
        UUID worldId = UUID.randomUUID();
        List<String> backendOps = new ArrayList<>();
        BlueMapHook.Backend fakeBackend = new BlueMapHook.Backend() {
            boolean closed;
            @Override public boolean isAvailable() { return !closed; }
            @Override public void syncMarkerSet(UUID w, MapMarkerSetSpec s, Map<String, MapMarkerSpec> m) {
                backendOps.add("syncSet:" + s.id() + ":" + m.size());
            }
            @Override public void removeMarkerSet(UUID w, String setId) { backendOps.add("rmSet:" + setId); }
            @Override public void putMarker(UUID w, MapMarkerSetSpec s, MapMarkerSpec m) { backendOps.add("put:" + s.id() + ":" + m.id()); }
            @Override public void removeMarker(UUID w, String setId, String markerId) { backendOps.add("rm:" + setId + ":" + markerId); }
            @Override public void close() { closed = true; backendOps.add("close"); }
        };

        MapMarkerSpec.ShapeStyle style = new MapMarkerSpec.ShapeStyle(
                MapColor.ofRgb(0x00FFAA), MapColor.ofRgba(0x00FFAA, 0.25F), 2, false
        );
        try (BlueMapHook hook = new BlueMapHook(fakeBackend)) {
            assertTrue(hook.isAvailable());
            hook.defineMarkerSet(worldId, MapMarkerSetSpec.of("islands", "Skyblock Islands"));
            hook.putMarker(worldId, "islands", new MapMarkerSpec.PoiMarkerSpec("spawn", "Spawn", "Center", 0, 64, 0, null));
            hook.putMarker(worldId, "islands", MapMarkerSpec.ShapeMarkerSpec.rect("is_1", "Alice Island", null, -50, -50, 50, 50, 64.0F, style));
            hook.putMarker(worldId, "islands", MapMarkerSpec.ExtrudeMarkerSpec.rect("is_2", "Bob Island", null, 100, 100, 200, 200, 0.0F, 128.0F, style));

            assertEquals(1, hook.markerSetCount());
            assertEquals(3, hook.markerCount(worldId, "islands"));
            assertEquals(1, hook.snapshotAll().size());

            hook.removeMarker(worldId, "islands", "spawn");
            assertEquals(2, hook.markerCount(worldId, "islands"));

            List<String> replayed = new ArrayList<>();
            hook.attachBackend(new BlueMapHook.Backend() {
                @Override public boolean isAvailable() { return true; }
                @Override public void syncMarkerSet(UUID w, MapMarkerSetSpec s, Map<String, MapMarkerSpec> m) {
                    replayed.add(s.id() + ":" + m.size());
                }
                @Override public void removeMarkerSet(UUID w, String setId) {}
                @Override public void putMarker(UUID w, MapMarkerSetSpec s, MapMarkerSpec m) {}
                @Override public void removeMarker(UUID w, String setId, String markerId) {}
                @Override public void close() { backendOps.add("close-replayed"); }
            });
            assertEquals(List.of("islands:2"), replayed);

            hook.clearMarkerSet(worldId, "islands");
            assertEquals(0, hook.markerCount(worldId, "islands"));
        }
        assertFalse(fakeBackend.isAvailable());
        assertEquals("close-replayed", backendOps.getLast());
    }
}
