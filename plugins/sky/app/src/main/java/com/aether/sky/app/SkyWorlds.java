package com.aether.sky.app;

import com.aether.core.db.SqlSession;
import com.aether.engine.scene.SceneOverlayKit;
import com.aether.engine.world.ChunkRegionScanner.RegionBox;
import com.aether.engine.world.VoidWorldGenerator;
import com.aether.gameplay.teleport.SafeTeleportService;
import com.aether.sky.api.GameModeProfile;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.policy.CompiledWorldPolicy;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Manages bound sky dimensions, canonical world keys, resizing, and expansion previews. */
final class SkyWorlds {
    record WorldEntry(
            World world, UUID uid, int voidY, String key, String worldName,
            String fullKey, GameModeProfile.Dimension dim, int index
    ) {}

    private final SkyRuntime sky;
    private final Map<String, IslandSpot> savedSpawn = new HashMap<>();
    private volatile WorldEntry[] entries = new WorldEntry[0];
    private volatile List<World> worldList = List.of();
    private volatile List<String> canonicalKeys = List.of();
    private volatile String primaryKey = "";

    SkyWorlds(SkyRuntime sky) {
        this.sky = sky;
    }

    Collection<World> all() { return worldList; }
    List<String> keys() { return canonicalKeys; }
    int worldCount() { return entries.length; }
    String primaryName() { return primaryKey; }

    void clear() {
        entries = new WorldEntry[0];
        worldList = List.of();
        canonicalKeys = List.of();
        primaryKey = "";
    }

    /** Resolves a bound Bukkit {@link World} to its canonical dimension key (e.g. {@code sky_nether}), or {@code null} if unmanaged. */
    @Nullable String canonicalKey(@Nullable World world) {
        if (world == null) return null;
        WorldEntry[] arr = entries;
        for (WorldEntry e : arr) {
            if (e.world == world) return e.key;
        }
        return null;
    }

    /** Resolves a dimension key, Bukkit world name, or {@code IslandSpot} namespaced key to the canonical key, or {@code null}. */
    @Nullable String canonicalKey(@Nullable String raw) {
        if (raw == null || raw.isEmpty()) return null;
        WorldEntry[] arr = entries;
        for (WorldEntry e : arr) {
            if (e.key.equals(raw) || e.worldName.equals(raw) || e.fullKey.equals(raw)) return e.key;
        }
        return null;
    }

    String requireCanonicalKey(String raw) {
        String resolved = canonicalKey(raw);
        if (resolved == null) throw new SkyProblem("errors.world");
        return resolved;
    }

    World.@Nullable Environment environmentOf(String worldKey) {
        String key = canonicalKey(worldKey);
        if (key == null) return null;
        for (WorldEntry e : entries) {
            if (e.key.equals(key)) return e.dim.environment();
        }
        return null;
    }

    String label(@Nullable Player viewer, String rawWorld) {
        String key = canonicalKey(rawWorld);
        String resolved = key != null ? key : rawWorld;
        String locale = viewer == null ? sky.config.defaultLocale() : sky.language(viewer.getUniqueId());
        CompiledWorldPolicy wp = sky.flags.worldPolicy(resolved);
        String exact = wp.exactDisplayName(locale);
        if (exact != null) return exact;
        if (sky.messages.hasKey(locale, "worlds." + resolved)) return sky.text(viewer, "worlds." + resolved);
        World.Environment env = environmentOf(resolved);
        if (env != null) return sky.text(viewer, "worlds." + env.name());
        String fallback = wp.fallbackDisplayName(sky.config.defaultLocale());
        return fallback != null ? fallback : resolved;
    }

    boolean managed(World world) { return canonicalKey(world) != null; }

    boolean managed(UUID id) {
        for (WorldEntry e : entries) {
            if (e.uid.equals(id)) return true;
        }
        return false;
    }

    int worldIndex(World world) {
        for (WorldEntry e : entries) {
            if (e.world == world) return e.index;
        }
        return -1;
    }

    int worldIndex(String raw) {
        for (WorldEntry e : entries) {
            if (e.key.equals(raw) || e.worldName.equals(raw) || e.fullKey.equals(raw)) return e.index;
        }
        return -1;
    }

    GameModeProfile.@Nullable Dimension dimension(World world) {
        for (WorldEntry e : entries) {
            if (e.world == world) return e.dim;
        }
        return null;
    }

    boolean belowVoid(UUID id, double y) {
        for (WorldEntry e : entries) {
            if (e.uid.equals(id)) return y < e.voidY;
        }
        return false;
    }

    void bind() {
        var specs = sky.mode().dimensions();
        WorldEntry[] next = new WorldEntry[specs.size()];
        World[] list = new World[specs.size()];
        String[] keys = new String[specs.size()];
        String normalKey = null;
        for (int i = 0; i < specs.size(); i++) {
            var spec = specs.get(i);
            var nsk = new NamespacedKey(sky.plugin, spec.name());
            World world = Bukkit.getWorld(nsk);
            if (world == null) {
                world = WorldCreator.ofKey(nsk).environment(spec.environment())
                        .generateStructures(false).generator(new VoidWorldGenerator(spec.biome())).createWorld();
            }
            if (world == null || !world.key().equals(nsk) || !VoidWorldGenerator.isEmptyGenerator(world)) {
                throw new IllegalStateException(sky.text(null, "generator-log", spec.name()));
            }
            if (world.equals(sky.spawn.getWorld())) throw new IllegalStateException(sky.text(null, "spawn-log"));
            VoidWorldGenerator.applyDefaults(world);
            UUID uid = world.getUID();
            for (int j = 0; j < i; j++) {
                if (next[j].uid.equals(uid)) throw new IllegalStateException("Duplicate dimensions");
            }
            next[i] = new WorldEntry(world, uid, world.getMinHeight() - 2, spec.name(),
                    world.getName(), world.key().toString(), spec, i);
            list[i] = world;
            keys[i] = spec.name();
            if (spec.environment() == World.Environment.NORMAL && normalKey == null) normalKey = spec.name();
        }
        if (normalKey == null) throw new SkyProblem("dimension-log", World.Environment.NORMAL);
        entries = next;
        worldList = List.of(list);
        canonicalKeys = List.of(keys);
        primaryKey = normalKey;
    }

    World byName(String raw) {
        for (WorldEntry e : entries) {
            if (e.key.equals(raw) || e.worldName.equals(raw) || e.fullKey.equals(raw)) return e.world;
        }
        throw new IllegalArgumentException(sky.text(null, "world-log", raw));
    }

    World byEnvironment(World.Environment env) {
        for (WorldEntry e : entries) {
            if (e.dim.environment() == env) return e.world;
        }
        throw new SkyProblem("dimension-log", env);
    }

    CompletableFuture<Island> resize(UUID islandId, int newSizeChunks, @Nullable UUID actor) {
        return sky.repo.locked(islandId, () -> sky.repo.load(islandId).thenCompose(old -> {
            if (newSizeChunks == old.area.sizeChunks()) return CompletableFuture.completedFuture(old.view());
            return sky.repo.save(old, expanded(old, newSizeChunks), actor, SkyEvents.Changed.Kind.RESIZE).thenApply(IslandData::view);
        }));
    }

    private IslandData expanded(IslandData old, int size) {
        int checked = sky.repo.store.grid.checkedSize(size);
        if (checked <= old.area.sizeChunks()) throw new SkyProblem("errors.shrink");
        IslandData next = old.copy();
        next.area = old.area.resize(checked);
        return next;
    }

    CompletableFuture<Island> expand(IslandData old, UUID actor, int size, long price,
                                      SqlSession.SqlVoidWork tier, Runnable committed) {
        IslandData next = expanded(old, size);
        return sky.payments.purchase(actor, old.view(), price, null, "upgrade/size", delivered ->
                sky.repo.save(old, next, actor, SkyEvents.Changed.Kind.RESIZE, session -> {
                    tier.execute(session);
                    delivered.execute(session);
                }, committed)).thenApply(IslandData::view);
    }

    void previewExpansion(Player viewer, Island island, int nextSizeChunks) {
        if (!managed(viewer.getWorld().getUID())
                || !island.area().contains(viewer.getLocation().getBlockX(), viewer.getLocation().getBlockZ())) {
            throw new SkyProblem("errors.preview");
        }
        int checked = sky.repo.store.grid.checkedSize(nextSizeChunks);
        Island.Area expanded = island.area().resize(checked);
        int y = viewer.getLocation().getBlockY();
        RegionBox box = new RegionBox(expanded.minX(), y - 2, expanded.minZ(), expanded.maxX(), y + 6, expanded.maxZ());
        var scene = sky.plugin.get(SceneOverlayKit.class).selection(viewer.getUniqueId(), viewer.getWorld(), box);
        sky.blueprints.showOverlay(viewer, scene::close, 200);
    }

    void readSpawn(SqlSession s) {
        var row = s.queryOne("SELECT meta_value FROM " + sky.storage().tables().system + " WHERE meta_key='server_spawn'",
                SqlSession.ParamBinder.NONE, r -> r.getString(1));
        if (row != null) IslandBinary.homes(Base64.getDecoder().decode(row), savedSpawn);
    }

    void applySpawn() {
        var home = savedSpawn.get("server_spawn");
        if (home == null) return;
        World world = null;
        for (World w : Bukkit.getWorlds()) {
            if (home.matches(w)) {
                world = w;
                break;
            }
        }
        if (world == null || managed(world)) {
            sky.plugin.getSLF4JLogger().warn("Ignoring persisted server_spawn on missing or managed world '{}'", home.world());
            return;
        }
        sky.spawn = home.location(world);
    }

    void setSpawn(Player player) {
        Location pos = player.getLocation();
        if (managed(pos.getWorld())) throw new SkyProblem("spawn-outside");
        var options = new SafeTeleportService.Options(0, 0, false);
        sky.teleports.find(pos, options, loc -> loc.getBlockY() == pos.getBlockY()).thenCompose(safe -> {
            if (safe == null) throw new SkyProblem("spawn-outside");
            byte[] bytes = IslandBinary.homes(Map.of("server_spawn", IslandSpot.at(safe)));
            return sky.db().writeVoidAsync(s -> {
                s.update("DELETE FROM " + sky.storage().tables().system + " WHERE meta_key='server_spawn'", SqlSession.ParamBinder.NONE);
                s.update("INSERT INTO " + sky.storage().tables().system + "(meta_key,meta_value) VALUES('server_spawn',?)",
                        q -> q.setString(1, Base64.getEncoder().encodeToString(bytes)));
            }).thenRun(() -> sky.spawn = safe);
        }).thenRun(() -> player.sendMessage(sky.message(player, "admin-spawn")))
                .exceptionally(ex -> sky.commands.failure(player, ex));
    }

    CompletableFuture<Boolean> spawn(Player player) {
        return sky.teleports.teleport(player, sky.spawn, SafeTeleportService.Options.IMMEDIATE);
    }
}
