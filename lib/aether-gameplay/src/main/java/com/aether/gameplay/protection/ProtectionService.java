package com.aether.gameplay.protection;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.spatial.PackedPos;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Multi-provider spatial protection coordinator with deterministic priority ordering:
 * <ul>
 *   <li>Layer 1 (SPI): live zero-allocation evaluation across registered {@link ProtectionProvider}s
 *       (never stale on permission/membership changes; pre-allocated allow verdicts).</li>
 *   <li>Layer 2 (Fallback Probe): when all providers abstain, online queries optionally run a
 *       short-TTL cached pre-{@code MONITOR} synthetic Bukkit event probe ({@link ProtectionProbe})
 *       to integrate seamlessly with zero-cooperation third-party claim plugins.</li>
 * </ul>
 */
@ThreadSafe
public final class ProtectionService implements AutoCloseable {

    @FunctionalInterface
    interface ProbeRunner {
        ProtectionVerdict probe(Player player, World world, int blockX, int blockY, int blockZ, ProtectionAction action);
    }

    private record ProviderEntry(ProtectionProvider provider, ProtectionVerdict allowVerdict) {}
    private record VerdictKey(UUID playerId, UUID worldId, long packedBlock, ProtectionAction action) {}

    private static final Comparator<ProviderEntry> ORDER = Comparator
            .comparingInt((ProviderEntry e) -> e.provider().priority()).reversed()
            .thenComparing(e -> e.provider().id());

    private final Object writeLock = new Object();
    private volatile ProviderEntry[] providers = new ProviderEntry[0];
    private final Cache<VerdictKey, ProtectionVerdict> probeCache;
    private final boolean eventProbeEnabled;
    private final ProbeRunner probeRunner;

    public ProtectionService(boolean eventProbeEnabled, Duration probeCacheTtl, int probeCacheMaxEntries) {
        this(eventProbeEnabled, probeCacheTtl, probeCacheMaxEntries, ProtectionProbe::probe);
    }

    ProtectionService(
            boolean eventProbeEnabled, Duration probeCacheTtl, int probeCacheMaxEntries, ProbeRunner probeRunner
    ) {
        Objects.requireNonNull(probeCacheTtl, "probeCacheTtl");
        this.eventProbeEnabled = eventProbeEnabled;
        this.probeRunner = Objects.requireNonNull(probeRunner, "probeRunner");
        this.probeCache = Caffeine.newBuilder()
                .maximumSize(Math.max(256, probeCacheMaxEntries))
                .expireAfterWrite(probeCacheTtl)
                .build();
    }

    public static ProtectionService createDefault() {
        return new ProtectionService(true, Duration.ofMillis(500), 16_384);
    }

    /** Returns {@code true} on threads currently executing a synthetic {@link ProtectionProbe}. */
    public static boolean isProbing() { return ProtectionProbe.isProbing(); }

    /** Registers a protection provider in deterministic priority order; closing the handle removes it. */
    public ResourceScope.Registration registerProvider(ProtectionProvider provider) {
        Objects.requireNonNull(provider, "provider");
        synchronized (writeLock) {
            ProviderEntry[] current = this.providers;
            List<ProviderEntry> next = new ArrayList<>(current.length + 1);
            for (ProviderEntry existing : current) {
                if (!existing.provider().id().equals(provider.id())) next.add(existing);
            }
            next.add(new ProviderEntry(provider, ProtectionVerdict.allowed(provider.id())));
            next.sort(ORDER);
            this.providers = next.toArray(ProviderEntry[]::new);
        }
        probeCache.invalidateAll();
        return () -> unregisterProvider(provider.id());
    }

    public boolean unregisterProvider(String providerId) {
        Objects.requireNonNull(providerId, "providerId");
        boolean removed;
        synchronized (writeLock) {
            ProviderEntry[] current = this.providers;
            List<ProviderEntry> next = new ArrayList<>(current.length);
            for (ProviderEntry existing : current) {
                if (!existing.provider().id().equals(providerId)) next.add(existing);
            }
            removed = next.size() != current.length;
            if (removed) this.providers = next.toArray(ProviderEntry[]::new);
        }
        if (removed) probeCache.invalidateAll();
        return removed;
    }

    public int providerCount() { return providers.length; }

    /** Evaluates an online player's action at {@code location} (using cached event probe if all SPIs abstain). */
    @HotPath
    public ProtectionVerdict canPerform(Player player, Location location, ProtectionAction action) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(location, "location");
        World world = Objects.requireNonNull(location.getWorld(), "location.world");
        return evaluate(player.getUniqueId(), player, world, location.getBlockX(), location.getBlockY(), location.getBlockZ(), action);
    }

    /** Evaluates a player UUID's action at exact block coordinates (works for offline owners / minions / chests). */
    @HotPath
    public ProtectionVerdict canPerform(
            UUID playerId, World world, int blockX, int blockY, int blockZ, ProtectionAction action
    ) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(world, "world");
        return evaluate(playerId, null, world, blockX, blockY, blockZ, action);
    }

    /** Immediately clears cached synthetic event probe verdicts for {@code playerId}. */
    public void invalidatePlayer(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        probeCache.asMap().keySet().removeIf(k -> k.playerId().equals(playerId));
    }

    public void invalidateAll() { probeCache.invalidateAll(); }

    @Override
    public void close() {
        synchronized (writeLock) { providers = new ProviderEntry[0]; }
        probeCache.invalidateAll();
    }

    private ProtectionVerdict evaluate(
            UUID playerId, @Nullable Player onlinePlayer, World world,
            int x, int y, int z, ProtectionAction action
    ) {
        Objects.requireNonNull(action, "action");
        if (ProtectionProbe.isProbing()) return ProtectionVerdict.DEFAULT_ALLOW;
        ProviderEntry firstAllow = null;
        ProviderEntry[] snapshot = this.providers;
        for (int i = 0; i < snapshot.length; i++) {
            ProviderEntry entry = snapshot[i];
            ProtectionProvider provider = entry.provider();
            ProviderDecision decision = provider.evaluate(playerId, world, x, y, z, action);
            if (decision == ProviderDecision.DENY) {
                return ProtectionVerdict.denied(provider.id(), provider.denyReason(playerId, world, x, y, z, action));
            }
            if (decision == ProviderDecision.ALLOW && firstAllow == null) firstAllow = entry;
        }
        if (firstAllow != null) return firstAllow.allowVerdict();
        if (!eventProbeEnabled || onlinePlayer == null) return ProtectionVerdict.DEFAULT_ALLOW;
        return evaluateProbeCached(playerId, onlinePlayer, world, x, y, z, action);
    }

    private ProtectionVerdict evaluateProbeCached(
            UUID playerId, Player onlinePlayer, World world, int x, int y, int z, ProtectionAction action
    ) {
        VerdictKey key = new VerdictKey(playerId, world.getUID(), PackedPos.packBlock(x, y, z), action);
        ProtectionVerdict cached = probeCache.getIfPresent(key);
        if (cached != null) return cached;
        ProtectionVerdict probed = probeRunner.probe(onlinePlayer, world, x, y, z, action);
        probeCache.put(key, probed);
        return probed;
    }
}
