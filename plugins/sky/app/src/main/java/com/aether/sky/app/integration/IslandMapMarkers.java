package com.aether.sky.app.integration;

import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionListener;
import com.aether.gameplay.map.WebMapService;
import com.aether.sky.api.IslandGrowthService;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyService;
import com.aether.sky.app.config.SkyConfig.Integrations;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.jspecify.annotations.Nullable;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

/** Coalesces updates on an async worker. Retiring a profile invalidates pending name lookups and removes its layers. */
public final class IslandMapMarkers implements AutoCloseable, SessionListener {
    private final Executor executor;
    private final SkyService sky;
    private final Supplier<Integrations> cfg;
    private final Supplier<List<SkyService.MapPoi>> pois;
    private final Supplier<CompletableFuture<Map<UUID, String>>> ownerNames;
    private final WebMapService hook;
    private volatile List<IslandMapLayers.Dimension> dimensions = List.of();
    private @Nullable IslandMapLayers layers;
    private volatile @Nullable MapOwners owners;
    private Set<UUID> changed = new HashSet<>();
    private boolean fullSync, poisDirty, scheduled, running;
    private volatile boolean closed;
    private volatile long generation;
    private long appliedGeneration;

    public IslandMapMarkers(Executor executor, WebMapService hook, SkyService sky, Supplier<Integrations> cfg,
                            Supplier<List<SkyService.MapPoi>> pois,
                            Supplier<CompletableFuture<Map<UUID, String>>> ownerNames) {
        this.executor = executor;
        this.sky = sky;
        this.cfg = cfg;
        this.pois = pois;
        this.hook = hook;
        this.ownerNames = ownerNames;
    }

    /** Snapshot immutable world metadata on the global thread before publishing the active profile. */
    public void bindWorlds() {
        dimensions = sky.worlds().stream().map(world -> IslandMapLayers.Dimension.capture(sky, world)).toList();
    }

    public void syncAll() { enqueue(null, true, true); }

    public void refreshPois() { enqueue(null, false, true); }

    /** Called by the generation's task scope even if the next profile cannot come online. */
    public void retire() {
        IslandMapLayers previous;
        synchronized (this) {
            if (closed) return;
            generation++;
            dimensions = List.of();
            owners = null;
            changed.clear();
            fullSync = true;
            if (running) return;
            previous = layers;
            layers = null;
        }
        if (previous != null) previous.close();
    }

    @Override public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
            owners = null;
            changed.clear();
            // A queued scheduler task can be cancelled at plugin shutdown without ever starting.
            if (running) return;
        }
        removeLayers();
    }

    private void removeLayers() {
        if (layers != null) layers.close();
        layers = null;
    }

    private boolean active(long epoch) {
        return !closed && generation == epoch && sky.ready();
    }

    private void enqueue(@Nullable UUID id, boolean full, boolean points) {
        if (!full && (!sky.ready() || !cfg.get().bluemap())) return;
        synchronized (this) {
            if (closed) return;
            if (id != null) changed.add(id);
            fullSync |= full;
            poisDirty |= points;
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
        boolean full, points;
        long epoch;
        synchronized (this) {
            if (closed) return;
            running = true;
            epoch = generation;
            ids = changed;
            changed = new HashSet<>();
            full = fullSync;
            points = poisDirty;
            fullSync = false;
            poisDirty = false;
        }
        try {
            sync(epoch, ids, full, points);
        } finally {
            boolean again, cleanup;
            synchronized (this) {
                running = false;
                cleanup = closed;
                again = !cleanup && (fullSync || poisDirty || !changed.isEmpty());
                scheduled = again;
            }
            if (again) schedule();
            else if (cleanup) removeLayers();
        }
    }

    private void sync(long epoch, Set<UUID> ids, boolean full, boolean points) {
        var c = cfg.get();
        if (!prepareGeneration(epoch, c.bluemap())) return;
        var current = layers;
        if (full || current == null || !c.equals(current.config())) {
            var names = prepareNames(epoch);
            if (names == null || !active(epoch)) return;
            removeLayers();
            current = new IslandMapLayers(hook, sky, c, names, dimensions, () -> active(epoch));
            layers = current;
            current.define();
            full = true;
            points = true;
        }
        if (full || !ids.isEmpty()) syncIslands(epoch, ids, full, current);
        if (points && c.showWarps() && active(epoch)) current.syncPois(pois.get());
    }

    private boolean prepareGeneration(long epoch, boolean enabled) {
        boolean ready = active(epoch) && enabled;
        if (appliedGeneration != epoch || !ready) {
            removeLayers();
            appliedGeneration = epoch;
            owners = null;
        }
        return ready;
    }

    private @Nullable MapOwners prepareNames(long epoch) {
        var pending = owners;
        if (pending != null) return pending.ready() ? pending : null;
        var created = new MapOwners(ownerNames.get());
        synchronized (this) {
            if (!active(epoch)) return null;
            owners = created;
        }
        return created.ready(() -> {
            if (active(epoch) && owners == created) syncAll();
        }) ? created : null;
    }

    private void syncIslands(long epoch, Set<UUID> ids, boolean full, IslandMapLayers current) {
        var growth = AetherServiceHub.find(IslandGrowthService.class);
        if (full) {
            for (var island : sky.islands()) {
                if (!active(epoch)) return;
                var id = island.id();
                current.sync(id, sky.island(id), growth);
            }
        } else {
            for (var id : ids) {
                if (!active(epoch)) return;
                current.sync(id, sky.island(id), growth);
            }
        }
    }

    public Listener listener() {
        return new Listener() {
            @EventHandler public void onIslandChanged(SkyEvents.Changed event) { changed(event); }
        };
    }

    @Override public void onJoin(AetherSession session, Player player) {
        var names = owners;
        if (names == null || !sky.ready()) return;
        var island = sky.member(session.playerId());
        if (island == null || !session.playerId().equals(island.owner())) return;
        names.joined(session.playerId(), player.getName());
        enqueue(island.id(), false, false);
    }

    void changed(SkyEvents.Changed event) {
        if (closed || !sky.ready() || !cfg.get().bluemap()) return;
        var kind = event.kind();
        if (kind == SkyEvents.Changed.Kind.BIOME || kind == SkyEvents.Changed.Kind.PORTAL) return;
        var names = owners;
        if (names != null) updateNames(names, event);
        boolean points = switch (kind) {
            case DELETE, PURGE, SETTINGS, RESTORE, RESET -> true;
            default -> false;
        };
        enqueue(event.island().id(), false, points);
    }

    private void updateNames(MapOwners names, SkyEvents.Changed event) {
        switch (event.kind()) {
            case DELETE, PURGE -> names.forget(event.island().owner());
            case TRANSFER, RESTORE, CREATE -> {
                if (event.before() != null) names.forget(event.before().owner());
                names.remember(sky, event.island(), id -> {
                    if (owners == names && !closed) enqueue(id, false, false);
                });
            }
            default -> { }
        }
    }
}
