package com.aether.gameplay.map;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure web-map marker manager maintaining an in-memory desired-state snapshot.
 * Optional integration backends (such as BlueMap in {@code aether-compat}) attach via
 * {@link #installBackend(Backend, boolean)} and replay snapshots asynchronously without
 * touching Bukkit world APIs off-thread.
 */
@ThreadSafe
public final class WebMapService implements AutoCloseable {

    /** Pluggable web-map backend receiving desired-state marker mutations. */
    public interface Backend extends AutoCloseable {
        /** Returns {@code true} when the backing web-map provider is ready to receive updates. */
        boolean isAvailable();

        /** Replaces the marker set definition and all markers for {@code worldId}. */
        void syncMarkerSet(UUID worldId, MapMarkerSetSpec spec, Map<String, MapMarkerSpec> markers);

        /** Removes the marker set identified by {@code setId} from {@code worldId}. */
        void removeMarkerSet(UUID worldId, String setId);

        /** Inserts or updates a single marker inside {@code setSpec} for {@code worldId}. */
        void putMarker(UUID worldId, MapMarkerSetSpec setSpec, MapMarkerSpec marker);

        /** Removes a single marker from {@code setId} in {@code worldId}. */
        void removeMarker(UUID worldId, String setId, String markerId);

        @Override
        void close();
    }

    /** Immutable snapshot of a managed marker set and its markers for replay on backend attach. */
    public record SetSnapshot(UUID worldId, MapMarkerSetSpec spec, Map<String, MapMarkerSpec> markers) {}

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
    private final Object backendLock = new Object();
    private volatile Backend backend = NoOpBackend.INSTANCE;

    /** Creates a web-map service starting with a no-op backend until an integration attaches. */
    public WebMapService() {}

    WebMapService(Backend backend) {
        this.backend = Objects.requireNonNull(backend, "backend");
    }

    /** Returns {@code true} if the currently installed backend is available. */
    public boolean isAvailable() {
        return backend.isAvailable();
    }

    /** Declares or updates a marker layer for {@code worldId} and syncs it to the active backend. */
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

    /** Removes a marker layer and all its markers from both desired state and the active backend. */
    public void removeMarkerSet(UUID worldId, String setId) {
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(setId, "setId");
        sets.remove(new SetKey(worldId, setId));
        backend.removeMarkerSet(worldId, setId);
    }

    /** Upserts a marker into an already-defined marker layer. */
    public void putMarker(UUID worldId, String setId, MapMarkerSpec marker) {
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(setId, "setId");
        Objects.requireNonNull(marker, "marker");
        ManagedSet managed = sets.get(new SetKey(worldId, setId));
        if (managed == null) {
            throw new IllegalStateException("Marker set '" + setId + "' is not defined for world " + worldId);
        }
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

    /** Returns the number of registered marker sets across all worlds. */
    public int markerSetCount() { return sets.size(); }

    /** Returns the number of markers currently tracked in {@code setId} for {@code worldId}. */
    public int markerCount(UUID worldId, String setId) {
        ManagedSet managed = sets.get(new SetKey(
                Objects.requireNonNull(worldId, "worldId"), Objects.requireNonNull(setId, "setId")
        ));
        return managed == null ? 0 : managed.markers.size();
    }

    /** Captures an immutable snapshot of all desired marker sets and markers. */
    public Collection<SetSnapshot> snapshotAll() {
        List<SetSnapshot> out = new ArrayList<>(sets.size());
        for (var entry : sets.entrySet()) {
            ManagedSet managed = entry.getValue();
            out.add(new SetSnapshot(entry.getKey().worldId(), managed.spec, Map.copyOf(managed.markers)));
        }
        return out;
    }

    /** Installs {@code nextBackend} and immediately replays all desired-state snapshots. */
    public ResourceScope.Registration installBackend(Backend nextBackend) {
        return installBackend(nextBackend, true);
    }

    /**
     * Installs {@code nextBackend}, optionally replaying all desired-state snapshots outside locks.
     * Closing the returned handle restores a no-op backend only if {@code nextBackend} is still active.
     */
    public ResourceScope.Registration installBackend(Backend nextBackend, boolean replaySnapshots) {
        Objects.requireNonNull(nextBackend, "nextBackend");
        Backend prev;
        boolean accepted;
        synchronized (backendLock) {
            accepted = !closed.get();
            if (accepted) {
                prev = this.backend;
                this.backend = nextBackend;
            } else {
                prev = null;
            }
        }
        if (!accepted) {
            nextBackend.close();
            return () -> {};
        }
        if (prev != nextBackend) {
            prev.close();
        }
        if (replaySnapshots) {
            for (SetSnapshot snap : snapshotAll()) {
                nextBackend.syncMarkerSet(snap.worldId(), snap.spec(), snap.markers());
            }
        }
        return () -> detachBackend(nextBackend);
    }

    private void detachBackend(Backend expected) {
        boolean detached;
        synchronized (backendLock) {
            detached = this.backend == expected;
            if (detached) {
                this.backend = NoOpBackend.INSTANCE;
            }
        }
        if (detached) {
            expected.close();
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        Backend prev;
        synchronized (backendLock) {
            prev = this.backend;
            this.backend = NoOpBackend.INSTANCE;
        }
        prev.close();
        sets.clear();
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
