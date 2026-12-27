package com.aether.sky.app.grid;

import com.aether.core.spatial.PackedPos;
import com.aether.sky.api.Island;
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
public final class IslandGridDirectory {
    /** Directory visibility state aligned with {@code IslandStatus} membership locking. */
    public enum Presence { ACTIVE, FROZEN, REMOVED }

    /** Single-indirection cell record collapsing island, hot cache, and freeze lookups into one map probe. */
    public static final class Entry {
        public final UUID id;
        public volatile Island island;
        public volatile @Nullable Object hot;
        public volatile boolean frozen;

        Entry(Island island) {
            this.id = island.id();
            this.island = island;
        }
    }

    private static final class Shard {
        private volatile Long2ObjectOpenHashMap<Entry> cells = new Long2ObjectOpenHashMap<>();
        synchronized void write(long key, Entry entry, boolean remove, boolean live) {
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
    private final Map<UUID, Entry> entries = new ConcurrentHashMap<>();
    private final Map<UUID, Island> islands = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> members = new ConcurrentHashMap<>();
    private final Map<UUID, Set<UUID>> bans = new ConcurrentHashMap<>();
    private final Map<UUID, Map<String, Boolean>> worldLocks = new ConcurrentHashMap<>();
    private final Map<UUID, Set<UUID>> online = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> positions = new ConcurrentHashMap<>();
    private volatile boolean live;

    public IslandGridDirectory(SpiralGrid grid) {
        this.grid = grid;
        int spacing = grid.spacing();
        this.halfSpacing = spacing >>> 1;
        this.pow2Shift = (spacing > 0 && (spacing & (spacing - 1)) == 0) ? Integer.numberOfTrailingZeros(spacing) : -1;
        java.util.Arrays.setAll(shards, ignored -> new Shard());
    }

    public void publish() { live = true; }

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

    public Entry put(Island island) {
        UUID id = island.id();
        Entry entry = entries.compute(id, (k, existing) -> {
            if (existing != null) {
                existing.island = island;
                return existing;
            }
            return new Entry(island);
        });
        islands.put(id, island);
        long key = PackedPos.packChunk(island.area().gridX(), island.area().gridZ());
        shard(key).write(key, entry, false, live);
        return entry;
    }

    public @Nullable Entry entry(UUID id) { return entries.get(id); }

    public void setFrozen(UUID id, boolean frozen) {
        Entry entry = entries.get(id);
        if (entry != null) entry.frozen = frozen;
    }

    public void member(UUID player, UUID island) {
        if (entries.containsKey(island)) members.put(player, island);
    }

    public void indexBan(UUID island, UUID player) {
        if (live) throw new IllegalStateException("Directory already published");
        if (entries.containsKey(island)) bans.computeIfAbsent(island, ignored -> new HashSet<>()).add(player);
    }

    public void indexWorldLock(UUID island, String worldKey, boolean locked) {
        if (live) throw new IllegalStateException("Directory already published");
        if (entries.containsKey(island)) {
            worldLocks.computeIfAbsent(island, ignored -> new java.util.HashMap<>()).put(worldKey, locked);
        }
    }

    public boolean locked(UUID island, String worldKey, boolean defaultLocked) {
        Map<String, Boolean> locks = worldLocks.get(island);
        if (locks == null) return defaultLocked;
        Boolean state = locks.get(worldKey);
        return state != null ? state : defaultLocked;
    }

    public boolean banned(UUID island, UUID player) {
        var blocked = bans.get(island);
        return blocked != null && blocked.contains(player);
    }

    public void update(
            Island island, Set<UUID> previous, Set<UUID> current,
            Set<UUID> blocked, Map<String, Boolean> locks, Presence presence
    ) {
        UUID id = island.id();
        boolean keepMembers = presence != Presence.REMOVED;
        for (UUID player : previous) {
            if (!keepMembers || !current.contains(player)) members.remove(player, id);
        }
        if (presence == Presence.ACTIVE) {
            if (blocked.isEmpty()) bans.remove(id);
            else bans.put(id, Set.copyOf(blocked));
            if (locks.isEmpty()) worldLocks.remove(id);
            else worldLocks.put(id, Map.copyOf(locks));
            put(island);
            current.forEach(player -> member(player, id));
            return;
        }
        islands.remove(id);
        bans.remove(id);
        worldLocks.remove(id);
        clearPresence(id);
        if (presence == Presence.FROZEN) {
            putFrozen(island);
            current.forEach(player -> member(player, id));
            return;
        }
        Entry removed = entries.remove(id);
        if (removed != null) {
            removed.hot = null;
            long key = PackedPos.packChunk(island.area().gridX(), island.area().gridZ());
            shard(key).write(key, removed, true, live);
        }
    }

    private void putFrozen(Island island) {
        UUID id = island.id();
        Entry entry = entries.compute(id, (k, existing) -> {
            if (existing != null) {
                existing.island = island;
                existing.frozen = true;
                existing.hot = null;
                return existing;
            }
            Entry created = new Entry(island);
            created.frozen = true;
            return created;
        });
        long key = PackedPos.packChunk(island.area().gridX(), island.area().gridZ());
        shard(key).write(key, entry, false, live);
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
        long key = cellOf(x >> 4, z >> 4);
        Entry entry = shard(key).cells.get(key);
        return entry != null && entry.island.area().contains(x, z) ? entry : null;
    }

    public @Nullable Island at(int x, int z) {
        Entry entry = atEntry(x, z);
        return entry != null ? entry.island : null;
    }

    public @Nullable Island get(UUID id) {
        Entry entry = entries.get(id);
        return entry != null ? entry.island : null;
    }

    public @Nullable Island member(UUID player) {
        UUID id = members.get(player);
        return id == null ? null : get(id);
    }

    public Collection<Island> all() { return Collections.unmodifiableCollection(islands.values()); }

    public @Nullable UUID position(UUID player) { return positions.get(player); }

    /** Atomically updates both {@code positions} and {@code online} under the per-player bin lock. */
    public void track(UUID player, @Nullable UUID next) {
        if (Objects.equals(positions.get(player), next)) return;
        positions.compute(player, (key, old) -> {
            if (old != null && !old.equals(next)) removeOnline(old, player);
            if (next == null) return null;
            Entry entry = entries.get(next);
            if (entry == null || entry.frozen) return null;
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

    public List<UUID> onlinePlayersOnIsland(UUID island) {
        return List.copyOf(online.getOrDefault(island, Set.of()));
    }
}
