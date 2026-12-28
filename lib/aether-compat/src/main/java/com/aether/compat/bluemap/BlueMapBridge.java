package com.aether.compat.bluemap;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.gameplay.map.MapColor;
import com.aether.gameplay.map.MapMarkerSetSpec;
import com.aether.gameplay.map.MapMarkerSpec;
import com.aether.gameplay.map.WebMapService;
import com.flowpowered.math.vector.Vector2d;
import com.google.common.html.HtmlEscapers;
import de.bluecolored.bluemap.api.BlueMapAPI;
import de.bluecolored.bluemap.api.BlueMapMap;
import de.bluecolored.bluemap.api.markers.ExtrudeMarker;
import de.bluecolored.bluemap.api.markers.Marker;
import de.bluecolored.bluemap.api.markers.MarkerSet;
import de.bluecolored.bluemap.api.markers.POIMarker;
import de.bluecolored.bluemap.api.markers.ShapeMarker;
import de.bluecolored.bluemap.api.math.Color;
import de.bluecolored.bluemap.api.math.Shape;
import org.jspecify.annotations.Nullable;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Package-private BlueMap bridge replaying desired-state marker snapshots asynchronously
 * without invoking Bukkit world APIs off-thread.
 */
@ThreadSafe
final class BlueMapBridge implements WebMapService.Backend {

    private sealed interface State permits Status, Generation {}
    private enum Status implements State { INACTIVE, CLOSED }
    private record Generation(BlueMapAPI api) implements State {}

    private record Attached(String id, MarkerSet set, List<BlueMapMap> maps) {
        void detach() {
            for (var map : maps) map.getMarkerSets().remove(id, set);
        }
    }

    private final WebMapService service;
    private final Executor executor;
    private final Consumer<BlueMapAPI> enableListener = this::handleEnable;
    private final Consumer<BlueMapAPI> disableListener = this::handleDisable;
    private final Map<UUID, Map<String, Attached>> layers = new HashMap<>();
    private final AtomicReference<State> requested = new AtomicReference<>(Status.INACTIVE);
    private volatile @Nullable Generation ready;

    BlueMapBridge(WebMapService service, Executor executor) {
        this.service = service;
        this.executor = executor;
    }

    static Registration install(WebMapService service, Executor executor) {
        var bridge = new BlueMapBridge(service, executor);
        var handle = service.installBackend(bridge, false);
        try {
            if (bridge.requested.get() != Status.CLOSED) {
                BlueMapAPI.onDisable(bridge.disableListener);
                // onEnable immediately invokes the callback if a provider is already running.
                BlueMapAPI.onEnable(bridge.enableListener);
                if (bridge.requested.get() == Status.CLOSED) bridge.unregister();
            }
            return handle;
        } catch (RuntimeException | Error failure) {
            handle.close();
            throw failure;
        }
    }

    @Override public boolean isAvailable() {
        return ready == requested.get();
    }

    @Override
    public synchronized void syncMarkerSet(UUID world, MapMarkerSetSpec spec, Map<String, MapMarkerSpec> markers) {
        var provider = ready;
        if (provider == null || !isAvailable()) return;
        attach(provider, world, spec, markers);
    }

    @Override public synchronized void removeMarkerSet(UUID world, String id) {
        var sets = layers.get(world);
        if (sets == null) return;
        var previous = sets.remove(id);
        if (previous != null) previous.detach();
        if (sets.isEmpty()) layers.remove(world);
    }

    @Override public synchronized void putMarker(UUID world, MapMarkerSetSpec spec, MapMarkerSpec marker) {
        var provider = ready;
        if (provider == null || !isAvailable()) return;
        var layer = layers.getOrDefault(world, Map.of()).get(spec.id());
        if (layer == null) layer = attach(provider, world, spec, Map.of());
        if (layer != null) layer.set.put(marker.id(), toBlueMapMarker(marker));
    }

    @Override public synchronized void removeMarker(UUID world, String setId, String markerId) {
        var layer = layers.getOrDefault(world, Map.of()).get(setId);
        if (layer != null) layer.set.remove(markerId);
    }

    @Override public void close() {
        if (requested.getAndSet(Status.CLOSED) == Status.CLOSED) return;
        unregister();
        detach();
    }

    private void unregister() {
        BlueMapAPI.unregisterListener(enableListener);
        BlueMapAPI.unregisterListener(disableListener);
    }

    void handleEnable(BlueMapAPI api) {
        var next = new Generation(api);
        if (requested.getAndUpdate(state -> state == Status.CLOSED ? state : next) == Status.CLOSED) return;
        try {
            executor.execute(() -> replay(next));
        } catch (RuntimeException | Error failure) {
            if (requested.compareAndSet(next, Status.INACTIVE)) detachInactive();
            throw failure;
        }
    }

    void handleDisable(BlueMapAPI api) {
        if (requested.get() instanceof Generation current && current.api == api
                && requested.compareAndSet(current, Status.INACTIVE)) detachInactive();
    }

    private synchronized void detachInactive() {
        if (requested.get() == Status.INACTIVE) detach();
    }

    // A mutation before this snapshot is already included. Later mutations serialize behind replay.
    private synchronized void replay(Generation next) {
        if (requested.get() != next) return;
        detach();
        for (var snap : service.snapshotAll()) {
            if (requested.get() != next) return;
            attach(next, snap.worldId(), snap.spec(), snap.markers());
        }
        if (requested.get() == next) ready = next;
    }

    private synchronized void detach() {
        ready = null;
        for (var sets : layers.values()) {
            for (var layer : sets.values()) layer.detach();
        }
        layers.clear();
    }

    private @Nullable Attached attach(Generation generation, UUID worldId, MapMarkerSetSpec spec,
                                      Map<String, MapMarkerSpec> markers) {
        var world = generation.api.getWorld(worldId).orElse(null);
        if (world == null || world.getMaps().isEmpty()) return null;
        var set = toMarkerSet(spec);
        for (MapMarkerSpec marker : markers.values()) {
            if (generation != requested.get()) return null;
            set.put(marker.id(), toBlueMapMarker(marker));
        }
        if (requested.get() != generation) return null;
        var layer = new Attached(spec.id(), set, List.copyOf(world.getMaps()));
        removeMarkerSet(worldId, spec.id());
        layers.computeIfAbsent(worldId, ignored -> new HashMap<>()).put(spec.id(), layer);
        for (var map : layer.maps) map.getMarkerSets().put(layer.id, layer.set);
        return layer;
    }

    private static MarkerSet toMarkerSet(MapMarkerSetSpec spec) {
        return MarkerSet.builder()
                .label(spec.label())
                .toggleable(spec.toggleable())
                .defaultHidden(spec.defaultHidden())
                .sorting(spec.sorting())
                .build();
    }

    private static Marker toBlueMapMarker(MapMarkerSpec spec) {
        return switch (spec) {
            case MapMarkerSpec.PoiMarkerSpec poi -> buildPoi(poi);
            case MapMarkerSpec.ShapeMarkerSpec shape -> buildShape(shape);
            case MapMarkerSpec.ExtrudeMarkerSpec ext -> buildExtrude(ext);
        };
    }

    private static POIMarker buildPoi(MapMarkerSpec.PoiMarkerSpec poi) {
        POIMarker.Builder builder = POIMarker.builder()
                .label(poi.label())
                .position(poi.x(), poi.y(), poi.z());
        if (poi.detail() != null) builder.detail(HtmlEscapers.htmlEscaper().escape(poi.detail()));
        if (poi.iconAddress() != null) builder.icon(poi.iconAddress(), 0, 0);
        return builder.build();
    }

    private static ShapeMarker buildShape(MapMarkerSpec.ShapeMarkerSpec spec) {
        ShapeMarker.Builder builder = ShapeMarker.builder()
                .label(spec.label())
                .shape(toPolygon(spec.xs(), spec.zs()), spec.y())
                .centerPosition()
                .lineColor(toColor(spec.style().lineColor()))
                .fillColor(toColor(spec.style().fillColor()))
                .lineWidth(spec.style().lineWidth())
                .depthTestEnabled(spec.style().depthTest());
        if (spec.detail() != null) builder.detail(HtmlEscapers.htmlEscaper().escape(spec.detail()));
        return builder.build();
    }

    private static ExtrudeMarker buildExtrude(MapMarkerSpec.ExtrudeMarkerSpec spec) {
        ExtrudeMarker.Builder builder = ExtrudeMarker.builder()
                .label(spec.label())
                .shape(toPolygon(spec.xs(), spec.zs()), spec.minY(), spec.maxY())
                .centerPosition()
                .lineColor(toColor(spec.style().lineColor()))
                .fillColor(toColor(spec.style().fillColor()))
                .lineWidth(spec.style().lineWidth())
                .depthTestEnabled(spec.style().depthTest());
        if (spec.detail() != null) builder.detail(HtmlEscapers.htmlEscaper().escape(spec.detail()));
        return builder.build();
    }

    private static Shape toPolygon(double[] xs, double[] zs) {
        Vector2d[] pts = new Vector2d[xs.length];
        for (int i = 0; i < xs.length; i++) {
            pts[i] = new Vector2d(xs[i], zs[i]);
        }
        return new Shape(pts);
    }

    private static Color toColor(MapColor color) {
        return new Color(color.red(), color.green(), color.blue(), color.alpha());
    }
}
