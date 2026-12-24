package com.aether.sky.api;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.Reloadable;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.gameplay.economy.CurrencyId;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Scoped cross-plugin entry point published by AetherSky. */
@ThreadSafe
public interface SkyService {
    Registration bind(GameModeProfile profile);
    @Nullable GameModeProfile profile();
    boolean ready();
    /** Invokes {@code action} immediately if already ready, otherwise once startup completes. */
    Registration onReady(Runnable action);
    default Island require(Player player, String permission) {
        UUID id = player.getUniqueId();
        Island island = member(id);
        if (island == null) throw new SkyProblem("errors.membership");
        if (!permission.isEmpty() && !allowed(island.id(), id, permission)) throw new SkyProblem("errors.denied", permission);
        return island;
    }
    /** Cold-cache safe variant loading the member's island if evicted from the hot cache. */
    CompletableFuture<Island> requireAsync(Player player, String permission);
    SkyCommandRegistry commands();
    SkyViews views();
    IslandModifierService modifiers();
    CompletableFuture<Island> resize(UUID islandId, int newSizeChunks, @Nullable UUID actor);
    void previewExpansion(Player viewer, Island island, int nextSizeChunks);
    Collection<Island> islands();
    Collection<World> worlds();
    GameModeProfile.@Nullable Dimension dimension(World world);
    @Nullable Island island(UUID id);
    @Nullable Island member(UUID player);
    @Nullable Island at(UUID world, int blockX, int blockZ);
    CompletableFuture<Island> load(UUID island);
    /** Hot-cache lookup returning an empty set if the island is currently evicted. */
    Set<UUID> members(UUID island);
    /** Cold-cache safe member lookup loading the island when evicted. */
    CompletableFuture<Set<UUID>> membersAsync(UUID island);
    /** Hot-cache lookup returning {@code "visitor"} if the island is currently evicted. */
    String role(UUID island, UUID player);
    /** Cold-cache safe role lookup loading the island when evicted. */
    CompletableFuture<String> roleAsync(UUID island, UUID player);
    boolean banned(UUID island, UUID player);
    /** Hot-cache lookup returning {@code false} if the island is currently evicted. */
    boolean allowed(UUID island, UUID player, String permission);
    /** Cold-cache safe permission check loading the island when evicted. */
    CompletableFuture<Boolean> allowedAsync(UUID island, UUID player, String permission);
    void permission(String key, String parent);
    void memberPermission(String key, String parent, boolean grantedByDefault);
    int cap(Island island, String key, int fallback);
    default CompletableFuture<Boolean> visit(Player player, Island island, Location target) {
        return visit(player, island, target, () -> true);
    }
    CompletableFuture<Boolean> visit(Player player, Island island, Location target, BooleanSupplier eligible);
    <T> CompletableFuture<T> exclusive(Island expected, UUID actor, String permission, Supplier<CompletableFuture<T>> task);
    CompletableFuture<Void> dirty(UUID island, World world, long[] chunks, boolean biomes);
    CurrencyId currency();
    String formatMoney(long minor);
    default String formatMoney(long minor, @Nullable CurrencyId currency) { return formatMoney(minor); }
    default String formatPlainMoney(long minor) { return formatMoney(minor); }
    default String formatPlainMoney(long minor, @Nullable CurrencyId currency) { return formatPlainMoney(minor); }
    long parseMoney(String input);
    default long parseMoney(String input, @Nullable CurrencyId currency) { return parseMoney(input); }
    <T> CompletableFuture<T> spend(UUID payer, @Nullable UUID island, long amountMinor, String reason,
                                   Supplier<CompletableFuture<T>> action);
    default <T> CompletableFuture<T> spend(UUID payer, @Nullable UUID island, long amountMinor,
                                           @Nullable CurrencyId currency, String reason,
                                           Supplier<CompletableFuture<T>> action) {
        return spend(payer, island, amountMinor, reason, action);
    }
    default Registration registerReloadable(Reloadable reloadable) { return () -> {}; }
    void notifyPlayer(UUID player, String key, Object... args);
    void changed(@Nullable Island before, Island island, SkyEvents.Changed.Kind kind, @Nullable UUID actor);
    default void changed(Island island, SkyEvents.Changed.Kind kind, @Nullable UUID actor) {
        changed(null, island, kind, actor);
    }
    default void changed(Island island, SkyEvents.Changed.Kind kind) { changed(null, island, kind, null); }
    /** Registers an optional warp POI marker supplier consumed by map integrations. */
    default Registration registerMapPoiSource(String id, Supplier<List<MapPoi>> source) { return () -> {}; }
    /** Refreshes external web-map POI markers after warp or island visibility changes. */
    default void refreshMapPois() {}

    /** Public point of interest rendered on external web maps without coupling core to addons. */
    @ThreadSafe
    record MapPoi(String id, String world, double x, double y, double z, String label, String detail) {}
    Component message(@Nullable Player viewer, String key, Object... args);
    String text(@Nullable Player viewer, String key, Object... args);
    String language(UUID player);
    CompletableFuture<@Nullable UUID> findPlayerByName(String name);
    @Nullable String playerName(UUID player);
    CompletableFuture<Integer> playerStat(UUID player, String key);
    default CompletableFuture<Integer> incrementPlayerStat(UUID player, String key, int delta) {
        return CompletableFuture.completedFuture(0);
    }
    CompletableFuture<Void> clearPlayerStat(UUID player, String key);
}
