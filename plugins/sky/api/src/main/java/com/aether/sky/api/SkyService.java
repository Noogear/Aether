package com.aether.sky.api;

import com.aether.core.config.ConfigHandle;
import com.aether.core.config.YamlCodec;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.db.SqlSession;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.Reloadable;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.text.CompiledNamespace;
import com.aether.gameplay.economy.CurrencyId;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Scoped cross-plugin entry point published by AetherSky. */
@ThreadSafe
public interface SkyService {
    Registration bind(GameModeProfile profile);
    @Nullable GameModeProfile profile();
    AuditLogService audit();
    ActionHintRegistry hints();
    boolean ready();
    /** Publishes keys under {@code aethersky_<namespace>_}. Namespace names cannot contain underscores. */
    Registration registerPlaceholders(CompiledNamespace namespace);
    Registration registerWarpSign(Predicate<Block> bound);
    /** Invokes {@code action} immediately if already ready, otherwise once startup completes. */
    Registration onReady(Runnable action);
    /** Island ID after an authorized arrival, on the entering player's region. */
    Registration onIslandEnter(Consumer<UUID> listener);
    /** Snapshot of islands with at least one tracked player. */
    Set<UUID> occupiedIslands();
    Island require(Player player, String permission);
    SkyCommandRegistry commands();
    ProtectionRuleRegistry protectionRules();
    SkyViews views();
    IslandModifierService modifiers();
    /** Stages extension data for the reset transaction and publishes its cache changes on success. */
    record ResetChange(SqlSession.SqlVoidWork write, Runnable publish, boolean resetSize) {}
    /** Tracks the decision across a service restart without redoing a physical withdrawal. */
    interface Storage {
        Registration bind(IslandStorageParticipant participant);
        CompletableFuture<@Nullable Boolean> committed(UUID island, UUID operation);
    }
    Storage islandStorage();

    Registration onReset(String id, Function<Island, @Nullable ResetChange> prepare);

    /** Rechecks upgrade access and commits the tier alongside the new area under the island lock. */
    CompletableFuture<Island> expand(Island expected, UUID actor, int size, long price, SqlSession.SqlVoidWork tier, Runnable committed);
    /** Applies an administrative growth revision under the same allocation and size checks. */
    CompletableFuture<Island> expandSystem(Island expected, @Nullable UUID actor, int size, SqlSession.SqlVoidWork tier, Runnable committed);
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
    /** Last position accepted by the island presence tracker. */
    @Nullable Island currentIsland(UUID player);
    /** Candidate collaborators. Check trusted before delivery because grants expire without a snapshot swap. */
    Set<UUID> collaborators(UUID island);
    @Nullable Island at(UUID world, int blockX, int blockZ);
    /** Last member activity in epoch milliseconds, or zero outside the active directory. */
    long lastActiveAt(UUID island);
    /** Immutable membership directory snapshot, including islands whose detailed data is evicted. */
    Set<UUID> members(UUID island);
    /** Includes the owner, members and unexpired collaborators of an active island. */
    boolean trusted(UUID island, UUID player);
    /** Effective protection bypass, including the administrator's session toggle. */
    boolean bypass(Player player);
    /** Requires the same published revision and rejects an unavailable roster. */
    Set<UUID> requireMembers(Island expected);
    /** Immutable snapshot pairing a player's effective template key with its numeric ladder priority. */
    @ThreadSafe
    record TemplateRank(String template, int priority) {
        public static final TemplateRank VISITOR = new TemplateRank("visitor", 0);

        public TemplateRank {
            Objects.requireNonNull(template, "template");
            if (template.isBlank()) throw new IllegalArgumentException("template must not be blank");
        }
    }

    /** Returns the authorized member or opted-in collaborator rank from one published revision. */
    @Nullable TemplateRank authorizedRank(UUID island, UUID player, String permission, boolean includeCoop);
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
    /** Checks both ordinary permissions on the same island and policy revision. */
    boolean allowedBoth(UUID island, World world, UUID actor, String first, String second);
    /** Registers a spatial world-scoped permission under {@code parent}. */
    void worldPermission(String key, String parent);
    void islandPermission(String key, String parent, boolean membersOnly, boolean memberDefault);
    int cap(Island island, String key, int fallback);
    CompletableFuture<Boolean> visit(Player player, Island island, Location target, BooleanSupplier eligible);
    /** Runs an exclusive island operation verifying an island-wide permission (or empty permission for membership). */
    <T> CompletableFuture<T> exclusive(Island expected, UUID actor, String permission, Supplier<CompletableFuture<T>> task);
    /** Runs an exclusive island operation verifying a world-scoped permission in {@code worldKey}. */
    <T> CompletableFuture<T> exclusive(Island expected, String worldKey, UUID actor, String permission,
                                       Supplier<CompletableFuture<T>> task);
    /** Validates the source and destination within one exclusive operation. */
    <T> CompletableFuture<T> exclusiveMove(Island expected, String source, String destination, UUID actor, String permission,
                                  Supplier<CompletableFuture<T>> task);
    /** Runs an exclusive island operation under the island lock without player membership checks (admin/system tasks). */
    <T> CompletableFuture<T> exclusiveSystem(Island expected, Supplier<CompletableFuture<T>> task);
    CurrencyId currency();
    /** Returns the maximum single payment minor amount {@code actor} can currently afford for {@code island}. */
    CompletableFuture<Long> availableFundsAsync(UUID actor, @Nullable Island island);
    String formatMoney(long minor);
    String formatMoney(long minor, @Nullable CurrencyId currency);
    String formatPlainMoney(long minor);
    long parseMoney(String input);
    <T> CompletableFuture<T> spend(UUID payer, @Nullable UUID island, long amountMinor, String reason,
                                   Supplier<CompletableFuture<T>> action);
    /** The arrival receipt is part of settlement. A free action runs without a debit, journal entry or arrival callback. */
    <T> CompletableFuture<T> spend(UUID payer, @Nullable UUID island, long amountMinor,
                                   @Nullable CurrencyId currency, String reason,
                                   Function<UUID, CompletableFuture<T>> action, SqlSession.SqlVoidWork arrived);
    /** Installs one addon configuration in both the addon and Sky reload graphs. */
    <T> ConfigHandle<T> registerConfig(
            AetherPlugin addon, ComponentContext context, String id, String file, YamlCodec<T> codec,
            @Nullable Consumer<ConfigHandle.Builder<T>> customize
    );
    /** Registers an addon {@link Reloadable} (such as a directory config pack) in both reload graphs. */
    Registration registerReloadable(ComponentContext context, Reloadable reloadable);
    void notifyPlayer(UUID player, String key, Object... args);
    void changed(@Nullable Island before, Island island, SkyEvents.Changed.Kind kind, @Nullable UUID actor);
    /** Registers an optional warp POI marker supplier consumed by map integrations. */
    Registration registerMapPoiSource(String id, Supplier<List<MapPoi>> source);
    /** Refreshes external web-map POI markers after warp or island visibility changes. */
    void refreshMapPois();

    /** Public point of interest rendered on external web maps without coupling core to addons. */
    @ThreadSafe
    record MapPoi(String id, String world, double x, double y, double z, String label, String detail) {
        public MapPoi {
            if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
                throw new IllegalArgumentException("Non-finite marker coordinate");
            }
        }
    }
    Component message(String key, Object... args);
    String text(@Nullable Player viewer, String key, Object... args);
    /** Accepts a canonical UUID or a known player name. Unknown names fail with errors.player. */
    CompletableFuture<UUID> resolvePlayerId(String input);
    CompletableFuture<@Nullable UUID> findPlayerByName(String name);
    /** Online or cached only, suitable for synchronous rendering. */
    @Nullable String playerName(UUID player);
    /** Also resolves an offline player from durable storage. */
    CompletableFuture<@Nullable String> resolvePlayerName(UUID player);
    CompletableFuture<Integer> playerStat(UUID player, String key);
    CompletableFuture<Integer> incrementPlayerStat(UUID player, String key, int delta);
    CompletableFuture<Void> clearPlayerStat(UUID player, String key);
}
