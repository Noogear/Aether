package com.aether.sky.app.permission;

import com.aether.core.spatial.PackedPos;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.permission.IslandPermissions.LiveState;
import com.aether.sky.domain.IslandStatus;
import com.aether.sky.domain.SpiralGrid;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/** Tracks aligned island bounds, membership, bans and atomic visitor presence. */
public final class IslandGridDirectory {
    /** Availability of a published island revision. */
    public enum Phase { ACTIVE, FROZEN, MUTATING }

    /** One immutable revision for both spatial and ID lookups. */
    public record Entry(Island island, @Nullable IslandData hot, Phase phase, IslandAccessSnapshot access) {
        public UUID id() { return island.id(); }
        public boolean frozen() { return phase != Phase.ACTIVE; }
    }

    private static final class Cell {
        volatile Entry current;
        volatile long activeAt;
        Cell(Entry current, long activeAt) {
            this.current = current;
            this.activeAt = activeAt;
        }
    }

    private static final class Shard {
        private volatile Long2ObjectOpenHashMap<Cell> cells = new Long2ObjectOpenHashMap<>();
        synchronized void write(long key, Cell entry, boolean remove, boolean live) {
            if (!remove && cells.get(key) == entry) return;
            var next = live ? cells.clone() : cells;
            if (remove) next.remove(key, entry);
            else next.put(key, entry);
            cells = next;
        }
    }

    private final SpiralGrid grid;
    private final int halfSpacing;
    private final int pow2Shift;
    private final IslandPermissions flags;
    private volatile Index index;
    private final Map<UUID, Island> islands = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> members = new ConcurrentHashMap<>();
    private final Map<UUID, Set<UUID>> online = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> positions = new ConcurrentHashMap<>();
    private volatile boolean live;

    public IslandGridDirectory(SpiralGrid grid, IslandPermissions flags) {
        this.flags = flags;
        index = new Index(flags.requireLive());
        this.grid = grid;
        int spacing = grid.spacing();
        this.halfSpacing = spacing >>> 1;
        this.pow2Shift = (spacing > 0 && (spacing & (spacing - 1)) == 0) ? Integer.numberOfTrailingZeros(spacing) : -1;
    }

    public void publish() {
        live = true;
        flags.bind(this);
    }

    LiveState policy() { return index.policy; }

    /** Both lookup paths change with their compiled policy in one volatile publication. */
    public static final class Index {
        private final LiveState policy;
        private final Shard[] shards = new Shard[256];
        private final Map<UUID, Cell> entries = new ConcurrentHashMap<>();

        private Index(LiveState policy) {
            this.policy = policy;
            java.util.Arrays.setAll(shards, ignored -> new Shard());
        }

        private Shard shard(long key) {
            return shards[(int) it.unimi.dsi.fastutil.HashCommon.mix(key) & (shards.length - 1)];
        }

        private void insert(Entry entry, long time) {
            var cell = new Cell(entry, time);
            var area = entry.island.area();
            long key = PackedPos.packChunk(area.gridX(), area.gridZ());
            entries.put(entry.id(), cell);
            shard(key).write(key, cell, false, false);
        }
    }

    public static Index prepare(LiveState policy, Consumer<Consumer<IslandData>> scan) {
        var next = new Index(policy);
        scan.accept(data -> next.insert(new Entry(data.view(), null, Phase.ACTIVE, new IslandAccessSnapshot(data, policy)), data.lastActiveAt()));
        return next;
    }

    /** The repository reserves revision writes until the durable step and swap have both finished. */
    public void install(LiveState previous, Index next, Consumer<LiveState> persist) {
        var current = index;
        if (current.policy != previous || current.entries.size() != next.entries.size()) throw new SkyProblem("errors.stale");
        for (var cell : current.entries.values()) {
            Entry old = cell.current;
            var replacement = next.entries.get(old.id());
            if (old.phase == Phase.MUTATING || replacement == null || !old.island.equals(replacement.current.island)) {
                throw new SkyProblem("errors.stale");
            }
        }
        persist.accept(next.policy);
        synchronized (this) {
            // Cache loads, evictions and freezes may have completed during the transaction.
            for (var cell : current.entries.values()) {
                Entry old = cell.current;
                var replacement = next.entries.get(old.id());
                replacement.activeAt = cell.activeAt;
                replacement.current = new Entry(old.island, old.hot, old.phase, replacement.current.access);
            }
            flags.extensions.publish(next.policy, () -> index = next);
        }
    }

    private long cellOf(int chunkX, int chunkZ) {
        if (pow2Shift >= 0) {
            int gx = (chunkX + halfSpacing) >> pow2Shift;
            int gz = (chunkZ + halfSpacing) >> pow2Shift;
            return PackedPos.packChunk(gx, gz);
        }
        return grid.cell(chunkX, chunkZ);
    }

    public void index(IslandData data, boolean preload) {
        if (live) throw new IllegalStateException("Directory already published");
        Island island = data.view();
        var access = new IslandAccessSnapshot(data, index.policy);
        index.insert(new Entry(island, preload ? data : null, Phase.ACTIVE, access), data.lastActiveAt());
        islands.put(island.id(), island);
        access.members().forEach(player -> members.put(player, island.id()));
    }

    private void publish(Island island, @Nullable IslandData data, Phase phase, IslandAccessSnapshot access) {
        Cell cell = index.entries.compute(island.id(), (k, existing) -> {
            if (existing == null) return new Cell(new Entry(island, data, phase, access), System.currentTimeMillis());
            if (data != null) existing.activeAt = Math.max(existing.activeAt, data.lastActiveAt());
            boolean held = phase == Phase.ACTIVE && existing.current.frozen();
            existing.current = new Entry(island, data, held ? Phase.FROZEN : phase, access);
            return existing;
        });
        long key = PackedPos.packChunk(island.area().gridX(), island.area().gridZ());
        index.shard(key).write(key, cell, false, live);
    }

    public @Nullable Entry entry(UUID id) {
        Cell cell = index.entries.get(id);
        return cell == null ? null : cell.current;
    }

    public long lastActiveAt(UUID id) {
        Cell cell = index.entries.get(id);
        return cell == null ? 0 : cell.activeAt;
    }

    public synchronized boolean touch(UUID id, long now) {
        Cell cell = index.entries.get(id);
        if (cell == null || now - cell.activeAt < 240_000) return false;
        cell.activeAt = now;
        return true;
    }

    public boolean active(UUID id) {
        var e = entry(id);
        return e != null && !e.frozen();
    }

    public synchronized void setFrozen(UUID id, boolean frozen) {
        index.entries.computeIfPresent(id, (k, cell) -> {
            Entry e = cell.current;
            // Only an ACTIVE commit can end a persisted mutation.
            if (e.phase != Phase.MUTATING) cell.current = new Entry(e.island, e.hot, frozen ? Phase.FROZEN : Phase.ACTIVE, e.access);
            return cell;
        });
    }

    public synchronized void attach(Island expected, IslandData loaded) {
        Cell cell = index.entries.computeIfPresent(expected.id(), (k, current) -> {
            var e = current.current;
            if (e.phase == Phase.MUTATING || loaded.status() != IslandStatus.ACTIVE
                    || e.island != expected || !expected.equals(loaded.view())) throw new SkyProblem("errors.stale");
            current.current = new Entry(expected, loaded, e.phase, e.access);
            return current;
        });
        if (cell == null) throw new SkyProblem("errors.unavailable");
    }

    public synchronized void evict(UUID id, IslandData data) {
        index.entries.computeIfPresent(id, (k, cell) -> {
            Entry e = cell.current;
            if (e.hot == data) cell.current = new Entry(e.island, null, e.phase, e.access);
            return cell;
        });
    }

    public Set<UUID> members(UUID id) {
        var entry = entry(id);
        return entry == null ? Set.of() : entry.access.members();
    }

    public Entry requireActive(Island expected) {
        var entry = entry(expected.id());
        if (entry == null || entry.frozen()) throw new SkyProblem("errors.unavailable");
        if (!expected.equals(entry.island)) throw new SkyProblem("errors.stale");
        return entry;
    }

    public Set<UUID> requireMembers(Island expected) {
        return requireActive(expected).access.members();
    }

    public boolean locked(UUID island, int index) {
        var e = entry(island);
        return e == null || e.frozen() || e.access.locked(index);
    }

    public boolean banned(UUID island, UUID player) {
        var e = entry(island);
        return e != null && e.access.banned(player);
    }

    public IslandAccessSnapshot project(IslandData previous, IslandData next) {
        var existing = entry(previous.id());
        if (existing != null && existing.island.equals(previous.view())) return existing.access.revise(previous, next);
        return new IslandAccessSnapshot(next, index.policy);
    }

    public synchronized void update(IslandData next, Set<UUID> previous, IslandAccessSnapshot access) {
        Island island = next.view();
        UUID id = island.id();
        var current = next.members().keySet();
        boolean keepMembers = next.status() == IslandStatus.ACTIVE || next.status() == IslandStatus.MUTATING;
        for (UUID player : previous) {
            if (!keepMembers || !current.contains(player)) members.remove(player, id);
        }
        if (next.status() != IslandStatus.ACTIVE) islands.remove(id);
        if (keepMembers) {
            boolean active = next.status() == IslandStatus.ACTIVE;
            publish(island, active ? next : null, active ? Phase.ACTIVE : Phase.MUTATING, access);
            if (active) islands.put(id, island);
            else clearPresence(id);
            current.forEach(player -> members.put(player, id));
            return;
        }
        Cell removed = index.entries.remove(id);
        if (removed != null) {
            removed.current = new Entry(island, null, Phase.FROZEN, removed.current.access);
            long key = PackedPos.packChunk(island.area().gridX(), island.area().gridZ());
            index.shard(key).write(key, removed, true, live);
        }
        clearPresence(id);
    }

    private void clearPresence(UUID id) {
        Set<UUID> visitors = online.remove(id);
        if (visitors != null) {
            for (UUID player : visitors) {
                positions.computeIfPresent(player, (p, currentIsland) -> id.equals(currentIsland) ? null : currentIsland);
            }
        }
    }

    public @Nullable Entry atEntry(int x, int z) {
        Entry entry = cellEntry(x >> 4, z >> 4);
        return entry != null && entry.island.area().contains(x, z) ? entry : null;
    }

    public @Nullable Entry atChunk(int chunkX, int chunkZ) {
        Entry entry = cellEntry(chunkX, chunkZ);
        return entry != null && entry.island.area().containsChunk(chunkX, chunkZ) ? entry : null;
    }

    private @Nullable Entry cellEntry(int chunkX, int chunkZ) {
        long key = cellOf(chunkX, chunkZ);
        Cell cell = index.shard(key).cells.get(key);
        return cell == null ? null : cell.current;
    }

    public @Nullable Island at(int x, int z) {
        Entry entry = atEntry(x, z);
        return entry != null ? entry.island : null;
    }

    public @Nullable Island get(UUID id) {
        Entry entry = entry(id);
        return entry != null ? entry.island : null;
    }

    public @Nullable Island member(UUID player) {
        UUID id = members.get(player);
        return id == null ? null : get(id);
    }

    public Collection<Island> all() { return Collections.unmodifiableCollection(islands.values()); }

    public @Nullable UUID position(UUID player) { return positions.get(player); }

    /** Atomically updates both {@code positions} and {@code online} under the per-player bin lock. */
    public boolean track(UUID player, @Nullable UUID next) {
        if (Objects.equals(positions.get(player), next)) return true;
        UUID tracked = positions.compute(player, (key, old) -> {
            if (old != null && !old.equals(next)) removeOnline(old, player);
            if (next == null) return null;
            return next.equals(old) || addOnline(next, player) ? next : null;
        });
        return Objects.equals(tracked, next);
    }

    private void removeOnline(UUID island, UUID player) {
        online.computeIfPresent(island, (k, set) -> {
            set.remove(player);
            return set.isEmpty() ? null : set;
        });
    }

    private boolean addOnline(UUID island, UUID player) {
        var visitors = online.compute(island, (k, set) -> {
            if (!active(island)) return set;
            Set<UUID> players = set == null ? ConcurrentHashMap.newKeySet() : set;
            players.add(player);
            return players;
        });
        return visitors != null && visitors.contains(player);
    }

    public Set<UUID> occupiedIslands() { return Set.copyOf(online.keySet()); }

    public int visitors(Entry entry) {
        int count = 0;
        for (UUID id : online.getOrDefault(entry.id(), Set.of())) {
            if (entry.access().visitor(id) && !entry.access().banned(id)) count++;
        }
        return count;
    }

    public List<UUID> onlinePlayersOnIsland(UUID island) {
        return List.copyOf(online.getOrDefault(island, Set.of()));
    }
}
