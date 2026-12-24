package com.aether.sky.app.grid;

import com.aether.core.spatial.PackedPos;
import com.aether.sky.api.Island;
import com.aether.sky.domain.SpiralGrid;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Tracks aligned island bounds, membership and current visitors. */
public final class IslandGridDirectory {
    private static final class Shard {
        private volatile Long2ObjectOpenHashMap<UUID> cells = new Long2ObjectOpenHashMap<>();
        synchronized void write(long key, UUID id, boolean remove, boolean live) {
            var next = live ? cells.clone() : cells;
            if (remove) next.remove(key, id);
            else next.put(key, id);
            cells = next;
        }
    }

    private final SpiralGrid grid;
    private final Shard[] shards = new Shard[256];
    private final Map<UUID, Island> islands = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> members = new ConcurrentHashMap<>();
    private final Map<UUID, Set<UUID>> bans = new ConcurrentHashMap<>();
    private final Map<UUID, Set<UUID>> online = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> positions = new ConcurrentHashMap<>();
    private volatile boolean live;

    public IslandGridDirectory(SpiralGrid grid) {
        this.grid = grid;
        java.util.Arrays.setAll(shards, ignored -> new Shard());
    }

    public void publish() { live = true; }

    private Shard shard(long key) {
        return shards[(int) it.unimi.dsi.fastutil.HashCommon.mix(key) & (shards.length - 1)];
    }

    public void put(Island island) {
        var previous = islands.put(island.id(), island);
        if (previous != null) return;
        long key = PackedPos.packChunk(island.area().gridX(), island.area().gridZ());
        shard(key).write(key, island.id(), false, live);
    }

    public void member(UUID player, UUID island) {
        if (islands.containsKey(island)) members.put(player, island);
    }

    public void indexBan(UUID island, UUID player) {
        if (live) throw new IllegalStateException("Directory already published");
        if (islands.containsKey(island)) bans.computeIfAbsent(island, ignored -> new java.util.HashSet<>()).add(player);
    }

    public boolean banned(UUID island, UUID player) {
        var blocked = bans.get(island);
        return blocked != null && blocked.contains(player);
    }

    public void update(Island island, Set<UUID> previous, Set<UUID> current, Set<UUID> blocked, boolean active) {
        UUID id = island.id();
        for (var player : previous) {
            if (!active || !current.contains(player)) members.remove(player, id);
        }
        if (active) {
            if (blocked.isEmpty()) bans.remove(id);
            else bans.put(id, Set.copyOf(blocked));
            put(island);
            current.forEach(player -> member(player, id));
        } else {
            islands.remove(id);
            bans.remove(id);
            long key = PackedPos.packChunk(island.area().gridX(), island.area().gridZ());
            shard(key).write(key, id, true, live);
            var visitors = online.remove(id);
            if (visitors != null) visitors.forEach(player -> positions.remove(player, id));
        }
    }

    public @Nullable Island at(int x, int z) {
        long key = grid.cell(x >> 4, z >> 4);
        UUID id = shard(key).cells.get(key);
        Island island = id == null ? null : islands.get(id);
        return island != null && island.area().contains(x, z) ? island : null;
    }

    public @Nullable Island get(UUID id) { return islands.get(id); }

    public @Nullable Island member(UUID player) {
        UUID id = members.get(player);
        return id == null ? null : get(id);
    }

    public Collection<Island> all() { return java.util.Collections.unmodifiableCollection(islands.values()); }

    public @Nullable UUID position(UUID player) { return positions.get(player); }

    public void track(UUID player, @Nullable UUID next) {
        UUID old = next == null ? positions.remove(player) : positions.put(player, next);
        if (old != null && !old.equals(next)) {
            online.computeIfPresent(old, (key, set) -> {
                set.remove(player);
                return set.isEmpty() ? null : set;
            });
        }
        if (next != null && !next.equals(old)) {
            online.compute(next, (key, set) -> {
                Set<UUID> players = set == null ? ConcurrentHashMap.newKeySet() : set;
                players.add(player);
                return players;
            });
        }
    }

    public List<UUID> onlinePlayersOnIsland(UUID island) {
        return List.copyOf(online.getOrDefault(island, Set.of()));
    }
}
