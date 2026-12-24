package com.aether.gameplay.teleport;

import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.spatial.PlayerSpatialListener;
import com.aether.engine.spatial.PlayerSpatialService;
import com.aether.engine.spatial.PlayerSpatialSnapshot;
import com.aether.engine.spatial.SpatialProbe;
import com.aether.gameplay.managedblock.ManagedBlockService;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.EnumSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/** Searches for a standable location on owning regions and commits teleportation on the player's scheduler. */
public final class SafeTeleportService implements PlayerSpatialListener {
    /** Limits the horizontal search and controls warmup cancellation and temporary floors. */
    public record Options(int radius, int warmupTicks, boolean platform) {
        public static final Options IMMEDIATE = new Options(16, 0, true);
        public Options {
            if (radius < 0 || radius > 32 || warmupTicks < 0) throw new IllegalArgumentException("Invalid teleport options");
        }
    }

    private static final java.util.Set<Material> DANGER = java.util.Collections.unmodifiableSet(EnumSet.of(Material.LAVA, Material.WATER, Material.FIRE,
            Material.SOUL_FIRE, Material.CAMPFIRE, Material.SOUL_CAMPFIRE, Material.CACTUS, Material.MAGMA_BLOCK,
            Material.SWEET_BERRY_BUSH, Material.POWDER_SNOW, Material.WITHER_ROSE, Material.POINTED_DRIPSTONE,
            Material.NETHER_PORTAL, Material.END_PORTAL, Material.END_GATEWAY, Material.BUBBLE_COLUMN));
    private record Warmup(Location origin, CompletableFuture<Boolean> ready) {}

    private final AetherScheduler scheduler;
    private final ManagedBlockService blocks;
    private final ConcurrentHashMap<UUID, Warmup> warming = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Long> landing = new ConcurrentHashMap<>();

    public SafeTeleportService(AetherScheduler scheduler, ManagedBlockService blocks) {
        this.scheduler = scheduler;
        this.blocks = blocks;
    }

    public Registration registerEvents(Plugin owner, PlayerSpatialService spatial) {
        Listener listener = new Listener() {
            @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
            public void damage(EntityDamageEvent event) {
                if (!(event.getEntity() instanceof Player player)) return;
                UUID id = player.getUniqueId();
                if (event.getCause() == EntityDamageEvent.DamageCause.FALL) {
                    Long until = landing.remove(id);
                    if (until != null && until > System.nanoTime()) {
                        event.setCancelled(true);
                        return;
                    }
                }
                cancel(id);
            }

            @EventHandler
            public void quit(PlayerQuitEvent event) {
                UUID id = event.getPlayer().getUniqueId();
                cancel(id);
                landing.remove(id);
            }
        };
        owner.getServer().getPluginManager().registerEvents(listener, owner);
        Registration tracking = spatial.addListener(this);
        return () -> {
            tracking.close();
            HandlerList.unregisterAll(listener);
            warming.keySet().forEach(this::cancel);
            landing.clear();
        };
    }

    @Override
    public void onPositionChanged(PlayerSpatialSnapshot snapshot) {
        Warmup wait = warming.get(snapshot.playerId());
        if (wait == null) return;
        Location start = wait.origin();
        if (!start.getWorld().getUID().equals(snapshot.worldId()) || Math.abs(snapshot.y() - start.getY()) > 0.2
                || snapshot.distanceSquared2D(start.getX(), start.getZ()) > 0.04) finish(snapshot.playerId(), wait, false);
    }

    public void protectFall(Player player) {
        player.setFallDistance(0);
        landing.put(player.getUniqueId(), System.nanoTime() + 4_000_000_000L);
    }

    public CompletableFuture<Boolean> teleport(Player player, Location target, Options options) {
        return teleport(player, target, options, location -> true);
    }

    public CompletableFuture<Boolean> teleport(Player player, Location target, Options options, Predicate<Location> allowed) {
        Location anchor = target.clone();
        anchor.checkFinite();
        return scheduler.supplyOnEntity(player, () -> warmup(player, options.warmupTicks()))
                .thenCompose(ready -> ready)
                .thenCompose(ready -> ready ? find(anchor, options, allowed) : CompletableFuture.completedFuture(null))
                .thenCompose(safe -> scheduler.supplyOnEntity(player, () -> {
                    if (safe == null || !allowed.test(safe)) return CompletableFuture.completedFuture(false);
                    return player.teleportAsync(safe);
                })).thenCompose(result -> result)
                .thenCompose(ok -> {
                    if (!ok) return CompletableFuture.completedFuture(false);
                    return scheduler.supplyOnEntity(player, () -> {
                        protectFall(player);
                        return true;
                    });
                });
    }

    private CompletableFuture<Boolean> warmup(Player player, int ticks) {
        UUID id = player.getUniqueId();
        cancel(id);
        if (ticks == 0) return CompletableFuture.completedFuture(true);
        Warmup wait = new Warmup(player.getLocation(), new CompletableFuture<>());
        warming.put(id, wait);
        scheduler.runOnEntityDelayed(player, ticks, () -> finish(id, wait, true), () -> finish(id, wait, false));
        return wait.ready();
    }

    private void cancel(UUID id) {
        Warmup wait = warming.remove(id);
        if (wait != null) wait.ready().complete(false);
    }

    private void finish(UUID id, Warmup wait, boolean ready) {
        if (warming.remove(id, wait)) wait.ready().complete(ready);
    }

    public CompletableFuture<@Nullable Location> find(Location target, Options options, Predicate<Location> allowed) {
        Location anchor = target.clone();
        anchor.checkFinite();
        World world = anchor.getWorld();
        int cx = anchor.getBlockX() >> 4, cz = anchor.getBlockZ() >> 4;
        CompletableFuture<@Nullable Location> result = CompletableFuture.completedFuture(null);
        for (int ring = 0; ring <= (options.radius() + 15) / 16; ring++) {
            for (int x = -ring; x <= ring; x++) {
                for (int z = -ring; z <= ring; z++) {
                    if (Math.max(Math.abs(x), Math.abs(z)) != ring) continue;
                    long key = PackedPos.packChunk(cx + x, cz + z);
                    result = result.thenCompose(found -> found == null ? probe(anchor, key, options.radius(), allowed)
                            : CompletableFuture.completedFuture(found));
                }
            }
        }
        if (!options.platform()) return result;
        return result.thenCompose(found -> found != null ? CompletableFuture.completedFuture(found)
                : world.getChunkAtAsync(cx, cz).thenCompose(chunk -> scheduler.supplyAtChunk(world, cx, cz,
                        () -> platform(anchor, allowed))));
    }

    private CompletableFuture<@Nullable Location> probe(Location target, long key, int radius, Predicate<Location> allowed) {
        int cx = PackedPos.chunkX(key), cz = PackedPos.chunkZ(key);
        World world = target.getWorld();
        int dx = target.getBlockX() - (cx << 4), dz = target.getBlockZ() - (cz << 4);
        if (dx < -radius || dz < -radius || dx >= 16 + radius || dz >= 16 + radius) {
            return CompletableFuture.completedFuture(null);
        }
        return world.getChunkAtAsync(cx, cz, false).thenCompose(chunk -> {
            if (chunk == null) return CompletableFuture.completedFuture(null);
            return scheduler.supplyAtChunk(world, cx, cz, () -> search(target, cx, cz, radius, allowed));
        });
    }

    private static @Nullable Location search(Location anchor, int cx, int cz, int radius, Predicate<Location> allowed) {
        World world = anchor.getWorld();
        int best = Integer.MAX_VALUE;
        Location closest = null;
        for (int x = cx << 4; x < (cx << 4) + 16; x++) {
            for (int z = cz << 4; z < (cz << 4) + 16; z++) {
                int dx = x - anchor.getBlockX(), dz = z - anchor.getBlockZ();
                int distance = dx * dx + dz * dz;
                if (distance >= best || distance > radius * radius) continue;
                Location candidate = column(anchor, world, x, z, allowed);
                if (candidate == null) continue;
                closest = candidate;
                best = distance;
                if (best == 0) return closest;
            }
        }
        return closest;
    }

    private static @Nullable Location column(Location anchor, World world, int x, int z, Predicate<Location> allowed) {
        int y0 = Math.clamp(anchor.getBlockY(), world.getMinHeight() + 1, world.getMaxHeight() - 2);
        for (int i = 0; i <= 64; i++) {
            int y = y0 + ((i & 1) == 0 ? -i / 2 : (i + 1) / 2);
            if (y <= world.getMinHeight() || y >= world.getMaxHeight() - 1) continue;
            if (!SpatialProbe.isFullCubeOccluding(world, x, y - 1, z) || DANGER.contains(world.getBlockAt(x, y - 1, z).getType())) continue;
            if (!clear(world, x, y, z) || !clear(world, x, y + 1, z)) continue;
            Location safe = new Location(world, x + 0.5, y, z + 0.5, anchor.getYaw(), anchor.getPitch());
            if (allowed.test(safe)) return safe;
        }
        return null;
    }

    private @Nullable Location platform(Location target, Predicate<Location> allowed) {
        World world = target.getWorld();
        int x = target.getBlockX(), z = target.getBlockZ();
        int base = Math.clamp(target.getBlockY(), world.getMinHeight() + 1, world.getMaxHeight() - 2);
        for (int y = base; y < world.getMaxHeight() - 1; y++) {
            if (!clear(world, x, y, z) || !clear(world, x, y + 1, z)) continue;
            var floor = world.getBlockAt(x, y - 1, z);
            Location safe = new Location(world, x + 0.5, y, z + 0.5, target.getYaw(), target.getPitch());
            if (floor.isEmpty() && allowed.test(safe) && blocks.placeTemporary(floor, Material.GLASS.createBlockData(), 600) > 0) return safe;
        }
        return null;
    }

    private static boolean clear(World world, int x, int y, int z) {
        return SpatialProbe.probePassability(world, x, y, z) == SpatialProbe.BlockPassability.PASSABLE
                && !DANGER.contains(world.getBlockAt(x, y, z).getType());
    }
}
