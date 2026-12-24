package com.aether.sky.api;

import com.aether.core.db.DatabasePool;
import com.aether.core.kernel.ResourceScope.Registration;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/** Scoped cross-plugin entry point published by AetherSky. */
public interface SkyService {
    Registration bind(GameModeProfile profile);
    @Nullable GameModeProfile profile();
    boolean ready();
    DatabasePool storage();
    Registration initialize(String name, com.aether.core.db.SqlSession.SqlVoidWork loader);
    String table(String logicalName);
    boolean welcomeEnabled();
    default Island require(Player player, String permission) {
        var id = player.getUniqueId();
        Island island = member(id);
        if (island == null) throw new SkyProblem("errors.membership");
        if (!permission.isEmpty() && !allowed(island.id(), id, permission)) throw new SkyProblem("errors.denied", permission);
        return island;
    }
    SkyCommandRegistry commands();
    SkyViews views();
    IslandGeometryService geometry();
    IslandModifierService modifiers();
    Collection<Island> islands();
    Collection<World> worlds();
    GameModeProfile.Dimension dimension(World world);
    @Nullable Island island(UUID id);
    @Nullable Island member(UUID player);
    @Nullable Island at(UUID world, int blockX, int blockZ);
    CompletableFuture<Island> load(UUID island);
    Set<UUID> members(UUID island);
    String role(UUID island, UUID player);
    boolean banned(UUID island, UUID player);
    boolean allowed(UUID island, UUID player, String permission);
    void permission(String key, String parent);
    /** Restricts the flag to formal members. New member and manager roles may start with an explicit grant. */
    void memberPermission(String key, String parent, boolean grantedByDefault);
    int cap(Island island, String key, int fallback);
    default CompletableFuture<Boolean> visit(Player player, Island island, Location target) {
        return visit(player, island, target, () -> true);
    }
    /** Checks additional thread-safe access conditions during the search and immediately before teleporting. */
    CompletableFuture<Boolean> visit(Player player, Island island, Location target, java.util.function.BooleanSupplier eligible);
    <T> CompletableFuture<T> exclusive(Island expected, UUID actor, String permission, Supplier<CompletableFuture<T>> task);
    CompletableFuture<Void> dirty(UUID island, World world, long[] chunks, boolean biomes);
    <T> CompletableFuture<T> spend(UUID payer, @Nullable UUID island, long amountMinor, String reason,
                                   Supplier<CompletableFuture<T>> action);
    void notifyPlayer(UUID player, String key, Object... args);
    void changed(Island island, SkyChangeEvent.Kind kind);
    String text(@Nullable Player viewer, String key, Object... args);
    String language(UUID player);
    int resets(UUID player);
    CompletableFuture<Void> clearResets(UUID player);
    CompletableFuture<List<String>> snapshots(UUID island);
}
