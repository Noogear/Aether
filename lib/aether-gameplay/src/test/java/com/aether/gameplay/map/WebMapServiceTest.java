package com.aether.gameplay.map;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link WebMapService} desired-state snapshot replay, backend swapping, and cleanup lifecycle.
 */
final class WebMapServiceTest {

    @Test
    void webMapServiceReplaysDesiredSnapshotOnInstallAndDetachesCleanly() {
        UUID worldId = UUID.randomUUID();
        List<String> backendOps = new ArrayList<>();
        WebMapService.Backend fakeBackend = new WebMapService.Backend() {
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
        try (WebMapService service = new WebMapService(fakeBackend)) {
            assertTrue(service.isAvailable());
            service.defineMarkerSet(worldId, MapMarkerSetSpec.of("islands", "Skyblock Islands"));
            service.putMarker(worldId, "islands", new MapMarkerSpec.PoiMarkerSpec("spawn", "Spawn", "Center", 0, 64, 0, null));
            service.putMarker(worldId, "islands", MapMarkerSpec.ShapeMarkerSpec.rect("is_1", "Alice Island", null, -50, -50, 50, 50, 64.0F, style));
            service.putMarker(worldId, "islands", MapMarkerSpec.ExtrudeMarkerSpec.rect("is_2", "Bob Island", null, 100, 100, 200, 200, 0.0F, 128.0F, style));

            assertEquals(1, service.markerSetCount());
            assertEquals(3, service.markerCount(worldId, "islands"));
            assertEquals(1, service.snapshotAll().size());

            service.removeMarker(worldId, "islands", "spawn");
            assertEquals(2, service.markerCount(worldId, "islands"));

            List<String> replayed = new ArrayList<>();
            var reg = service.installBackend(new WebMapService.Backend() {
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

            service.clearMarkerSet(worldId, "islands");
            assertEquals(0, service.markerCount(worldId, "islands"));

            reg.close();
            assertFalse(service.isAvailable());
        }
        assertFalse(fakeBackend.isAvailable());
        assertEquals("close-replayed", backendOps.getLast());
    }

    @Test void polygonCoordinatesCannotBeMutatedThroughSharedSnapshots() {
        var color = MapColor.ofRgb(0x008800);
        var style = new MapMarkerSpec.ShapeStyle(color, color, 1, false);
        var flat = MapMarkerSpec.ShapeMarkerSpec.rect("a", "land", null, -16, 0, 16, 32, 64, style);
        var solid = MapMarkerSpec.ExtrudeMarkerSpec.rect("a", "land", null, -16, 0, 16, 32, -64, 320, style);
        flat.xs()[0] = 500;
        flat.zs()[0] = 500;
        solid.xs()[0] = 500;
        solid.zs()[0] = 500;
        assertEquals(-16, flat.xs()[0]);
        assertEquals(0, flat.zs()[0]);
        assertEquals(-16, solid.xs()[0]);
        assertEquals(0, solid.zs()[0]);
    }

    @Test void nonFinitePoiPolygonAndAltitudeInputsAreRejected() {
        var color = MapColor.ofRgb(0x008800);
        var style = new MapMarkerSpec.ShapeStyle(color, color, 1, false);
        for (var invalid : new float[]{Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY}) {
            assertThrows(IllegalArgumentException.class, () ->
                    new MapMarkerSpec.PoiMarkerSpec("a", "a", null, invalid, 0, 0, null));
            assertThrows(IllegalArgumentException.class, () ->
                    new MapMarkerSpec.PoiMarkerSpec("a", "a", null, 0, invalid, 0, null));
            assertThrows(IllegalArgumentException.class, () ->
                    new MapMarkerSpec.PoiMarkerSpec("a", "a", null, 0, 0, invalid, null));
            assertThrows(IllegalArgumentException.class, () ->
                    MapMarkerSpec.ShapeMarkerSpec.rect("a", "a", null, 0, 1, 2, 3, invalid, style));
            assertThrows(IllegalArgumentException.class, () ->
                    MapMarkerSpec.ShapeMarkerSpec.rect("a", "a", null, 0, invalid, 2, 3, 0, style));
            assertThrows(IllegalArgumentException.class, () ->
                    MapMarkerSpec.ExtrudeMarkerSpec.rect("a", "a", null, invalid, 1, 2, 3, -1, 1, style));
            assertThrows(IllegalArgumentException.class, () ->
                    MapMarkerSpec.ExtrudeMarkerSpec.rect("a", "a", null, 0, 1, 2, 3, invalid, 1, style));
            assertThrows(IllegalArgumentException.class, () ->
                    MapMarkerSpec.ExtrudeMarkerSpec.rect("a", "a", null, 0, 1, 2, 3, -1, invalid, style));
        }
    }
}
