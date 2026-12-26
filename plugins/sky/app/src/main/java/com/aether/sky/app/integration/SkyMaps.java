package com.aether.sky.app.integration;

import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.gameplay.map.MapColor;
import com.aether.gameplay.map.MapMarkerSetSpec;
import com.aether.gameplay.map.MapMarkerSpec;
import com.aether.gameplay.map.WebMapService;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandGrowthService;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyService;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.sky.app.config.SkyConfig;
import org.bukkit.World;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/** Built-in BlueMap marker sync supporting all dimensions, privacy filtering, locale, and warp POIs. */
public final class SkyMaps {
    private final AetherPlugin plugin;
    private final SkyService sky;
    private final Supplier<SkyConfig.Integrations> cfgSupplier;
    private final java.util.function.BiFunction<String, Object[], String> localizer;
    private final Supplier<List<SkyService.MapPoi>> poiSupplier;
    private final @Nullable WebMapService hook;
    private volatile java.util.Set<String> lastPoiIds = java.util.Set.of();

    public SkyMaps(
            AetherPlugin plugin, SkyService sky, Supplier<SkyConfig.Integrations> cfgSupplier,
            java.util.function.BiFunction<String, Object[], String> localizer,
            Supplier<List<SkyService.MapPoi>> poiSupplier
    ) {
        this.plugin = plugin;
        this.sky = sky;
        this.cfgSupplier = cfgSupplier;
        this.localizer = localizer;
        this.poiSupplier = poiSupplier;
        this.hook = AetherServiceHub.find(WebMapService.class);
    }

    private SkyConfig.Integrations cfg() { return cfgSupplier.get(); }

    public void install(ResourceScope scope) {
        if (hook == null) return;
        plugin.registerListener(new SyncListener());
        scope.own(sky.onReady(this::syncAllAsync));
    }

    private void syncAllAsync() {
        if (!sky.ready() || !cfg().bluemap()) return;
        SkyConfig.Integrations c = cfg();
        List<Island> snapshot = List.copyOf(sky.islands());
        plugin.scheduler().runAsync(() -> {
            String layerLabel = text("addons.map-label");
            String poiLabel = text("addons.poi-layer");
            for (World world : sky.worlds()) {
                hook.defineMarkerSet(world.getUID(), new MapMarkerSetSpec(c.mapLayerId(), layerLabel, true, false, 0));
                if (c.showWarps()) {
                    hook.defineMarkerSet(world.getUID(), new MapMarkerSetSpec(poiLayerId(c), poiLabel, true, false, 1));
                }
            }
            for (Island island : snapshot) syncOne(island);
            syncPois(c);
        });
    }

    public void refreshPois() {
        if (hook == null || !sky.ready()) return;
        SkyConfig.Integrations c = cfg();
        if (!c.bluemap()) return;
        plugin.scheduler().runAsync(() -> syncPois(c));
    }

    private void syncPois(SkyConfig.Integrations c) {
        if (!c.showWarps()) return;
        String layer = poiLayerId(c);
        java.util.Set<String> active = new java.util.HashSet<>();
        for (SkyService.MapPoi poi : poiSupplier.get()) {
            String id = "poi-" + poi.id();
            active.add(id);
            for (World world : sky.worlds()) {
                if (!world.key().toString().equals(poi.world()) && !world.getName().equals(poi.world())) continue;
                var marker = new MapMarkerSpec.PoiMarkerSpec(id, poi.label(), poi.detail(), poi.x(), poi.y(), poi.z(), null);
                hook.putMarker(world.getUID(), layer, marker);
            }
        }
        for (String stale : lastPoiIds) {
            if (active.contains(stale)) continue;
            for (World world : sky.worlds()) hook.removeMarker(world.getUID(), layer, stale);
        }
        lastPoiIds = java.util.Set.copyOf(active);
    }

    private void syncOne(Island island) {
        SkyConfig.Integrations c = cfg();
        if (!c.bluemap()) return;
        String ownerName = resolveOwnerName(island.owner());
        var growth = AetherServiceHub.find(IslandGrowthService.class);
        long level = growth == null ? 0L : growth.rank(island.id()).level();
        String detail = text("addons.map-detail", ownerName, level);
        MapColor stroke = parseHex(c.mapStroke(), 0.85F);
        MapColor fill = parseHex(c.mapFill(), (float) c.mapOpacity());
        var style = new MapMarkerSpec.ShapeStyle(stroke, fill, 2, false);
        var a = island.area();
        String markerId = island.id().toString();
        for (World world : sky.worlds()) {
            if (c.hidePrivate() && sky.locked(island.id(), world)) {
                hook.removeMarker(world.getUID(), c.mapLayerId(), markerId);
                continue;
            }
            var marker = MapMarkerSpec.ShapeMarkerSpec.rect(
                    markerId, island.name(), detail,
                    a.minX(), a.minZ(), a.maxX() + 1, a.maxZ() + 1,
                    (float) (a.baseY() + 1.0), style
            );
            hook.putMarker(world.getUID(), c.mapLayerId(), marker);
        }
    }

    private static String poiLayerId(SkyConfig.Integrations c) { return c.mapLayerId() + "-warps"; }

    private String text(String key, Object... args) {
        return localizer.apply(key, args);
    }

    private static MapColor parseHex(String hex, float alpha) {
        String clean = hex.startsWith("#") ? hex.substring(1) : hex;
        return MapColor.ofRgba(Integer.parseInt(clean, 16), alpha);
    }

    private void remove(UUID id) {
        String layer = cfg().mapLayerId();
        for (World world : sky.worlds()) {
            hook.removeMarker(world.getUID(), layer, id.toString());
        }
    }

    private String resolveOwnerName(UUID owner) {
        String name = sky.playerName(owner);
        return name != null && !name.isBlank() ? name : owner.toString().substring(0, 8);
    }

    private final class SyncListener implements Listener {
        @EventHandler
        public void changed(SkyEvents.Changed event) {
            if (!cfg().bluemap()) return;
            Island island = event.island();
            if (event.kind() == SkyEvents.Changed.Kind.DELETE || event.kind() == SkyEvents.Changed.Kind.PURGE) {
                plugin.scheduler().runAsync(() -> {
                    remove(island.id());
                    syncPois(cfg());
                });
            } else {
                plugin.scheduler().runAsync(() -> syncOne(island));
            }
        }
    }
}
