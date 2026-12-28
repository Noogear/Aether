package com.aether.sky.app.world;

import com.aether.core.db.SqlSession;
import com.aether.gameplay.teleport.SafeTeleportService;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.storage.IslandSpotCodec;
import com.aether.sky.app.storage.SkySchema;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** Persists the server spawn and teleports players there. */
public final class ServerSpawn {
    private final WorldDirectory worlds;
    private final SafeTeleportService teleports;
    private final Logger logger;
    private volatile Location location;
    private @Nullable IslandSpot saved;

    public ServerSpawn(WorldDirectory worlds, SafeTeleportService teleports, Logger logger) {
        this.worlds = worlds;
        this.teleports = teleports;
        this.logger = logger;
    }

    public void reset() { location = Bukkit.getWorlds().getFirst().getSpawnLocation(); }
    public Location location() { return location; }

    public void read(SqlSession s, SkySchema schema) {
        var row = s.queryOne("SELECT meta_value FROM " + schema.system + " WHERE meta_key='server_spawn'",
                SqlSession.ParamBinder.NONE, r -> r.getString(1));
        if (row == null) {
            saved = null;
            return;
        }
        var savedSpawn = new HashMap<String, IslandSpot>();
        IslandSpotCodec.decodeHomes(Base64.getDecoder().decode(row), savedSpawn);
        if (savedSpawn.size() != 1 || !savedSpawn.containsKey("server_spawn")) {
            throw new IllegalStateException("Invalid server spawn record");
        }
        saved = savedSpawn.get("server_spawn");
    }

    public void apply() {
        var home = saved;
        if (home == null) return;
        World world = null;
        for (World w : Bukkit.getWorlds()) {
            if (home.matches(w)) {
                world = w;
                break;
            }
        }
        if (world == null || worlds.managed(world)) {
            logger.warn("Ignoring persisted server_spawn on missing or managed world '{}'", home.world());
            return;
        }
        location = home.location(world);
    }

    public CompletableFuture<Void> clear(SkySchema schema) {
        Location fallback = Bukkit.getWorlds().getFirst().getSpawnLocation();
        return schema.db.writeVoidAsync(s -> s.update("DELETE FROM " + schema.system
                + " WHERE meta_key='server_spawn'", SqlSession.ParamBinder.NONE)).thenRun(() -> location = fallback);
    }

    public CompletableFuture<Void> set(Player player, SkySchema schema) {
        Location pos = player.getLocation();
        if (worlds.managed(pos.getWorld())) throw new SkyProblem("spawn-outside");
        var options = SafeTeleportService.Options.COLUMN;
        return teleports.find(pos, options, (x, y, z) -> Math.floor(y) == pos.getBlockY()).thenCompose(safe -> {
            if (safe == null) throw new SkyProblem("spawn-outside");
            byte[] bytes = IslandSpotCodec.encodeHomes(Map.of("server_spawn", IslandSpot.at(safe)));
            return schema.db.writeVoidAsync(s -> {
                s.update("DELETE FROM " + schema.system + " WHERE meta_key='server_spawn'", SqlSession.ParamBinder.NONE);
                s.update("INSERT INTO " + schema.system + "(meta_key,meta_value) VALUES('server_spawn',?)",
                        q -> q.setString(1, Base64.getEncoder().encodeToString(bytes)));
            }).thenRun(() -> location = safe);
        });
    }

    public CompletableFuture<Boolean> teleport(Player player) {
        return teleports.teleport(player, location, SafeTeleportService.Options.IMMEDIATE);
    }
}
