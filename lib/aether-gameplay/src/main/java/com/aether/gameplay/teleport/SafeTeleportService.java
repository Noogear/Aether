package com.aether.gameplay.teleport;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.spatial.ChunkColumnProbe.LocationPredicate;
import com.aether.engine.spatial.ChunkColumnProbe;
import com.aether.engine.ui.hud.HudArbitrator;
import com.aether.gameplay.managedblock.ManagedBlockService.Placement;
import com.aether.gameplay.managedblock.ManagedBlockService;
import io.papermc.paper.event.server.ServerResourcesReloadedEvent;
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
import java.util.function.BooleanSupplier;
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

    /** Full, stable blocks without inventories, ticking behaviour, or contact damage. */
    public enum Platform {
        GLASS(Material.GLASS), STONE(Material.STONE), COBBLESTONE(Material.COBBLESTONE),
        SMOOTH_STONE(Material.SMOOTH_STONE), OBSIDIAN(Material.OBSIDIAN), NETHERRACK(Material.NETHERRACK),
        END_STONE(Material.END_STONE), BLACKSTONE(Material.BLACKSTONE), DEEPSLATE(Material.DEEPSLATE);

        private final Material material;
        Platform(Material material) { this.material = material; }
    }

    /** Local search bounds, temporary floor and warmup policy. Zero falling threshold permits rescue. */
    public record Options(int radius, int verticalRadius, int warmupTicks, @Nullable Platform platform,
                          boolean cancelOnMove, boolean cancelOnDamage, double fallingThreshold) {
        public static final Options IMMEDIATE = new Options(16, 32, 0, Platform.GLASS, true, true, 0);
        public static final Options COLUMN = new Options(0, 2, 0, null, true, true, 0);

        public Options {
            if (radius < 0 || radius > 32 || verticalRadius < 0 || verticalRadius > 32 || warmupTicks < 0
                    || !Double.isFinite(fallingThreshold) || fallingThreshold < 0) {
                throw new IllegalArgumentException("Invalid teleport options");
            }
        }

        boolean permitsHeight(int anchorY, double floorY) {
            return LocationPredicate.permitsHeight(anchorY, verticalRadius, floorY);
        }

        boolean falling(Player player) {
            return fallingThreshold > 0 && player.getFallDistance() >= fallingThreshold;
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

    static final class TeleportState {
        // The owning entity thread starts searches. A late region result cannot replace a newer request.
        private volatile long generation;
        private volatile boolean detached;

        void detach() {
            detached = true;
            cancel(this, FAILED_OFFLINE);
        }

        Search begin(LocationPredicate allowed, BooleanSupplier eligible) {
            return new Search(this, ++generation, allowed, eligible);
        }

        final AtomicReference<@Nullable TeleportWarmup> warmup = new AtomicReference<>();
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

    record Search(TeleportState state, long generation, LocationPredicate allowed,
                  BooleanSupplier eligible) implements LocationPredicate {
        boolean current() { return !state.detached && generation == state.generation; }

        @Override public boolean test(int x, double y, int z) {
            return current() && allowed.test(x, y, z);
        }

        boolean canCommit(Location pos) {
            return test(pos.getBlockX(), pos.getY(), pos.getBlockZ()) && eligible.getAsBoolean();
        }
    }

    private volatile SafeFloorProbe floors = SafeFloorProbe.fromTags();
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
                TeleportState::detach, false);
    }

    public Registration registerEvents(Plugin owner) {
        Listener listener = new Listener() {
            @EventHandler
            public void resourcesReloaded(ServerResourcesReloadedEvent event) {
                floors = SafeFloorProbe.fromTags();
            }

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
                TeleportWarmup wait = state.warmup.get();
                if (wait != null && wait.options.cancelOnDamage()) finish(state, wait, FAILED_DAMAGED);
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
        return teleport(player, target, options, (x, y, z) -> true);
    }

    public CompletableFuture<Boolean> teleport(Player player, Location target, Options options, LocationPredicate allowed) {
        return teleportDetailed(player, target, options, allowed, () -> true).thenApply(Result::succeeded);
    }

    /** Tests candidate locations on their regions. The final eligibility check runs on the player thread. */
    public CompletableFuture<Result> teleportDetailed(
            Player player, Location target, Options options, LocationPredicate allowed, BooleanSupplier eligible
    ) {
        Location anchor = target.clone();
        anchor.checkFinite();
        var session = sessions.findOnline(player);
        if (session == null) return CompletableFuture.completedFuture(FAILED_OFFLINE);
        return scheduler.supplyOnEntity(player, () -> {
            if (session.onlinePlayer() != player) return CompletableFuture.<Result>completedFuture(FAILED_OFFLINE);
            var search = session.getOrCreate(stateKey).begin(allowed, eligible);
            return warmup(search.state(), player, options, session).thenCompose(status -> !status.succeeded()
                    ? CompletableFuture.completedFuture(status)
                    : findHit(anchor, options, search).thenCompose(hit -> commitTeleport(session, player, hit, options, search)));
        }).thenCompose(result -> result);
    }

    /** Only searches existing terrain. Temporary blocks are owned by an actual teleport. */
    public CompletableFuture<@Nullable Location> find(Location target, Options options, LocationPredicate allowed) {
        Location anchor = target.clone();
        anchor.checkFinite();
        return findLocation(anchor, options, allowed);
    }

    private CompletableFuture<Result> commitTeleport(
            AetherSession session, Player player, @Nullable SearchHit hit, Options options, Search search
    ) {
        if (hit == null) return CompletableFuture.completedFuture(FAILED_NO_SPOT);
        var result = scheduler.supplyOnEntity(player, () -> teleportIfCurrent(session, player, hit, options, search))
                .thenCompose(stage -> stage);
        return result.whenComplete((outcome, failure) -> {
            Placement platform = hit.platform();
            if (failure != null || !outcome.succeeded() || session.onlinePlayer() != player) {
                if (platform != null) platform.release();
            } else if (session.get(stateKey) == search.state() && search.current()) {
                showPlatform(session, platform);
            }
        });
    }

    private CompletableFuture<Result> teleportIfCurrent(
            AetherSession session, Player player, SearchHit hit, Options options, Search search
    ) {
        var state = search.state();
        if (session.onlinePlayer() != player || session.get(stateKey) != state) return CompletableFuture.completedFuture(FAILED_OFFLINE);
        if (options.falling(player) || !search.canCommit(hit.location())) return CompletableFuture.completedFuture(FAILED_DENIED);
        if (hit.platform() != null && !hit.platform().active()) return CompletableFuture.completedFuture(FAILED_NO_SPOT);
        return state.teleport(player, hit.location()).thenApply(ok -> {
            if (!ok) return FAILED_DENIED;
            return new Result.Success(hit.location(), hit.platform() != null);
        });
    }

    private void showPlatform(AetherSession session, @Nullable Placement platform) {
        if (platform == null || !platform.active()) {
            hud.clearActionBar(session, PLATFORM_HUD);
            return;
        }
        var display = hud.openActionBar(session, PLATFORM_HUD, 60);
        if (display.countdown(PLATFORM_SECONDS, platform.deadlineNanos())) platform.ended().thenRun(display::close);
    }

    private CompletableFuture<Result> warmup(TeleportState state, Player player, Options options, AetherSession session) {
        int ticks = options.warmupTicks();
        cancel(state, FAILED_MOVED);
        if (options.falling(player)) return CompletableFuture.completedFuture(FAILED_DENIED);
        if (ticks == 0) return CompletableFuture.completedFuture(new Result.Success(player.getLocation(), false));
        TeleportWarmup wait = new TeleportWarmup(player.getLocation(), options);
        var display = hud.openActionBar(session, WARMUP_HUD, 80);
        wait.ready.thenRun(display::close);
        state.warmup.set(wait);
        try {
            display.show(TeleportWarmup.frame(ticks), 1000L);
            wait.ticker = scheduler.runOnEntityRepeating(player, TeleportWarmup.firstDelay(ticks), 5, () -> {
                if (state.warmup.get() != wait) return;
                if (wait.moved(player.getLocation())) finish(state, wait, FAILED_MOVED);
                else if (wait.left == 0) finish(state, wait, new Result.Success(wait.origin, false));
                else {
                    display.show(TeleportWarmup.frame(wait.left), 1000L);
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
        TeleportWarmup wait = state.warmup.getAndSet(null);
        if (wait != null) wait.complete(reason);
    }

    private static void finish(TeleportState state, TeleportWarmup wait, Result result) {
        if (state.warmup.compareAndSet(wait, null)) wait.complete(result);
    }

    private CompletableFuture<@Nullable Location> findLocation(Location anchor, Options options, LocationPredicate allowed) {
        int cx = anchor.getBlockX() >> 4, cz = anchor.getBlockZ() >> 4;
        int maxRing = (options.radius() + 15) / 16;
        CompletableFuture<@Nullable Location> result = probeRing(anchor, cx, cz, 0, options, allowed);
        for (int ring = 1; ring <= maxRing; ring++) {
            int r = ring;
            result = result.thenCompose(found -> found != null
                    ? CompletableFuture.completedFuture(found)
                    : probeRing(anchor, cx, cz, r, options, allowed));
        }
        return result;
    }

    private CompletableFuture<@Nullable SearchHit> findHit(Location anchor, Options options, Search search) {
        var result = findLocation(anchor, options, search);
        if (options.platform() == null) return result.thenApply(found -> found == null ? null : new SearchHit(found, null));
        return result.thenCompose(found -> {
            if (found != null) return CompletableFuture.completedFuture(new SearchHit(found, null));
            if (!search.current()) return CompletableFuture.completedFuture(null);
            World world = anchor.getWorld();
            int cx = anchor.getBlockX() >> 4, cz = anchor.getBlockZ() >> 4;
            return world.getChunkAtAsync(cx, cz).thenCompose(chunk ->
                    scheduler.supplyAtChunk(world, cx, cz, () -> search.current() ? platform(anchor, options, search) : null));
        });
    }

    private CompletableFuture<@Nullable Location> probeRing(
            Location anchor, int centerCx, int centerCz, int ring, Options options, LocationPredicate allowed
    ) {
        if (allowed instanceof Search search && !search.current()) return CompletableFuture.completedFuture(null);
        if (ring == 0) return probe(anchor, PackedPos.packChunk(centerCx, centerCz), options, allowed);
        ArrayList<CompletableFuture<@Nullable Location>> tasks = new ArrayList<>(ring * 8);
        for (int x = -ring; x <= ring; x++) {
            for (int z = -ring; z <= ring; z++) {
                if (Math.max(Math.abs(x), Math.abs(z)) != ring) continue;
                tasks.add(probe(anchor, PackedPos.packChunk(centerCx + x, centerCz + z), options, allowed));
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

    private CompletableFuture<@Nullable Location> probe(Location target, long key, Options options, LocationPredicate allowed) {
        int radius = options.radius();
        int cx = PackedPos.chunkX(key), cz = PackedPos.chunkZ(key);
        World world = target.getWorld();
        int dx = target.getBlockX() - (cx << 4), dz = target.getBlockZ() - (cz << 4);
        if (dx < -radius || dz < -radius || dx >= 16 + radius || dz >= 16 + radius) {
            return CompletableFuture.completedFuture(null);
        }
        if (scheduler.isOnBlockThread(world, cx << 4, cz << 4) && world.isChunkLoaded(cx, cz)) {
            return CompletableFuture.completedFuture(searchChunk(target, cx, cz, options, allowed));
        }
        return world.getChunkAtAsync(cx, cz, false).thenCompose(chunk -> {
            if (chunk == null || allowed instanceof Search search && !search.current()) return CompletableFuture.completedFuture(null);
            return scheduler.supplyAtChunk(world, cx, cz, () -> searchChunk(target, cx, cz, options, allowed));
        });
    }

    private @Nullable Location searchChunk(Location anchor, int cx, int cz, Options options, LocationPredicate allowed) {
        int radius = options.radius();
        World world = anchor.getWorld();
        return ChunkColumnProbe.findBestInChunk(world, cx, cz, anchor, radius * radius, options.verticalRadius(),
                floors, allowed);
    }

    private @Nullable SearchHit platform(Location target, Options options, LocationPredicate allowed) {
        World world = target.getWorld();
        int x = target.getBlockX(), z = target.getBlockZ();
        int base = Math.clamp(target.getBlockY(), world.getMinHeight() + 1, world.getMaxHeight() - 2);
        for (int y = base; y < world.getMaxHeight() - 1 && options.permitsHeight(target.getBlockY(), y); y++) {
            if (!SafeFloorProbe.clear(world, x, y, z) || !SafeFloorProbe.clear(world, x, y + 1, z)) continue;
            Block center = world.getBlockAt(x, y - 1, z);
            if (!center.isEmpty() || !allowed.test(x, y, z)) continue;
            var placement = placePlatform(center, Objects.requireNonNull(options.platform()), allowed);
            if (placement != null) {
                return new SearchHit(new Location(world, x + 0.5, y, z + 0.5, target.getYaw(), target.getPitch()), placement);
            }
        }
        return null;
    }

    private @Nullable Placement placePlatform(Block center, Platform block, LocationPredicate allowed) {
        var platform = new ArrayList<Block>(9);
        platform.add(center);
        int cx = center.getX(), cz = center.getZ();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (((cx + dx) >> 4) != (cx >> 4) || ((cz + dz) >> 4) != (cz >> 4)) continue;
                if (dx == 0 && dz == 0) continue;
                Block b = center.getRelative(dx, 0, dz);
                if (b.isEmpty() && allowed.test(cx + dx, center.getY() + 1, cz + dz)) platform.add(b);
            }
        }
        return blocks.placeTemporary(platform, block.material.createBlockData(), PLATFORM_LIFETIME);
    }
}
