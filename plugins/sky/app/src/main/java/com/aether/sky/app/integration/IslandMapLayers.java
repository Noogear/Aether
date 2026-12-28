package com.aether.sky.app.integration;

import com.aether.gameplay.map.MapColor;
import com.aether.gameplay.map.MapMarkerSetSpec;
import com.aether.gameplay.map.MapMarkerSpec.PoiMarkerSpec;
import com.aether.gameplay.map.MapMarkerSpec;
import com.aether.gameplay.map.WebMapService;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandGrowthService;
import com.aether.sky.api.SkyService;
import com.aether.sky.app.config.SkyConfig.Integrations;
import org.bukkit.World;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** The marker sets belonging to one game mode and map configuration. Mutated by one drain at a time. */
final class IslandMapLayers implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(IslandMapLayers.class);
    private final WebMapService hook;
    private final SkyService sky;
    private final BooleanSupplier active;
    private final Integrations config;
    private final MapOwners owners;
    private final String poiLayer;
    private final MapMarkerSpec.ShapeStyle style;
    private final List<Layer> layers;
    private final Map<String, Layer> byWorld = new HashMap<>();

    record Dimension(UUID id, String key, String name, String fullKey, int minY, int maxY) {
        static Dimension capture(SkyService sky, World world) {
            var profile = sky.dimension(world);
            String key = profile == null ? world.getName() : profile.name();
            return new Dimension(world.getUID(), key, world.getName(), world.key().toString(),
                    world.getMinHeight(), world.getMaxHeight());
        }
    }

    private static final class Layer {
        final Dimension dimension;
        final UUID id;
        final Map<String, PoiMarkerSpec> pois = new HashMap<>();

        Layer(Dimension dimension) {
            this.dimension = dimension;
            id = dimension.id();
        }
    }

    IslandMapLayers(WebMapService hook, SkyService sky, Integrations config, MapOwners owners,
                    List<Dimension> dimensions, BooleanSupplier active) {
        this.hook = hook;
        this.sky = sky;
        this.config = config;
        this.owners = owners;
        this.active = active;
        poiLayer = config.mapLayerId() + "-warps";
        style = new MapMarkerSpec.ShapeStyle(color(config.mapStroke(), 0.85F),
                color(config.mapFill(), (float) config.mapOpacity()), 2, false);
        layers = dimensions.stream().map(Layer::new).toList();
    }

    Integrations config() { return config; }

    void define() {
        String text = config.labels().layer();
        var shape = new MapMarkerSetSpec(config.mapLayerId(), text.isBlank() ? sky.text(null, "addons.map-label") : text,
                true, false, 0);
        var points = new MapMarkerSetSpec(poiLayer, sky.text(null, "addons.poi-layer"), true, false, 1);
        for (var layer : layers) {
            if (!active.getAsBoolean()) return;
            hook.defineMarkerSet(layer.id, shape);
            if (!config.showWarps()) continue;
            hook.defineMarkerSet(layer.id, points);
            byWorld.put(layer.dimension.key(), layer);
            byWorld.put(layer.dimension.name(), layer);
            byWorld.put(layer.dimension.fullKey(), layer);
        }
    }

    @Override public void close() {
        for (var layer : layers) {
            hook.removeMarkerSet(layer.id, config.mapLayerId());
            if (config.showWarps()) hook.removeMarkerSet(layer.id, poiLayer);
        }
    }

    void sync(UUID id, @Nullable Island island, @Nullable IslandGrowthService growth) {
        try {
            if (island == null) {
                for (var layer : layers) hook.removeMarker(layer.id, config.mapLayerId(), id.toString());
            } else {
                render(island, growth);
            }
        } catch (RuntimeException failure) {
            LOG.error("Failed to synchronize island marker {}", id, failure);
        }
    }

    private void render(Island island, @Nullable IslandGrowthService growth) {
        String owner = owners.name(sky, island.owner());
        long level = growth == null ? 0L : growth.rank(island.id()).level();
        String detail = sky.text(null, "addons.map-detail", owner, level);
        String label = config.labels().format(island.name(), owner);
        String id = island.id().toString();
        var area = island.area();
        MapMarkerSpec flat = config.labels().extrude() ? null : MapMarkerSpec.ShapeMarkerSpec.rect(id, label, detail,
                area.minX(), area.minZ(), area.maxX() + 1, area.maxZ() + 1, area.baseY() + 1, style);
        for (Layer layer : layers) {
            if (!active.getAsBoolean()) return;
            if (config.hidePrivate() && sky.locked(island.id(), layer.dimension.key())) {
                hook.removeMarker(layer.id, config.mapLayerId(), id);
                continue;
            }
            var marker = flat != null ? flat : MapMarkerSpec.ExtrudeMarkerSpec.rect(id, label, detail,
                    area.minX(), area.minZ(), area.maxX() + 1, area.maxZ() + 1, layer.dimension.minY(), layer.dimension.maxY(), style);
            hook.putMarker(layer.id, config.mapLayerId(), marker);
        }
    }

    void syncPois(List<SkyService.MapPoi> pois) {
        var desired = new HashMap<Layer, Map<String, PoiMarkerSpec>>();
        for (var point : pois) {
            if (!active.getAsBoolean()) return;
            var layer = byWorld.get(point.world());
            if (layer == null) continue;
            var marker = new PoiMarkerSpec("poi-" + point.id(), point.label(), point.detail(),
                    point.x(), point.y(), point.z(), null);
            desired.computeIfAbsent(layer, ignored -> new HashMap<>()).put(marker.id(), marker);
        }
        for (var layer : layers) {
            if (!active.getAsBoolean()) return;
            var next = desired.getOrDefault(layer, Map.of());
            for (var it = layer.pois.keySet().iterator(); it.hasNext();) {
                String id = it.next();
                if (next.containsKey(id)) continue;
                hook.removeMarker(layer.id, poiLayer, id);
                it.remove();
            }
            for (var marker : next.values()) {
                if (marker.equals(layer.pois.get(marker.id()))) continue;
                hook.putMarker(layer.id, poiLayer, marker);
                layer.pois.put(marker.id(), marker);
            }
        }
    }

    private static MapColor color(String hex, float alpha) {
        return MapColor.ofRgba(Integer.parseInt(hex, hex.startsWith("#") ? 1 : 0, hex.length(), 16), alpha);
    }
}
