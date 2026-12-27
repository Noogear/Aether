package com.aether.sky.app;

import com.aether.core.spatial.PackedPos;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.domain.IslandStatus;
import com.aether.sky.domain.SpiralGrid;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Tracks aligned island bounds, membership, bans and atomic visitor presence. */
final class IslandGridDirectory {
    enum Phase { ACTIVE, FROZEN, MUTATING }

    /** One immutable revision for both spatial and ID lookups. */
    static final class Entry {
        final UUID id;
        final Island island;
        final @Nullable IslandData hot;
        final Phase phase;

        boolean frozen() { return phase != Phase.ACTIVE; }

        Entry(Island island, @Nullable IslandData hot, Phase phase) {
            this.id = island.id();
            this.island = island;
            this.hot = hot;
            this.phase = phase;
        }
    }

    private static final class Cell {
        volatile Entry current;
        volatile Set<UUID> team = Set.of();
        Cell(Entry current) { this.current = current; }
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
    private final Shard[] shards = new Shard[256];
    private final Map<UUID, Cell> entries = new ConcurrentHashMap<>();
    private final Map<UUID, Island> islands = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> members = new ConcurrentHashMap<>();
    private final Map<UUID, Set<UUID>> bans = new ConcurrentHashMap<>();
    private final Map<UUID, Map<String, Boolean>> worldLocks = new ConcurrentHashMap<>();
    private final Map<UUID, Set<UUID>> online = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> positions = new ConcurrentHashMap<>();
    private volatile boolean live;

    IslandGridDirectory(SpiralGrid grid) {
        this.grid = grid;
        int spacing = grid.spacing();
        this.halfSpacing = spacing >>> 1;
        this.pow2Shift = (spacing > 0 && (spacing & (spacing - 1)) == 0) ? Integer.numberOfTrailingZeros(spacing) : -1;
        java.util.Arrays.setAll(shards, ignored -> new Shard());
    }

    void publish() {
        entries.values().forEach(cell -> cell.team = Set.copyOf(cell.team));
        live = true;
    }

    private Shard shard(long key) {
        return shards[(int) it.unimi.dsi.fastutil.HashCommon.mix(key) & (shards.length - 1)];
    }

    private long cellOf(int chunkX, int chunkZ) {
        if (pow2Shift >= 0) {
            int gx = (chunkX + halfSpacing) >> pow2Shift;
            int gz = (chunkZ + halfSpacing) >> pow2Shift;
            return PackedPos.packChunk(gx, gz);
        }
        return grid.cell(chunkX, chunkZ);
    }

    void index(Island island) {
        if (live) throw new IllegalStateException("Directory already published");
        publish(island, null, Phase.ACTIVE);
        islands.put(island.id(), island);
    }

    private Cell publish(Island island, @Nullable IslandData data, Phase phase) {
        Cell cell = entries.compute(island.id(), (k, existing) -> {
            if (existing == null) return new Cell(new Entry(island, data, phase));
            boolean held = phase == Phase.ACTIVE && existing.current.frozen();
            existing.current = new Entry(island, data, held ? Phase.FROZEN : phase);
            return existing;
        });
        long key = PackedPos.packChunk(island.area().gridX(), island.area().gridZ());
        shard(key).write(key, cell, false, live);
        return cell;
    }

    @Nullable Entry entry(UUID id) {
        Cell cell = entries.get(id);
        return cell == null ? null : cell.current;
    }

    boolean active(UUID id) {
        var e = entry(id);
        return e != null && !e.frozen();
    }

    void setFrozen(UUID id, boolean frozen) {
        entries.computeIfPresent(id, (k, cell) -> {
            Entry e = cell.current;
            // Only an ACTIVE commit can end a persisted mutation.
            if (e.phase != Phase.MUTATING) cell.current = new Entry(e.island, e.hot, frozen ? Phase.FROZEN : Phase.ACTIVE);
            return cell;
        });
    }

    void attach(Island expected, IslandData loaded) {
        Cell cell = entries.computeIfPresent(expected.id(), (k, current) -> {
            var e = current.current;
            if (e.phase == Phase.MUTATING || loaded.status != IslandStatus.ACTIVE
                    || e.island != expected || !expected.equals(loaded.view())) throw new SkyProblem("errors.stale");
            current.current = new Entry(expected, loaded, e.phase);
            return current;
        });
        if (cell == null) throw new SkyProblem("errors.unavailable");
    }

    void evict(UUID id, IslandData data) {
        entries.computeIfPresent(id, (k, cell) -> {
            Entry e = cell.current;
            if (e.hot == data) cell.current = new Entry(e.island, null, e.phase);
            return cell;
        });
    }

    void indexMember(UUID player, UUID island) {
        if (live) throw new IllegalStateException("Directory already published");
        var cell = entries.get(island);
        if (cell == null) return;
        if (cell.team.isEmpty()) cell.team = new HashSet<>();
        cell.team.add(player);
        members.put(player, island);
    }

    Set<UUID> members(UUID id) {
        var cell = entries.get(id);
        return cell == null ? Set.of() : cell.team;
    }

    void indexBan(UUID island, UUID player) {
        if (live) throw new IllegalStateException("Directory already published");
        if (entries.containsKey(island)) bans.computeIfAbsent(island, ignored -> new HashSet<>()).add(player);
    }

    void indexWorldLock(UUID island, String worldKey, boolean locked) {
        if (live) throw new IllegalStateException("Directory already published");
        if (entries.containsKey(island)) {
            worldLocks.computeIfAbsent(island, ignored -> new java.util.HashMap<>()).put(worldKey, locked);
        }
    }

    boolean locked(UUID island, String worldKey, boolean defaultLocked) {
        Map<String, Boolean> locks = worldLocks.get(island);
        if (locks == null) return defaultLocked;
        Boolean state = locks.get(worldKey);
        return state != null ? state : defaultLocked;
    }

    boolean banned(UUID island, UUID player) {
        var blocked = bans.get(island);
        return blocked != null && blocked.contains(player);
    }

    void update(IslandData next, Set<UUID> previous) {
        Island island = next.view();
        UUID id = island.id();
        var current = next.members.keySet();
        boolean keepMembers = next.status == IslandStatus.ACTIVE || next.status == IslandStatus.MUTATING;
        for (UUID player : previous) {
            if (!keepMembers || !current.contains(player)) members.remove(player, id);
        }
        if (next.status == IslandStatus.ACTIVE) {
            var blocked = next.bans;
            var locks = next.worldLocks();
            if (blocked.isEmpty()) bans.remove(id);
            else bans.put(id, Set.copyOf(blocked));
            if (locks.isEmpty()) worldLocks.remove(id);
            else worldLocks.put(id, locks);
            var cell = publish(island, next, Phase.ACTIVE);
            islands.put(id, island);
            updateMembers(cell, id, current);
            return;
        }
        islands.remove(id);
        bans.remove(id);
        worldLocks.remove(id);
        clearPresence(id);
        if (next.status == IslandStatus.MUTATING) {
            var cell = publish(island, null, Phase.MUTATING);
            updateMembers(cell, id, current);
            return;
        }
        Cell removed = entries.remove(id);
        if (removed != null) {
            removed.current = new Entry(island, null, Phase.FROZEN);
            long key = PackedPos.packChunk(island.area().gridX(), island.area().gridZ());
            shard(key).write(key, removed, true, live);
        }
    }

    private void updateMembers(Cell cell, UUID id, Set<UUID> current) {
        if (cell.team.equals(current)) return;
        current.forEach(player -> members.put(player, id));
        cell.team = Set.copyOf(current);
    }

    private void clearPresence(UUID id) {
        Set<UUID> visitors = online.remove(id);
        if (visitors != null) {
            for (UUID player : visitors) {
                positions.computeIfPresent(player, (p, currentIsland) -> id.equals(currentIsland) ? null : currentIsland);
            }
        }
    }

    @Nullable Entry atEntry(int x, int z) {
        long key = cellOf(x >> 4, z >> 4);
        Cell cell = shard(key).cells.get(key);
        Entry entry = cell == null ? null : cell.current;
        return entry != null && entry.island.area().contains(x, z) ? entry : null;
    }

    @Nullable Island at(int x, int z) {
        Entry entry = atEntry(x, z);
        return entry != null ? entry.island : null;
    }

    @Nullable Island get(UUID id) {
        Entry entry = entry(id);
        return entry != null ? entry.island : null;
    }

    @Nullable Island member(UUID player) {
        UUID id = members.get(player);
        return id == null ? null : get(id);
    }

    Collection<Island> all() { return Collections.unmodifiableCollection(islands.values()); }

    @Nullable UUID position(UUID player) { return positions.get(player); }

    /** Atomically updates both {@code positions} and {@code online} under the per-player bin lock. */
    void track(UUID player, @Nullable UUID next) {
        if (Objects.equals(positions.get(player), next)) return;
        positions.compute(player, (key, old) -> {
            if (old != null && !old.equals(next)) removeOnline(old, player);
            if (next == null) return null;
            Entry entry = entry(next);
            if (entry == null || entry.frozen()) return null;
            if (!next.equals(old)) addOnline(next, player);
            return next;
        });
    }

    private void removeOnline(UUID island, UUID player) {
        online.computeIfPresent(island, (k, set) -> {
            set.remove(player);
            return set.isEmpty() ? null : set;
        });
    }

    private void addOnline(UUID island, UUID player) {
        online.compute(island, (k, set) -> {
            Set<UUID> players = set == null ? ConcurrentHashMap.newKeySet() : set;
            players.add(player);
            return players;
        });
    }

    List<UUID> onlinePlayersOnIsland(UUID island) {
        return List.copyOf(online.getOrDefault(island, Set.of()));
    }
}
