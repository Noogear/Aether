package com.aether.gameplay.protection;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.registry.AetherRegistry;
import com.aether.core.registry.RegistryHub;
import com.aether.core.spatial.PackedPos;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Multi-provider spatial protection coordinator with deterministic priority ordering:
 * <ul>
 *   <li>Layer 1 (SPI): live evaluation across registered {@link ProtectionProvider}s
 *       (never stale on permission/membership changes; pre-allocated allow verdicts).</li>
 *   <li>Layer 2 (Fallback Probe): when all providers abstain, online queries optionally run a
 *       short-TTL cached pre-{@code MONITOR} synthetic Bukkit event probe ({@link ProtectionProbe})
 *       to integrate seamlessly with third-party claim plugins without requiring explicit hooks.</li>
 * </ul>
 */
@ThreadSafe
public final class ProtectionService implements AutoCloseable {

    @FunctionalInterface
    interface ProbeRunner {
        ProtectionVerdict probe(Player player, World world, int blockX, int blockY, int blockZ, ProtectionAction action);
    }

    private record ProviderEntry(ProtectionProvider provider, ProtectionVerdict allowVerdict) {}
    private record ProviderSnapshot(long epoch, ProviderEntry[] entries) {}
    private record VerdictKey(UUID playerId, long epoch, UUID worldId, long packedBlock, ProtectionAction action) {}

    private final AetherRegistry<ProtectionProvider> providers;
    private volatile @Nullable ProviderSnapshot providerSnapshot;
    private final Cache<VerdictKey, ProtectionVerdict> probeCache;
    private final Cache<UUID, Long> playerInvalidations;
    private final AtomicLong invalidationSeq = new AtomicLong();
    private final boolean eventProbeEnabled;
    private final @Nullable ProtectionProbe ownedProbe;
    private final ProbeRunner probeRunner;

    public ProtectionService(boolean eventProbeEnabled, Duration probeCacheTtl, int probeCacheMaxEntries) {
        this(eventProbeEnabled, probeCacheTtl, probeCacheMaxEntries, new ProtectionProbe(),
                AetherRegistry.create("protection_provider"));
    }

    public ProtectionService(
            boolean eventProbeEnabled, Duration probeCacheTtl, int probeCacheMaxEntries, RegistryHub hub
    ) {
        this(eventProbeEnabled, probeCacheTtl, probeCacheMaxEntries, new ProtectionProbe(),
                Objects.requireNonNull(hub, "hub").getOrCreate(GameplayRegistries.PROTECTION_PROVIDER));
    }

    private ProtectionService(
            boolean eventProbeEnabled, Duration probeCacheTtl, int probeCacheMaxEntries,
            ProtectionProbe probe, AetherRegistry<ProtectionProvider> providers
    ) {
        this(eventProbeEnabled, probeCacheTtl, probeCacheMaxEntries, probe, probe::probe, providers);
    }

    ProtectionService(
            boolean eventProbeEnabled, Duration probeCacheTtl, int probeCacheMaxEntries, ProbeRunner probeRunner
    ) {
        this(eventProbeEnabled, probeCacheTtl, probeCacheMaxEntries, null, probeRunner,
                AetherRegistry.create("protection_provider"));
    }

    private ProtectionService(
            boolean eventProbeEnabled, Duration probeCacheTtl, int probeCacheMaxEntries,
            @Nullable ProtectionProbe ownedProbe, ProbeRunner probeRunner, AetherRegistry<ProtectionProvider> providers
    ) {
        Objects.requireNonNull(probeCacheTtl, "probeCacheTtl");
        if (probeCacheTtl.isNegative() || probeCacheTtl.isZero()) {
            throw new IllegalArgumentException("probeCacheTtl must be positive: " + probeCacheTtl);
        }
        if (probeCacheMaxEntries < 16) {
            throw new IllegalArgumentException("probeCacheMaxEntries must be >= 16: " + probeCacheMaxEntries);
        }
        this.eventProbeEnabled = eventProbeEnabled;
        this.ownedProbe = ownedProbe;
        this.probeRunner = Objects.requireNonNull(probeRunner, "probeRunner");
        this.providers = Objects.requireNonNull(providers, "providers");
        this.probeCache = Caffeine.newBuilder()
                .maximumSize(probeCacheMaxEntries)
                .expireAfterWrite(probeCacheTtl)
                .build();
        this.playerInvalidations = Caffeine.newBuilder()
                .maximumSize(probeCacheMaxEntries)
                .expireAfterWrite(probeCacheTtl.multipliedBy(2))
                .build();
    }

    public static ProtectionService createDefault() {
        return new ProtectionService(true, Duration.ofMillis(500), 16_384);
    }

    public static ProtectionService createDefault(RegistryHub hub) {
        return new ProtectionService(true, Duration.ofMillis(500), 16_384, hub);
    }

    /** Returns {@code true} on threads currently executing a synthetic {@link ProtectionProbe}. */
    public static boolean isProbing() { return ProtectionProbe.isProbing(); }

    /** Registers a protection provider in deterministic priority order; closing the handle removes it. */
    public ResourceScope.Registration registerProvider(ProtectionProvider provider) {
        Objects.requireNonNull(provider, "provider");
        ResourceScope.Registration reg = providers.register(
                provider.id(), provider, provider.id(), provider.priority(), List.of()
        );
        providerSnapshot = null;
        probeCache.invalidateAll();
        return () -> {
            reg.close();
            providerSnapshot = null;
            probeCache.invalidateAll();
        };
    }

    public boolean unregisterProvider(String providerId) {
        boolean removed = providers.unregister(Objects.requireNonNull(providerId, "providerId"));
        if (removed) {
            providerSnapshot = null;
            probeCache.invalidateAll();
        }
        return removed;
    }

    public int providerCount() { return providers.size(); }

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

    /** Immediately invalidates cached synthetic event probe verdicts for {@code playerId} in O(1). */
    public void invalidatePlayer(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        playerInvalidations.put(playerId, invalidationSeq.incrementAndGet());
    }

    public void invalidateAll() {
        probeCache.invalidateAll();
        playerInvalidations.invalidateAll();
        if (ownedProbe != null) ownedProbe.clearCache();
    }

    @Override
    public void close() {
        providers.clear();
        providerSnapshot = null;
        probeCache.invalidateAll();
        playerInvalidations.invalidateAll();
        if (ownedProbe != null) ownedProbe.clearCache();
    }

    /** Evaluates Layer 1 protection providers without invoking fallback Bukkit event probes. */
    @HotPath
    public ProtectionVerdict evaluateProviders(Player player, Location location, ProtectionAction action) {
        return authorizeProviders(player, location, action, true);
    }

    /**
     * Evaluates Layer 1 protection providers without invoking fallback Bukkit event probes.
     * Invokes {@link ProtectionProvider#onCommittedAction} on allowing providers only when
     * {@code preCheck} is {@code false} and no provider vetoes the action.
     */
    @HotPath
    public ProtectionVerdict authorizeProviders(
            Player player, Location location, ProtectionAction action, boolean preCheck
    ) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(location, "location");
        Objects.requireNonNull(action, "action");
        World world = Objects.requireNonNull(location.getWorld(), "location.world");
        ProtectionVerdict verdict = runProviders(
                player, player.getUniqueId(), world,
                location.getBlockX(), location.getBlockY(), location.getBlockZ(), action, preCheck
        );
        return verdict != null ? verdict : ProtectionVerdict.DEFAULT_ALLOW;
    }

    private ProtectionVerdict evaluate(
            UUID playerId, @Nullable Player onlinePlayer, World world,
            int x, int y, int z, ProtectionAction action
    ) {
        Objects.requireNonNull(action, "action");
        ProtectionVerdict spiVerdict = runProviders(onlinePlayer, playerId, world, x, y, z, action, true);
        if (spiVerdict != null) return spiVerdict;
        if (!eventProbeEnabled || onlinePlayer == null) return ProtectionVerdict.DEFAULT_ALLOW;
        return evaluateProbeCached(playerId, onlinePlayer, world, x, y, z, action);
    }

    private @Nullable ProtectionVerdict runProviders(
            @Nullable Player onlinePlayer, UUID playerId, World world,
            int x, int y, int z, ProtectionAction action, boolean preCheck
    ) {
        if (ProtectionProbe.isProbing()) return ProtectionVerdict.DEFAULT_ALLOW;
        ProviderEntry firstAllow = null;
        List<ProtectionProvider> extraAllows = null;
        ProviderEntry[] snapshot = providerEntries();
        for (int i = 0; i < snapshot.length; i++) {
            ProviderEntry entry = snapshot[i];
            ProtectionProvider provider = entry.provider();
            ProviderDecision decision = provider.evaluate(onlinePlayer, playerId, world, x, y, z, action);
            if (decision == ProviderDecision.DENY) {
                return ProtectionVerdict.denied(provider.id(), provider.denyReason(playerId, world, x, y, z, action));
            }
            if (decision == ProviderDecision.ALLOW) {
                if (firstAllow == null) firstAllow = entry;
                else if (!preCheck) {
                    if (extraAllows == null) extraAllows = new ArrayList<>(2);
                    extraAllows.add(provider);
                }
            }
        }
        if (firstAllow == null) return null;
        if (!preCheck) notifyCommitted(firstAllow.provider(), extraAllows, playerId, world, x, y, z, action);
        return firstAllow.allowVerdict();
    }

    private ProviderEntry[] providerEntries() {
        long rev = providers.epoch();
        ProviderSnapshot cached = providerSnapshot;
        if (cached != null && cached.epoch() == rev) return cached.entries();
        ProtectionProvider[] list = providers.valuesArray(ProtectionProvider[]::new);
        ProviderEntry[] entries = new ProviderEntry[list.length];
        for (int i = 0; i < list.length; i++) {
            ProtectionProvider provider = list[i];
            entries[i] = new ProviderEntry(provider, ProtectionVerdict.allowed(provider.id()));
        }
        providerSnapshot = new ProviderSnapshot(rev, entries);
        return entries;
    }

    private static void notifyCommitted(
            ProtectionProvider first, @Nullable List<ProtectionProvider> extras,
            UUID playerId, World world, int x, int y, int z, ProtectionAction action
    ) {
        first.onCommittedAction(playerId, world, x, y, z, action);
        if (extras == null) return;
        for (int i = 0, n = extras.size(); i < n; i++) {
            extras.get(i).onCommittedAction(playerId, world, x, y, z, action);
        }
    }

    private ProtectionVerdict evaluateProbeCached(
            UUID playerId, Player onlinePlayer, World world, int x, int y, int z, ProtectionAction action
    ) {
        Long epochObj = playerInvalidations.getIfPresent(playerId);
        long epoch = epochObj != null ? epochObj : 0L;
        VerdictKey key = new VerdictKey(playerId, epoch, world.getUID(), PackedPos.packBlock(x, y, z), action);
        ProtectionVerdict cached = probeCache.getIfPresent(key);
        if (cached != null) return cached;
        ProtectionVerdict probed = probeRunner.probe(onlinePlayer, world, x, y, z, action);
        if (probed != ProtectionVerdict.DEFAULT_ALLOW) {
            probeCache.put(key, probed);
        }
        return probed;
    }
}
