package com.aether.sky.app.integration;

import com.aether.engine.runtime.AetherServiceHub;
import com.aether.gameplay.map.MapColor;
import com.aether.gameplay.map.MapMarkerSetSpec;
import com.aether.gameplay.map.MapMarkerSpec;
import com.aether.gameplay.map.WebMapService;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandGrowthService;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyService;
import com.aether.sky.app.config.SkyConfig;
import org.bukkit.World;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

/** Built-in BlueMap marker sync supporting all dimensions, privacy filtering, locale, and warp POIs. */
public final class IslandMapMarkers implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(IslandMapMarkers.class);
    private final Executor executor;
    private final SkyService sky;
    private final Supplier<SkyConfig.Integrations> cfgSupplier;
    private final Supplier<List<SkyService.MapPoi>> poiSupplier;
    private final WebMapService hook;
    private Map<String, UUID> poiWorlds = Map.of();
    private Set<UUID> changed = new HashSet<>();
    private boolean fullSync;
    private boolean poisDirty;
    private boolean scheduled;
    private volatile boolean closed;

    public IslandMapMarkers(
            Executor executor, WebMapService hook, SkyService sky, Supplier<SkyConfig.Integrations> cfgSupplier,
            Supplier<List<SkyService.MapPoi>> poiSupplier
    ) {
        this.executor = executor;
        this.sky = sky;
        this.cfgSupplier = cfgSupplier;
        this.poiSupplier = poiSupplier;
        this.hook = hook;
    }

    private SkyConfig.Integrations cfg() { return cfgSupplier.get(); }

    public void syncAll() { enqueue(null, true, true); }

    public void refreshPois() { enqueue(null, false, true); }

    @Override
    public synchronized void close() {
        closed = true;
        changed.clear();
    }

    private void enqueue(@Nullable UUID id, boolean full, boolean pois) {
        if (closed || !sky.ready() || !cfg().bluemap()) return;
        synchronized (this) {
            if (id != null) changed.add(id);
            fullSync |= full;
            poisDirty |= pois;
            if (scheduled) return;
            scheduled = true;
        }
        schedule();
    }

    private void schedule() {
        try {
            executor.execute(this::drain);
        } catch (RuntimeException failure) {
            synchronized (this) {
                scheduled = false;
            }
            throw failure;
        }
    }

    private void drain() {
        Set<UUID> ids;
        boolean full;
        boolean pois;
        synchronized (this) {
            ids = changed;
            changed = new HashSet<>();
            full = fullSync;
            pois = poisDirty;
            fullSync = false;
            poisDirty = false;
        }
        try {
            sync(ids, full, pois);
        } finally {
            boolean again;
            synchronized (this) {
                again = !closed && (fullSync || poisDirty || !changed.isEmpty());
                scheduled = again;
            }
            if (again) schedule();
        }
    }

    private void sync(Set<UUID> ids, boolean full, boolean pois) {
        var c = cfg();
        if (closed || !sky.ready() || !c.bluemap()) return;
        if (full) {
            defineLayers(c);
            for (var island : sky.islands()) ids.add(island.id());
        }
        for (UUID id : ids) {
            if (closed || !sky.ready()) return;
            try {
                var current = sky.island(id);
                if (current == null) remove(id);
                else syncOne(current, c);
            } catch (RuntimeException failure) {
                LOG.error("Failed to synchronize island marker {}", id, failure);
            }
        }
        if (pois) syncPois(c);
    }

    private void defineLayers(SkyConfig.Integrations c) {
        String layerLabel = sky.text(null, "addons.map-label");
        String poiLabel = sky.text(null, "addons.poi-layer");
        for (World world : sky.worlds()) {
            if (closed || !sky.ready()) return;
            hook.defineMarkerSet(world.getUID(), new MapMarkerSetSpec(c.mapLayerId(), layerLabel, true, false, 0));
            hook.clearMarkerSet(world.getUID(), c.mapLayerId());
            if (c.showWarps()) {
                hook.defineMarkerSet(world.getUID(), new MapMarkerSetSpec(poiLayerId(c), poiLabel, true, false, 1));
            }
        }
    }

    private void syncPois(SkyConfig.Integrations c) {
        if (closed || !sky.ready()) return;
        String layer = poiLayerId(c);
        Map<String, UUID> active = new HashMap<>();
        if (c.showWarps()) for (SkyService.MapPoi poi : poiSupplier.get()) {
            if (closed || !sky.ready()) return;
            String id = "poi-" + poi.id();
            for (World world : sky.worlds()) {
                if (!world.key().toString().equals(poi.world()) && !world.getName().equals(poi.world())) continue;
                var marker = new MapMarkerSpec.PoiMarkerSpec(id, poi.label(), poi.detail(), poi.x(), poi.y(), poi.z(), null);
                hook.putMarker(world.getUID(), layer, marker);
                active.put(id, world.getUID());
            }
        }
        poiWorlds.forEach((id, world) -> {
            if (!world.equals(active.get(id))) hook.removeMarker(world, layer, id);
        });
        poiWorlds = active;
    }

    private void syncOne(Island island, SkyConfig.Integrations c) {
        String ownerName = resolveOwnerName(island.owner());
        var growth = AetherServiceHub.find(IslandGrowthService.class);
        long level = growth == null ? 0L : growth.rank(island.id()).level();
        String detail = sky.text(null, "addons.map-detail", ownerName, level);
        MapColor stroke = parseHex(c.mapStroke(), 0.85F);
        MapColor fill = parseHex(c.mapFill(), (float) c.mapOpacity());
        var style = new MapMarkerSpec.ShapeStyle(stroke, fill, 2, false);
        var a = island.area();
        String markerId = island.id().toString();
        for (World world : sky.worlds()) {
            if (closed || !sky.ready()) return;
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

    public Listener listener() {
        return new Listener() {
            @EventHandler public void onIslandChanged(SkyEvents.Changed event) { changed(event); }
        };
    }

    void changed(SkyEvents.Changed event) {
        var kind = event.kind();
        enqueue(event.island().id(), false, kind == SkyEvents.Changed.Kind.DELETE
                || kind == SkyEvents.Changed.Kind.PURGE
                || kind == SkyEvents.Changed.Kind.SETTINGS
                || kind == SkyEvents.Changed.Kind.RESTORE
                || kind == SkyEvents.Changed.Kind.RESET);
    }
}
