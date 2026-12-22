package com.aether.gameplay.map;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.gameplay.integration.SoftPluginBinder;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Classloader-safe web-map marker manager backed by BlueMap 2.7.4 when installed.
 * Maintains a thread-safe in-memory desired-state snapshot so BlueMap reloads replay markers
 * asynchronously without touching Bukkit world APIs off-thread, and removes all managed
 * marker sets and listeners on {@link #close()}.
 */
@ThreadSafe
public final class BlueMapHook implements AutoCloseable {

    interface Backend extends AutoCloseable {
        boolean isAvailable();
        void syncMarkerSet(UUID worldId, MapMarkerSetSpec spec, Map<String, MapMarkerSpec> markers);
        void removeMarkerSet(UUID worldId, String setId);
        void putMarker(UUID worldId, MapMarkerSetSpec setSpec, MapMarkerSpec marker);
        void removeMarker(UUID worldId, String setId, String markerId);
        @Override void close();
    }

    record SetSnapshot(UUID worldId, MapMarkerSetSpec spec, Map<String, MapMarkerSpec> markers) {}

    private record SetKey(UUID worldId, String setId) {}

    private static final class ManagedSet {
        volatile MapMarkerSetSpec spec;
        final ConcurrentHashMap<String, MapMarkerSpec> markers = new ConcurrentHashMap<>();

        ManagedSet(MapMarkerSetSpec spec) {
            this.spec = spec;
        }
    }

    private final ConcurrentHashMap<SetKey, ManagedSet> sets = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile Backend backend = NoOpBackend.INSTANCE;
    private final ResourceScope.Registration binderReg;

    public BlueMapHook(Plugin owner) {
        Objects.requireNonNull(owner, "owner");
        this.binderReg = SoftPluginBinder.bind(
                owner,
                SoftPluginBinder.BLUE_MAP,
                this::attachBlueMap,
                null
        );
    }

    BlueMapHook(Backend backend) {
        this.backend = Objects.requireNonNull(backend, "backend");
        this.binderReg = () -> {};
    }

    public boolean isAvailable() {
        return backend.isAvailable();
    }

    /** Declares or updates a marker layer for {@code worldId} and immediately syncs it if BlueMap is active. */
    public void defineMarkerSet(UUID worldId, MapMarkerSetSpec spec) {
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(spec, "spec");
        SetKey key = new SetKey(worldId, spec.id());
        ManagedSet managed = sets.compute(key, (ignored, existing) -> {
            if (existing == null) return new ManagedSet(spec);
            existing.spec = spec;
            return existing;
        });
        backend.syncMarkerSet(worldId, spec, Map.copyOf(managed.markers));
    }

    /** Removes a marker layer and all its markers from both desired state and live BlueMap maps. */
    public void removeMarkerSet(UUID worldId, String setId) {
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(setId, "setId");
        sets.remove(new SetKey(worldId, setId));
        backend.removeMarkerSet(worldId, setId);
    }

    /** Upserts a marker into an existing (or auto-defined) marker layer. */
    public void putMarker(UUID worldId, String setId, MapMarkerSpec marker) {
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(setId, "setId");
        Objects.requireNonNull(marker, "marker");
        ManagedSet managed = sets.computeIfAbsent(new SetKey(worldId, setId),
                ignored -> new ManagedSet(MapMarkerSetSpec.of(setId, setId)));
        managed.markers.put(marker.id(), marker);
        backend.putMarker(worldId, managed.spec, marker);
    }

    /** Removes a single marker from {@code setId}. */
    public void removeMarker(UUID worldId, String setId, String markerId) {
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(setId, "setId");
        Objects.requireNonNull(markerId, "markerId");
        ManagedSet managed = sets.get(new SetKey(worldId, setId));
        if (managed != null) {
            managed.markers.remove(markerId);
        }
        backend.removeMarker(worldId, setId, markerId);
    }

    /** Clears all markers in {@code setId} while keeping the layer definition registered. */
    public void clearMarkerSet(UUID worldId, String setId) {
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(setId, "setId");
        ManagedSet managed = sets.get(new SetKey(worldId, setId));
        if (managed != null) {
            managed.markers.clear();
            backend.syncMarkerSet(worldId, managed.spec, Map.of());
        }
    }

    public int markerSetCount() { return sets.size(); }

    public int markerCount(UUID worldId, String setId) {
        ManagedSet managed = sets.get(new SetKey(Objects.requireNonNull(worldId, "worldId"), Objects.requireNonNull(setId, "setId")));
        return managed == null ? 0 : managed.markers.size();
    }

    Collection<SetSnapshot> snapshotAll() {
        List<SetSnapshot> out = new ArrayList<>(sets.size());
        for (var entry : sets.entrySet()) {
            ManagedSet managed = entry.getValue();
            out.add(new SetSnapshot(entry.getKey().worldId(), managed.spec, Map.copyOf(managed.markers)));
        }
        return out;
    }

    void attachBackend(Backend nextBackend) {
        attachBackend(nextBackend, true);
    }

    private void attachBackend(Backend nextBackend, boolean replaySnapshots) {
        if (closed.get()) {
            nextBackend.close();
            return;
        }
        Backend prev = this.backend;
        this.backend = Objects.requireNonNull(nextBackend, "nextBackend");
        prev.close();
        if (replaySnapshots) {
            for (SetSnapshot snap : snapshotAll()) {
                nextBackend.syncMarkerSet(snap.worldId(), snap.spec(), snap.markers());
            }
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        binderReg.close();
        backend.close();
        backend = NoOpBackend.INSTANCE;
        sets.clear();
    }

    private ResourceScope.Registration attachBlueMap() {
        Backend bridge = BlueMapBridge.create(this::snapshotAll);
        attachBackend(bridge, false);
        return () -> {
            if (this.backend == bridge) {
                this.backend = NoOpBackend.INSTANCE;
                bridge.close();
            }
        };
    }

    private enum NoOpBackend implements Backend {
        INSTANCE;

        @Override public boolean isAvailable() { return false; }
        @Override public void syncMarkerSet(UUID worldId, MapMarkerSetSpec spec, Map<String, MapMarkerSpec> markers) {}
        @Override public void removeMarkerSet(UUID worldId, String setId) {}
        @Override public void putMarker(UUID worldId, MapMarkerSetSpec setSpec, MapMarkerSpec marker) {}
        @Override public void removeMarker(UUID worldId, String setId, String markerId) {}
        @Override public void close() {}
    }
}
