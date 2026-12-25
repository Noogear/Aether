package com.aether.compat.bluemap;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.gameplay.map.MapColor;
import com.aether.gameplay.map.MapMarkerSetSpec;
import com.aether.gameplay.map.MapMarkerSpec;
import com.aether.gameplay.map.WebMapService;
import com.flowpowered.math.vector.Vector2d;
import de.bluecolored.bluemap.api.BlueMapAPI;
import de.bluecolored.bluemap.api.BlueMapMap;
import de.bluecolored.bluemap.api.BlueMapWorld;
import de.bluecolored.bluemap.api.markers.ExtrudeMarker;
import de.bluecolored.bluemap.api.markers.Marker;
import de.bluecolored.bluemap.api.markers.MarkerSet;
import de.bluecolored.bluemap.api.markers.POIMarker;
import de.bluecolored.bluemap.api.markers.ShapeMarker;
import de.bluecolored.bluemap.api.math.Color;
import de.bluecolored.bluemap.api.math.Shape;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Package-private BlueMap bridge replaying desired-state marker snapshots asynchronously
 * without invoking Bukkit world APIs off-thread.
 */
@ThreadSafe
final class BlueMapBridge implements WebMapService.Backend {

    private final Supplier<Collection<WebMapService.SetSnapshot>> snapshotSupplier;
    private final AtomicReference<@Nullable BlueMapAPI> activeApi = new AtomicReference<>();
    private final Consumer<BlueMapAPI> enableListener;
    private final Consumer<BlueMapAPI> disableListener;
    private volatile boolean closed;

    private BlueMapBridge(Supplier<Collection<WebMapService.SetSnapshot>> snapshotSupplier) {
        this.snapshotSupplier = snapshotSupplier;
        this.enableListener = this::handleEnable;
        this.disableListener = this::handleDisable;
        BlueMapAPI.onEnable(enableListener);
        BlueMapAPI.onDisable(disableListener);
        BlueMapAPI.getInstance().ifPresent(this::handleEnable);
    }

    static WebMapService.Backend create(Supplier<Collection<WebMapService.SetSnapshot>> snapshotSupplier) {
        return new BlueMapBridge(snapshotSupplier);
    }

    @Override
    public boolean isAvailable() {
        return !closed && activeApi.get() != null;
    }

    @Override
    public void syncMarkerSet(UUID worldId, MapMarkerSetSpec spec, Map<String, MapMarkerSpec> markers) {
        BlueMapAPI api = activeApi.get();
        if (closed || api == null) return;
        api.getWorld(worldId).ifPresent(bmWorld -> applySetToWorld(bmWorld, spec, markers));
    }

    @Override
    public void removeMarkerSet(UUID worldId, String setId) {
        BlueMapAPI api = activeApi.get();
        if (api == null) return;
        api.getWorld(worldId).ifPresent(bmWorld -> {
            for (BlueMapMap map : bmWorld.getMaps()) {
                map.getMarkerSets().remove(setId);
            }
        });
    }

    @Override
    public void putMarker(UUID worldId, MapMarkerSetSpec setSpec, MapMarkerSpec marker) {
        BlueMapAPI api = activeApi.get();
        if (closed || api == null) return;
        Marker built = toBlueMapMarker(marker);
        api.getWorld(worldId).ifPresent(bmWorld -> {
            for (BlueMapMap map : bmWorld.getMaps()) {
                MarkerSet set = map.getMarkerSets().computeIfAbsent(setSpec.id(), ignored -> toMarkerSet(setSpec));
                set.put(marker.id(), built);
            }
        });
    }

    @Override
    public void removeMarker(UUID worldId, String setId, String markerId) {
        BlueMapAPI api = activeApi.get();
        if (closed || api == null) return;
        api.getWorld(worldId).ifPresent(bmWorld -> {
            for (BlueMapMap map : bmWorld.getMaps()) {
                MarkerSet set = map.getMarkerSets().get(setId);
                if (set != null) set.remove(markerId);
            }
        });
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        BlueMapAPI.unregisterListener(enableListener);
        BlueMapAPI.unregisterListener(disableListener);
        BlueMapAPI api = activeApi.getAndSet(null);
        if (api != null) {
            for (WebMapService.SetSnapshot snap : snapshotSupplier.get()) {
                api.getWorld(snap.worldId()).ifPresent(bmWorld -> {
                    for (BlueMapMap map : bmWorld.getMaps()) {
                        map.getMarkerSets().remove(snap.spec().id());
                    }
                });
            }
        }
    }

    private void handleEnable(BlueMapAPI api) {
        if (closed) return;
        activeApi.set(api);
        for (WebMapService.SetSnapshot snap : snapshotSupplier.get()) {
            api.getWorld(snap.worldId()).ifPresent(bmWorld -> applySetToWorld(bmWorld, snap.spec(), snap.markers()));
        }
    }

    private void handleDisable(BlueMapAPI api) {
        activeApi.compareAndSet(api, null);
    }

    private static void applySetToWorld(
            BlueMapWorld bmWorld, MapMarkerSetSpec spec, Map<String, MapMarkerSpec> markers
    ) {
        for (BlueMapMap map : bmWorld.getMaps()) {
            MarkerSet set = toMarkerSet(spec);
            for (MapMarkerSpec m : markers.values()) {
                set.put(m.id(), toBlueMapMarker(m));
            }
            map.getMarkerSets().put(spec.id(), set);
        }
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
        if (poi.detail() != null) builder.detail(poi.detail());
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
        if (spec.detail() != null) builder.detail(spec.detail());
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
        if (spec.detail() != null) builder.detail(spec.detail());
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
