package com.aether.gameplay.teleport;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.spatial.ChunkColumnProbe;
import com.aether.engine.ui.hud.HudArbitrator;
import com.aether.gameplay.managedblock.ManagedBlockService;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/** Searches for a standable location on owning regions and commits teleportation on the player's scheduler. */
@ThreadSafe
public final class SafeTeleportService {
    /** Sealed outcome returned by {@link #teleportDetailed}. */
    public sealed interface Result permits Result.Success, Result.Failed {
        /** Failure categories for cancelled or blocked teleport attempts. */
        enum Reason { MOVED_DURING_WARMUP, DAMAGED_DURING_WARMUP, DENIED, NO_SAFE_SPOT, OFFLINE }

        /** Returned once the player is committed to a safe destination. */
        record Success(Location destination, boolean temporaryPlatform) implements Result {}

        /** Returned when teleportation did not complete. */
        record Failed(Reason reason, @Nullable String detail) implements Result {
            public Failed(Reason reason) { this(reason, null); }
        }

        default boolean succeeded() { return this instanceof Success; }
    }

    /** Limits the horizontal search and controls warmup cancellation and temporary floors. */
    public record Options(int radius, int warmupTicks, boolean platform) {
        public static final Options IMMEDIATE = new Options(16, 0, true);
        public Options {
            if (radius < 0 || radius > 32 || warmupTicks < 0) throw new IllegalArgumentException("Invalid teleport options");
        }
    }

    private static final Key WARMUP_HUD = Key.key("aether", "teleport_warmup");
    private static final Key PLATFORM_HUD = Key.key("aether", "teleport_platform");
    private static final Result.Failed FAILED_MOVED = new Result.Failed(Result.Reason.MOVED_DURING_WARMUP);
    private static final Result.Failed FAILED_DAMAGED = new Result.Failed(Result.Reason.DAMAGED_DURING_WARMUP);
    private static final Result.Failed FAILED_DENIED = new Result.Failed(Result.Reason.DENIED);
    private static final Result.Failed FAILED_NO_SPOT = new Result.Failed(Result.Reason.NO_SAFE_SPOT);
    private static final Result.Failed FAILED_OFFLINE = new Result.Failed(Result.Reason.OFFLINE);

    private record SearchHit(Location location, boolean temporaryPlatform) {}

    private static final class Warmup {
        final Location origin;
        final CompletableFuture<Result> ready = new CompletableFuture<>();
        final AtomicBoolean done = new AtomicBoolean();
        final AtomicReference<@Nullable Registration> ticker = new AtomicReference<>();
        final AtomicReference<@Nullable Registration> timer = new AtomicReference<>();

        Warmup(Location origin) { this.origin = origin; }

        void setHandle(AtomicReference<@Nullable Registration> slot, Registration handle) {
            if (!slot.compareAndSet(null, handle) || done.get()) handle.close();
        }

        void closeHandles() {
            Registration t = ticker.getAndSet(null);
            if (t != null) t.close();
            Registration d = timer.getAndSet(null);
            if (d != null) d.close();
        }
    }

    static final class TeleportState {
        final UUID playerId;
        final AtomicReference<@Nullable Warmup> warmup = new AtomicReference<>();
        final AtomicReference<@Nullable Registration> platformCountdown = new AtomicReference<>();
        volatile long landingUntilNanos;

        TeleportState(UUID playerId) { this.playerId = playerId; }
    }

    private final AetherScheduler scheduler;
    private final ManagedBlockService blocks;
    private final @Nullable HudArbitrator hud;
    private final SessionRegistry sessions;
    private final SessionKey<TeleportState> stateKey;

    public SafeTeleportService(AetherScheduler scheduler, ManagedBlockService blocks) {
        this(scheduler, blocks, null, SessionRegistry.forStandalone());
    }

    public SafeTeleportService(AetherScheduler scheduler, ManagedBlockService blocks, @Nullable HudArbitrator hud) {
        this(scheduler, blocks, hud, SessionRegistry.forStandalone());
    }

    public SafeTeleportService(
            AetherScheduler scheduler, ManagedBlockService blocks, @Nullable HudArbitrator hud, SessionRegistry sessions
    ) {
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.blocks = Objects.requireNonNull(blocks, "blocks");
        this.hud = hud;
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        this.stateKey = sessions.keys().register("aether:teleport_state", null, this::detachState, false);
    }

    static boolean isUnsafeFloorName(String name) { return SafeFloorProbe.isUnsafeFloorName(name); }

    public Registration registerEvents(Plugin owner) {
        Listener listener = new Listener() {
            @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
            public void damage(EntityDamageEvent event) {
                if (!(event.getEntity() instanceof Player player)) return;
                TeleportState state = findState(player.getUniqueId());
                if (state == null) return;
                if (event.getCause() == EntityDamageEvent.DamageCause.FALL) {
                    long until = state.landingUntilNanos;
                    state.landingUntilNanos = 0L;
                    if (until != 0L && (until - System.nanoTime()) > 0L) {
                        event.setCancelled(true);
                        return;
                    }
                }
                cancel(player.getUniqueId(), state, FAILED_DAMAGED);
            }
        };
        owner.getServer().getPluginManager().registerEvents(listener, owner);
        return () -> {
            HandlerList.unregisterAll(listener);
            sessions.keys().unregister(stateKey);
        };
    }

    public void protectFall(Player player) {
        markFallProtected(player, sessions, stateKey);
    }

    static SessionKey<TeleportState> registerStateKey(SessionRegistry sessions, java.util.function.Consumer<TeleportState> onDetach) {
        return sessions.keys().register("aether:teleport_state", null, onDetach, false);
    }

    static void markFallProtected(Player player, SessionRegistry sessions, SessionKey<TeleportState> key) {
        player.setFallDistance(0);
        TeleportState state = stateOf(sessions, key, player.getUniqueId());
        if (state != null) state.landingUntilNanos = System.nanoTime() + 4_000_000_000L;
    }

    public CompletableFuture<Boolean> teleport(Player player, Location target, Options options) {
        return teleport(player, target, options, location -> true);
    }

    public CompletableFuture<Boolean> teleport(Player player, Location target, Options options, Predicate<Location> allowed) {
        return teleportDetailed(player, target, options, allowed).thenApply(Result::succeeded);
    }

    public CompletableFuture<Result> teleportDetailed(
            Player player, Location target, Options options, Predicate<Location> allowed
    ) {
        Location anchor = target.clone();
        anchor.checkFinite();
        return scheduler.supplyOnEntity(player, () -> warmup(player, options.warmupTicks()))
                .thenCompose(ready -> ready)
                .thenCompose(status -> !status.succeeded()
                        ? CompletableFuture.completedFuture(status)
                        : findHit(anchor, options, allowed).thenCompose(hit -> commitTeleport(player, hit, allowed)));
    }

    public CompletableFuture<@Nullable Location> find(Location target, Options options, Predicate<Location> allowed) {
        Location anchor = target.clone();
        anchor.checkFinite();
        return findHit(anchor, options, allowed).thenApply(hit -> hit == null ? null : hit.location());
    }

    private CompletableFuture<Result> commitTeleport(
            Player player, @Nullable SearchHit hit, Predicate<Location> allowed
    ) {
        if (hit == null) return CompletableFuture.completedFuture(FAILED_NO_SPOT);
        return scheduler.<CompletableFuture<Result>>supplyOnEntity(player, () -> {
            if (!player.isOnline()) return CompletableFuture.completedFuture(FAILED_OFFLINE);
            if (!allowed.test(hit.location())) return CompletableFuture.completedFuture(FAILED_DENIED);
            protectFall(player);
            return player.teleportAsync(hit.location()).thenApply(ok -> {
                if (ok) {
                    if (hit.temporaryPlatform()) scheduler.runOnEntity(player, () -> startPlatformCountdown(player), null);
                    return new Result.Success(hit.location(), hit.temporaryPlatform());
                }
                TeleportState st = findState(player.getUniqueId());
                if (st != null) st.landingUntilNanos = 0L;
                return FAILED_DENIED;
            });
        }).thenCompose(result -> result);
    }

    private void startPlatformCountdown(Player player) {
        if (hud == null || !player.isOnline()) return;
        UUID id = player.getUniqueId();
        TeleportState state = stateOf(id);
        if (state == null) return;
        stopPlatformCountdown(state);
        int[] left = {30};
        AtomicBoolean stopped = new AtomicBoolean();
        AtomicReference<@Nullable Registration> ref = new AtomicReference<>();
        showPlatformHud(id, left[0]);
        Runnable finish = () -> {
            if (!stopped.compareAndSet(false, true)) return;
            Registration r = ref.getAndSet(null);
            if (r != null) {
                r.close();
                state.platformCountdown.compareAndSet(r, null);
            }
            hud.clearActionBar(id, PLATFORM_HUD);
        };
        Registration handle = scheduler.runOnEntityRepeating(player, 20, 20, () -> {
            if (stopped.get() || --left[0] <= 0) {
                finish.run();
                return;
            }
            showPlatformHud(id, left[0]);
        }, finish);
        ref.set(handle);
        Registration prev = state.platformCountdown.getAndSet(handle);
        if (prev != null) prev.close();
        if (stopped.get() && state.platformCountdown.compareAndSet(handle, null)) handle.close();
    }

    private void detachState(TeleportState state) {
        cancel(state.playerId, state, FAILED_OFFLINE);
        stopPlatformCountdown(state);
        state.landingUntilNanos = 0L;
    }

    private void stopPlatformCountdown(TeleportState state) {
        Registration prev = state.platformCountdown.getAndSet(null);
        if (prev != null) prev.close();
        if (hud != null) hud.clearActionBar(state.playerId, PLATFORM_HUD);
    }

    private void showPlatformHud(UUID id, int seconds) {
        if (hud != null) hud.setActionBar(id, PLATFORM_HUD, 60, Component.text(seconds + "s", NamedTextColor.AQUA), 1500L);
    }

    private CompletableFuture<Result> warmup(Player player, int ticks) {
        UUID id = player.getUniqueId();
        TeleportState state = stateOf(id);
        if (state == null) return CompletableFuture.completedFuture(FAILED_OFFLINE);
        cancel(id, state, FAILED_MOVED);
        if (ticks == 0) return CompletableFuture.completedFuture(new Result.Success(player.getLocation(), false));
        Warmup wait = new Warmup(player.getLocation());
        state.warmup.set(wait);
        showWarmupHud(id, ticks);
        if (ticks > 5) {
            int[] left = {ticks};
            Registration ticker = scheduler.runOnEntityRepeating(player, 5, 5, () -> {
                if (state.warmup.get() != wait || wait.done.get()) {
                    wait.closeHandles();
                    return;
                }
                if (hasMoved(wait.origin, player.getLocation())) {
                    finish(id, state, wait, FAILED_MOVED);
                    return;
                }
                left[0] = Math.max(0, left[0] - 5);
                if (left[0] > 0) showWarmupHud(id, left[0]);
            }, () -> finish(id, state, wait, FAILED_OFFLINE));
            wait.setHandle(wait.ticker, ticker);
        }
        Registration timer = scheduler.runOnEntityDelayed(player, ticks, () -> {
            if (hasMoved(wait.origin, player.getLocation())) finish(id, state, wait, FAILED_MOVED);
            else finish(id, state, wait, new Result.Success(wait.origin, false));
        }, () -> finish(id, state, wait, FAILED_OFFLINE));
        wait.setHandle(wait.timer, timer);
        return wait.ready;
    }

    private void showWarmupHud(UUID id, int remainingTicks) {
        if (hud == null) return;
        double secs = Math.max(0.1, remainingTicks / 20.0);
        hud.setActionBar(id, WARMUP_HUD, 80, Component.text(String.format(Locale.ROOT, "%.1fs", secs), NamedTextColor.GOLD), 1000L);
    }

    private void cancel(UUID id, TeleportState state, Result reason) {
        Warmup wait = state.warmup.getAndSet(null);
        if (wait != null) completeWait(id, wait, reason);
    }

    private void finish(UUID id, TeleportState state, Warmup wait, Result result) {
        if (state.warmup.compareAndSet(wait, null)) completeWait(id, wait, result);
    }

    private void completeWait(UUID id, Warmup wait, Result result) {
        if (!wait.done.compareAndSet(false, true)) return;
        wait.closeHandles();
        if (hud != null) hud.clearActionBar(id, WARMUP_HUD);
        wait.ready.complete(result);
    }

    private @Nullable TeleportState findState(UUID playerId) {
        AetherSession session = sessions.find(playerId);
        return session != null ? session.get(stateKey) : null;
    }

    private @Nullable TeleportState stateOf(UUID playerId) {
        return stateOf(sessions, stateKey, playerId);
    }

    private static @Nullable TeleportState stateOf(
            SessionRegistry sessions, SessionKey<TeleportState> stateKey, UUID playerId
    ) {
        AetherSession session = sessions.findOrAttachSynthetic(playerId);
        if (session == null) return null;
        TeleportState existing = session.get(stateKey);
        if (existing != null) return existing;
        TeleportState created = new TeleportState(playerId);
        return session.update(stateKey, cur -> cur != null ? cur : created);
    }

    private static boolean hasMoved(Location start, Location now) {
        if (!start.getWorld().getUID().equals(now.getWorld().getUID())) return true;
        double dx = now.getX() - start.getX(), dz = now.getZ() - start.getZ();
        return Math.abs(now.getY() - start.getY()) > 0.2 || (dx * dx + dz * dz) > 0.04;
    }

    private CompletableFuture<@Nullable SearchHit> findHit(Location anchor, Options options, Predicate<Location> allowed) {
        World world = anchor.getWorld();
        int cx = anchor.getBlockX() >> 4, cz = anchor.getBlockZ() >> 4;
        int maxRing = (options.radius() + 15) / 16;
        CompletableFuture<@Nullable Location> result = probeRing(anchor, cx, cz, 0, options.radius(), allowed);
        for (int ring = 1; ring <= maxRing; ring++) {
            int r = ring;
            result = result.thenCompose(found -> found != null
                    ? CompletableFuture.completedFuture(found)
                    : probeRing(anchor, cx, cz, r, options.radius(), allowed));
        }
        if (!options.platform()) return result.thenApply(found -> found == null ? null : new SearchHit(found, false));
        return result.thenCompose(found -> found != null ? CompletableFuture.completedFuture(new SearchHit(found, false))
                : world.getChunkAtAsync(cx, cz).thenCompose(chunk -> scheduler.supplyAtChunk(world, cx, cz, () -> {
                    Location placed = platform(anchor, allowed);
                    return placed == null ? null : new SearchHit(placed, true);
                })));
    }

    private CompletableFuture<@Nullable Location> probeRing(
            Location anchor, int centerCx, int centerCz, int ring, int radius, Predicate<Location> allowed
    ) {
        if (ring == 0) return probe(anchor, PackedPos.packChunk(centerCx, centerCz), radius, allowed);
        ArrayList<CompletableFuture<@Nullable Location>> tasks = new ArrayList<>(ring * 8);
        for (int x = -ring; x <= ring; x++) {
            for (int z = -ring; z <= ring; z++) {
                if (Math.max(Math.abs(x), Math.abs(z)) != ring) continue;
                tasks.add(probe(anchor, PackedPos.packChunk(centerCx + x, centerCz + z), radius, allowed));
            }
        }
        return CompletableFuture.allOf(tasks.toArray(CompletableFuture[]::new)).thenApply(ignored -> {
            Location closest = null;
            double best = Double.MAX_VALUE;
            for (CompletableFuture<@Nullable Location> task : tasks) {
                Location hit = task.getNow(null);
                if (hit == null) continue;
                double dx = hit.getX() - anchor.getX(), dz = hit.getZ() - anchor.getZ();
                double dist = dx * dx + dz * dz;
                if (dist < best) {
                    best = dist;
                    closest = hit;
                }
            }
            return closest;
        });
    }

    private CompletableFuture<@Nullable Location> probe(Location target, long key, int radius, Predicate<Location> allowed) {
        int cx = PackedPos.chunkX(key), cz = PackedPos.chunkZ(key);
        World world = target.getWorld();
        int dx = target.getBlockX() - (cx << 4), dz = target.getBlockZ() - (cz << 4);
        if (dx < -radius || dz < -radius || dx >= 16 + radius || dz >= 16 + radius) {
            return CompletableFuture.completedFuture(null);
        }
        if (scheduler.isOnBlockThread(world, cx << 4, cz << 4) && world.isChunkLoaded(cx, cz)) {
            return CompletableFuture.completedFuture(searchChunk(target, cx, cz, radius, allowed));
        }
        return world.getChunkAtAsync(cx, cz, false).thenCompose(chunk -> {
            if (chunk == null) return CompletableFuture.completedFuture(null);
            return scheduler.supplyAtChunk(world, cx, cz, () -> searchChunk(target, cx, cz, radius, allowed));
        });
    }

    private static @Nullable Location searchChunk(Location anchor, int cx, int cz, int radius, Predicate<Location> allowed) {
        World world = anchor.getWorld();
        return ChunkColumnProbe.findBestInChunk(world, cx, cz, anchor, radius * radius, SafeFloorProbe.CLASSIFIER,
                (bx, floorY, bz) -> allowed.test(new Location(world, bx + 0.5, floorY, bz + 0.5, anchor.getYaw(), anchor.getPitch())));
    }

    static double standableFloorTopY(World world, int x, int y, int z) {
        return SafeFloorProbe.standableFloorTopY(world, x, y, z);
    }

    private @Nullable Location platform(Location target, Predicate<Location> allowed) {
        World world = target.getWorld();
        int x = target.getBlockX(), z = target.getBlockZ();
        int base = Math.clamp(target.getBlockY(), world.getMinHeight() + 1, world.getMaxHeight() - 2);
        for (int y = base; y < world.getMaxHeight() - 1; y++) {
            if (!SafeFloorProbe.clear(world, x, y, z) || !SafeFloorProbe.clear(world, x, y + 1, z)) continue;
            Block center = world.getBlockAt(x, y - 1, z);
            Location safe = new Location(world, x + 0.5, y, z + 0.5, target.getYaw(), target.getPitch());
            if (!center.isEmpty() || !allowed.test(safe)) continue;
            if (placePlatform3x3(world, x, y - 1, z) > 0) return safe;
        }
        return null;
    }

    private int placePlatform3x3(World world, int cx, int y, int cz) {
        int count = 0;
        var glass = Material.GLASS.createBlockData();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (((cx + dx) >> 4) != (cx >> 4) || ((cz + dz) >> 4) != (cz >> 4)) continue;
                Block b = world.getBlockAt(cx + dx, y, cz + dz);
                if (b.isEmpty() && blocks.placeTemporary(b, glass, 600) > 0L) count++;
            }
        }
        return count;
    }
}
