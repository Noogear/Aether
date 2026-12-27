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
import com.aether.gameplay.managedblock.ManagedBlockService.Placement;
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

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.stream.IntStream;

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

    private static final List<? extends Component> PLATFORM_SECONDS = IntStream.rangeClosed(1, 30)
            .mapToObj(i -> Component.text(i + "s", NamedTextColor.AQUA)).toList();

    private static final Duration PLATFORM_LIFETIME = Duration.ofSeconds(PLATFORM_SECONDS.size());

    private record SearchHit(Location location, @Nullable Placement platform) {}

    static final class Warmup {
        private static final Component[] FRAMES = IntStream.rangeClosed(1, 600)
                .mapToObj(Warmup::seconds).toArray(Component[]::new);

        static Component frame(int ticks) {
            int tenths = Math.ceilDiv(ticks, 2);
            return tenths <= FRAMES.length ? FRAMES[tenths - 1] : seconds(tenths);
        }

        private static Component seconds(int tenths) {
            return Component.text((tenths / 10) + "." + (tenths % 10) + "s", NamedTextColor.GOLD);
        }

        final Location origin;
        final CompletableFuture<Result> ready = new CompletableFuture<>();
        volatile @Nullable Registration ticker;
        int left;

        Warmup(Location origin, int ticks) {
            this.origin = origin;
            left = ticks - firstDelay(ticks);
        }

        static int firstDelay(int ticks) { return (ticks - 1) % 5 + 1; }
    }

    static final class TeleportState {
        final AtomicReference<@Nullable Warmup> warmup = new AtomicReference<>();
        final AtomicReference<@Nullable Long> landingUntilNanos = new AtomicReference<>();

        Long protectFall(Player player) {
            player.setFallDistance(0);
            Long deadline = System.nanoTime() + 4_000_000_000L;
            landingUntilNanos.set(deadline);
            return deadline;
        }

        CompletableFuture<Boolean> teleport(Player player, Location target) {
            Long protection = protectFall(player);
            try {
                return player.teleportAsync(target).whenComplete((ok, failure) -> {
                    if (!Boolean.TRUE.equals(ok)) landingUntilNanos.compareAndSet(protection, null);
                });
            } catch (RuntimeException | Error failure) {
                landingUntilNanos.compareAndSet(protection, null);
                throw failure;
            }
        }
    }

    private final AetherScheduler scheduler;
    private final ManagedBlockService blocks;
    private final HudArbitrator hud;
    private final SessionRegistry sessions;
    private final SessionKey<TeleportState> stateKey;

    public SafeTeleportService(
            AetherScheduler scheduler, ManagedBlockService blocks, HudArbitrator hud, SessionRegistry sessions
    ) {
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.blocks = Objects.requireNonNull(blocks, "blocks");
        this.hud = Objects.requireNonNull(hud, "hud");
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        this.stateKey = sessions.keys().register("aether:teleport_state", ignored -> new TeleportState(),
                state -> cancel(state, FAILED_OFFLINE), false);
    }

    public Registration registerEvents(Plugin owner) {
        Listener listener = new Listener() {
            @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
            public void damage(EntityDamageEvent event) {
                if (!(event.getEntity() instanceof Player player)) return;
                var session = sessions.findOnline(player);
                if (session == null) return;
                TeleportState state = session.get(stateKey);
                if (state == null) return;
                if (event.getCause() == EntityDamageEvent.DamageCause.FALL) {
                    Long until = state.landingUntilNanos.getAndSet(null);
                    if (until != null && (until - System.nanoTime()) > 0L) {
                        event.setCancelled(true);
                        return;
                    }
                }
                cancel(state, FAILED_DAMAGED);
            }
        };
        owner.getServer().getPluginManager().registerEvents(listener, owner);
        return () -> {
            HandlerList.unregisterAll(listener);
            sessions.keys().unregister(stateKey);
        };
    }

    public void protectFall(Player player) {
        var session = sessions.findOnline(player);
        if (session != null) session.getOrCreate(stateKey).protectFall(player);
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
        var session = sessions.findOnline(player);
        if (session == null) return CompletableFuture.completedFuture(FAILED_OFFLINE);
        return scheduler.supplyOnEntity(player, () -> warmup(session, player, options.warmupTicks()))
                .thenCompose(ready -> ready)
                .thenCompose(status -> !status.succeeded()
                        ? CompletableFuture.completedFuture(status)
                        : findHit(anchor, options, allowed).thenCompose(hit -> commitTeleport(session, player, hit, allowed)));
    }

    public CompletableFuture<@Nullable Location> find(Location target, Options options, Predicate<Location> allowed) {
        Location anchor = target.clone();
        anchor.checkFinite();
        return findHit(anchor, options, allowed).thenApply(hit -> hit == null ? null : hit.location());
    }

    private CompletableFuture<Result> commitTeleport(
            AetherSession session, Player player, @Nullable SearchHit hit, Predicate<Location> allowed
    ) {
        if (hit == null) return CompletableFuture.completedFuture(FAILED_NO_SPOT);
        return scheduler.<CompletableFuture<Result>>supplyOnEntity(player, () -> {
            if (session.onlinePlayer() != player) return CompletableFuture.completedFuture(FAILED_OFFLINE);
            if (!allowed.test(hit.location())) return CompletableFuture.completedFuture(FAILED_DENIED);
            if (hit.platform() != null && !hit.platform().active()) return CompletableFuture.completedFuture(FAILED_NO_SPOT);
            var state = session.get(stateKey);
            if (state == null) return CompletableFuture.completedFuture(FAILED_OFFLINE);
            return state.teleport(player, hit.location()).thenApply(ok -> {
                if (!ok) return FAILED_DENIED;
                Placement platform = hit.platform();
                if (session.get(stateKey) == state) {
                    if (platform == null || !platform.active()) {
                        hud.clearActionBar(session, PLATFORM_HUD);
                    } else {
                        var display = hud.openActionBar(session, PLATFORM_HUD, 60);
                        if (display.countdown(PLATFORM_SECONDS, platform.deadlineNanos())) {
                            platform.ended().thenRun(display::close);
                        }
                    }
                }
                return new Result.Success(hit.location(), platform != null);
            });
        }).thenCompose(result -> result);
    }

    private CompletableFuture<Result> warmup(AetherSession session, Player player, int ticks) {
        if (session.onlinePlayer() != player) return CompletableFuture.completedFuture(FAILED_OFFLINE);
        var state = session.getOrCreate(stateKey);
        cancel(state, FAILED_MOVED);
        if (ticks == 0) return CompletableFuture.completedFuture(new Result.Success(player.getLocation(), false));
        Warmup wait = new Warmup(player.getLocation(), ticks);
        var display = hud.openActionBar(session, WARMUP_HUD, 80);
        wait.ready.thenRun(display::close);
        state.warmup.set(wait);
        try {
            display.show(Warmup.frame(ticks), 1000L);
            wait.ticker = scheduler.runOnEntityRepeating(player, Warmup.firstDelay(ticks), 5, () -> {
                if (state.warmup.get() != wait) return;
                if (hasMoved(wait.origin, player.getLocation())) finish(state, wait, FAILED_MOVED);
                else if (wait.left == 0) finish(state, wait, new Result.Success(wait.origin, false));
                else {
                    display.show(Warmup.frame(wait.left), 1000L);
                    wait.left -= 5;
                }
            }, () -> finish(state, wait, FAILED_OFFLINE));
            if (state.warmup.get() != wait) wait.ticker.close();
        } catch (RuntimeException | Error failure) {
            finish(state, wait, FAILED_OFFLINE);
            throw failure;
        }
        return wait.ready;
    }

    private static void cancel(TeleportState state, Result reason) {
        Warmup wait = state.warmup.getAndSet(null);
        if (wait != null) completeWait(wait, reason);
    }

    private static void finish(TeleportState state, Warmup wait, Result result) {
        if (state.warmup.compareAndSet(wait, null)) completeWait(wait, result);
    }

    private static void completeWait(Warmup wait, Result result) {
        if (wait.ticker != null) wait.ticker.close();
        wait.ready.complete(result);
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
        if (!options.platform()) return result.thenApply(found -> found == null ? null : new SearchHit(found, null));
        return result.thenCompose(found -> found != null ? CompletableFuture.completedFuture(new SearchHit(found, null))
                : world.getChunkAtAsync(cx, cz).thenCompose(chunk ->
                        scheduler.supplyAtChunk(world, cx, cz, () -> platform(anchor, allowed))));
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

    private @Nullable SearchHit platform(Location target, Predicate<Location> allowed) {
        World world = target.getWorld();
        int x = target.getBlockX(), z = target.getBlockZ();
        int base = Math.clamp(target.getBlockY(), world.getMinHeight() + 1, world.getMaxHeight() - 2);
        for (int y = base; y < world.getMaxHeight() - 1; y++) {
            if (!SafeFloorProbe.clear(world, x, y, z) || !SafeFloorProbe.clear(world, x, y + 1, z)) continue;
            Block center = world.getBlockAt(x, y - 1, z);
            Location safe = new Location(world, x + 0.5, y, z + 0.5, target.getYaw(), target.getPitch());
            if (!center.isEmpty() || !allowed.test(safe)) continue;
            var placement = placePlatform(center, safe, allowed);
            if (placement != null) return new SearchHit(safe, placement);
        }
        return null;
    }

    private @Nullable Placement placePlatform(Block center, Location safe, Predicate<Location> allowed) {
        var platform = new ArrayList<Block>(9);
        platform.add(center);
        int cx = center.getX(), cz = center.getZ();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (((cx + dx) >> 4) != (cx >> 4) || ((cz + dz) >> 4) != (cz >> 4)) continue;
                if (dx == 0 && dz == 0) continue;
                Block b = center.getRelative(dx, 0, dz);
                if (b.isEmpty() && allowed.test(safe.clone().add(dx, 0, dz))) platform.add(b);
            }
        }
        return blocks.placeTemporary(platform, Material.GLASS.createBlockData(), PLATFORM_LIFETIME);
    }
}
