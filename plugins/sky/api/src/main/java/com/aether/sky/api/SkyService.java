package com.aether.sky.api;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.db.SqlSession;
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
import java.util.function.Function;

/** Scoped cross-plugin entry point published by AetherSky. */
@ThreadSafe
public interface SkyService {
    Registration bind(GameModeProfile profile);
    @Nullable GameModeProfile profile();
    boolean ready();
    /** Invokes {@code action} immediately if already ready, otherwise once startup completes. */
    Registration onReady(Runnable action);
    Island require(Player player, String permission);
    /** Cold-cache safe variant loading the member's island if evicted from the hot cache. */
    CompletableFuture<Island> requireAsync(Player player, String permission);
    SkyCommandRegistry commands();
    SkyViews views();
    IslandModifierService modifiers();
    CompletableFuture<Island> resize(UUID islandId, int newSizeChunks, @Nullable UUID actor);
    /** Stages extension data for the reset transaction and publishes its cache changes on success. */
    record ResetChange(SqlSession.SqlVoidWork write, Runnable publish, boolean resetSize) {}
    Registration onReset(String id, Function<Island, @Nullable ResetChange> prepare);

    /** Rechecks upgrade access and commits the tier alongside the new area under the island lock. */
    CompletableFuture<Island> expand(Island expected, UUID actor, int size, long price, SqlSession.SqlVoidWork tier, Runnable committed);
    /** Persists a paid update in the shared Sky database. Call inside the island's exclusive operation. */
    CompletableFuture<Void> purchase(UUID actor, Island island, long amount, String reason, SqlSession.SqlVoidWork update);
    void previewExpansion(Player viewer, Island island, int nextSizeChunks);
    Collection<Island> islands();
    Collection<World> worlds();
    /** Canonical dimension key of the primary (NORMAL) sky world. */
    String primaryWorld();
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
    /** Hot-cache lookup returning the player's role priority (0 if visitor or evicted). */
    int rolePriority(UUID island, UUID player);
    /** Cold-cache safe role lookup loading the island when evicted. */
    CompletableFuture<String> roleAsync(UUID island, UUID player);
    boolean banned(UUID island, UUID player);
    /** Returns whether visitor access is locked in {@code worldKey} (dimension key, world name, or namespaced key). */
    boolean locked(UUID island, String worldKey);
    /** Returns whether visitor access is locked in {@code world}. */
    boolean locked(UUID island, World world);
    /** Hot-cache check for an island-wide permission (fails fast if {@code permission} is world-scoped). */
    boolean allowed(UUID island, UUID player, String permission);
    /** Hot-cache check for a world-scoped or island-wide permission in {@code world}. */
    boolean allowed(UUID island, World world, UUID player, String permission);
    /** Hot-cache check for a world-scoped or island-wide permission in {@code worldKey}. */
    boolean allowed(UUID island, String worldKey, UUID player, String permission);
    /** Cold-cache safe check for an island-wide permission (fails fast if {@code permission} is world-scoped). */
    CompletableFuture<Boolean> allowedAsync(UUID island, UUID player, String permission);
    /** Cold-cache safe check for a world-scoped or island-wide permission in {@code world}. */
    CompletableFuture<Boolean> allowedAsync(UUID island, World world, UUID player, String permission);
    void permission(String key, String parent);
    /** Registers a spatial world-scoped permission under {@code parent}. */
    void worldPermission(String key, String parent);
    void memberPermission(String key, String parent, boolean grantedByDefault);
    int cap(Island island, String key, int fallback);
    default CompletableFuture<Boolean> visit(Player player, Island island, Location target) {
        return visit(player, island, target, () -> true);
    }
    CompletableFuture<Boolean> visit(Player player, Island island, Location target, BooleanSupplier eligible);
    /** Runs an exclusive island operation verifying an island-wide permission (or empty permission for membership). */
    <T> CompletableFuture<T> exclusive(Island expected, UUID actor, String permission, Supplier<CompletableFuture<T>> task);
    /** Runs an exclusive island operation verifying a world-scoped permission in {@code worldKey}. */
    <T> CompletableFuture<T> exclusive(Island expected, String worldKey, UUID actor, String permission,
                                       Supplier<CompletableFuture<T>> task);
    /** Runs an exclusive island operation under the island lock without player membership checks (admin/system tasks). */
    <T> CompletableFuture<T> exclusiveSystem(Island expected, Supplier<CompletableFuture<T>> task);
    CompletableFuture<Void> dirty(UUID island, World world, long[] chunks, boolean biomes);
    CurrencyId currency();
    String formatMoney(long minor);
    String formatMoney(long minor, @Nullable CurrencyId currency);
    default String formatPlainMoney(long minor) { return formatMoney(minor); }
    String formatPlainMoney(long minor, @Nullable CurrencyId currency);
    long parseMoney(String input);
    long parseMoney(String input, @Nullable CurrencyId currency);
    <T> CompletableFuture<T> spend(UUID payer, @Nullable UUID island, long amountMinor, String reason,
                                   Supplier<CompletableFuture<T>> action);
    <T> CompletableFuture<T> spend(UUID payer, @Nullable UUID island, long amountMinor,
                                   @Nullable CurrencyId currency, String reason,
                                   Function<UUID, CompletableFuture<T>> action);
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
    CompletableFuture<Integer> incrementPlayerStat(UUID player, String key, int delta);
    CompletableFuture<Void> clearPlayerStat(UUID player, String key);
}
