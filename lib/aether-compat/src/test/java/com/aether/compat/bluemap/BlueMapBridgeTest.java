package com.aether.compat.bluemap;

import com.aether.gameplay.map.MapColor;
import com.aether.gameplay.map.MapMarkerSetSpec;
import com.aether.gameplay.map.MapMarkerSpec;
import com.aether.gameplay.map.WebMapService;
import de.bluecolored.bluemap.api.BlueMapAPI;
import de.bluecolored.bluemap.api.BlueMapMap;
import de.bluecolored.bluemap.api.BlueMapWorld;
import de.bluecolored.bluemap.api.RenderManager;
import de.bluecolored.bluemap.api.WebApp;
import de.bluecolored.bluemap.api.markers.ExtrudeMarker;
import de.bluecolored.bluemap.api.markers.MarkerSet;
import de.bluecolored.bluemap.api.markers.POIMarker;
import de.bluecolored.bluemap.api.plugin.Plugin;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

final class BlueMapBridgeTest {
    private static final UUID WORLD = UUID.randomUUID();
    private static final String SET = "islands";

    @Test void replayUsesLatestStateAndRetiredCallbacksCannotReplaceTheActiveLayer() {
        var queue = new ArrayList<Runnable>();
        try (var service = new WebMapService()) {
            var bridge = new BlueMapBridge(service, queue::add);
            var handle = service.installBackend(bridge, false);
            var previous = new Provider();
            var current = new Provider();
            bridge.handleEnable(previous);
            service.defineMarkerSet(WORLD, MapMarkerSetSpec.of(SET, "Islands"));
            service.putMarker(WORLD, SET, poi("First"));
            bridge.handleDisable(previous);
            bridge.handleEnable(current);
            service.putMarker(WORLD, SET, poi("Second"));
            assertFalse(service.isAvailable());
            queue.removeLast().run();
            queue.removeFirst().run();
            assertTrue(service.isAvailable());
            assertTrue(previous.front.isEmpty());
            assertSame(current.front.get(SET), current.side.get(SET));
            var marker = assertInstanceOf(POIMarker.class, current.front.get(SET).get("spawn"));
            assertEquals("Second", marker.getLabel());
            assertEquals("A &lt; B &amp; C", marker.getDetail());
            var style = new MapMarkerSpec.ShapeStyle(MapColor.ofRgb(0), MapColor.ofRgba(0x123456, 0.3F), 2, false);
            service.putMarker(WORLD, SET, MapMarkerSpec.ExtrudeMarkerSpec.rect(
                    "area", "Land", null, -32, 0, 0, 32, -64, 320, style));
            assertInstanceOf(ExtrudeMarker.class, current.side.get(SET).get("area"));
            service.removeMarker(WORLD, SET, "spawn");
            assertNull(current.side.get(SET).get("spawn"));
            handle.close();
            assertTrue(current.front.isEmpty());
            assertTrue(current.side.isEmpty());
        }
    }

    @Test void reloadDetachesOldLayersAndClosingBeforeReplayDoesNotRepublish() {
        var queue = new ArrayList<Runnable>();
        try (var service = new WebMapService()) {
            var bridge = new BlueMapBridge(service, queue::add);
            var handle = service.installBackend(bridge, false);
            var api = new Provider();
            bridge.handleEnable(api);
            queue.removeFirst().run();
            service.defineMarkerSet(WORLD, MapMarkerSetSpec.of(SET, "Islands"));
            assertTrue(api.front.containsKey(SET));
            bridge.handleDisable(api);
            assertTrue(api.front.isEmpty());
            bridge.handleEnable(api);
            handle.close();
            queue.removeFirst().run();
            assertTrue(api.front.isEmpty());
            assertFalse(service.isAvailable());
        }
    }

    @Test void staleDisableAndPostCloseEnableCannotChangeTheFinalState() {
        try (var service = new WebMapService()) {
            var queue = new ArrayList<Runnable>();
            var bridge = new BlueMapBridge(service, queue::add);
            var old = new Provider();
            var active = new Provider();
            service.installBackend(bridge, false);
            service.defineMarkerSet(WORLD, MapMarkerSetSpec.of(SET, "Sky"));
            bridge.handleEnable(old);
            bridge.handleEnable(active);
            bridge.handleDisable(old);
            queue.removeFirst().run();
            queue.removeFirst().run();
            assertTrue(service.isAvailable());
            assertTrue(active.front.containsKey(SET));
            bridge.close();
            bridge.handleEnable(active);
            bridge.handleDisable(active);
            assertFalse(service.isAvailable());
            assertTrue(queue.isEmpty());
            assertTrue(active.front.isEmpty());
        }
    }

    private static MapMarkerSpec poi(String label) {
        return new MapMarkerSpec.PoiMarkerSpec("spawn", label, "A < B & C", 0, 80, 0, null);
    }

    private static final class Provider extends BlueMapAPI {
        final Map<String, MarkerSet> front = new HashMap<>();
        final Map<String, MarkerSet> side = new HashMap<>();
        final List<BlueMapMap> maps = List.of(stub(BlueMapMap.class, "getMarkerSets", front),
                stub(BlueMapMap.class, "getMarkerSets", side));
        final BlueMapWorld world = stub(BlueMapWorld.class, "getMaps", maps);

        @Override public RenderManager getRenderManager() { throw new UnsupportedOperationException(); }
        @Override public WebApp getWebApp() { throw new UnsupportedOperationException(); }
        @Override public Plugin getPlugin() { throw new UnsupportedOperationException(); }
        @Override public Collection<BlueMapMap> getMaps() { return maps; }
        @Override public Collection<BlueMapWorld> getWorlds() { return List.of(world); }
        @Override public Optional<BlueMapWorld> getWorld(Object id) { return WORLD.equals(id) ? Optional.of(world) : Optional.empty(); }
        @Override public Optional<BlueMapMap> getMap(String id) { return Optional.empty(); }
        @Override public String getBlueMapVersion() { return "test"; }

        private static <T> T stub(Class<T> type, String method, Object result) {
            return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (self, actual, args) -> {
                if (method.equals(actual.getName())) return result;
                throw new AssertionError(actual.getName());
            }));
        }
    }
}
