package com.aether.engine.skin;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.exec.BackgroundIoExecutor.IoDomain;
import com.aether.core.kernel.ResourceScope.Registration;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * Managed asynchronous skin &amp; player-head resolution service combining Paper 26.3's native
 * {@code PaperFilledProfileCache} (zero-IO L0 reuse), unified positive/negative caching,
 * single-flight deduplication on {@link IoDomain#NETWORK} virtual threads, and zero-reflection
 * SkinsRestorer v15 integration.
 */
@ThreadSafe
public final class SkinService implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(SkinService.class);
    public static final int DEFAULT_MAX_ENTRIES = 2048;

    /** Callback notified asynchronously whenever a player's live skin changes (e.g. SkinsRestorer {@code SkinApplyEvent}). */
    @FunctionalInterface
    public interface ChangeListener {
        void onSkinChanged(UUID playerId, ResolvedSkin newSkin);
    }

    /** Optional offline snapshot lookup (e.g. backed by a plugin's {@code PlayerDataStore}) invoked on {@code NETWORK} virtual threads. */
    @FunctionalInterface
    public interface SnapshotLookup {
        Optional<ResolvedSkin> find(UUID playerId, @Nullable String lastKnownName);
    }

    private final SkinCacheStore cache;
    private final @Nullable SkinServiceLifecycle lifecycle;
    private final Set<ChangeListener> changeListeners = ConcurrentHashMap.newKeySet();
    private final Set<SnapshotLookup> snapshotLookups = ConcurrentHashMap.newKeySet();
    private volatile @Nullable SkinsRestorerBridge srBridge;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public SkinService(BackgroundIoExecutor io) {
        this(null, io);
    }

    public SkinService(@Nullable Plugin hostPlugin, BackgroundIoExecutor io) {
        Objects.requireNonNull(io, "io");
        this.cache = new SkinCacheStore(io.lane(IoDomain.NETWORK), closed::get);
        if (hostPlugin != null && Bukkit.getServer() != null) {
            this.lifecycle = new SkinServiceLifecycle(hostPlugin, this);
            this.lifecycle.install();
        } else {
            this.lifecycle = null;
        }
    }

    public Registration registerSnapshotLookup(SnapshotLookup lookup) {
        Objects.requireNonNull(lookup, "lookup");
        snapshotLookups.add(lookup);
        return () -> snapshotLookups.remove(lookup);
    }

    public Registration addChangeListener(ChangeListener listener) {
        Objects.requireNonNull(listener, "listener");
        changeListeners.add(listener);
        return () -> changeListeners.remove(listener);
    }

    public boolean isSkinsRestorerActive() {
        SkinsRestorerBridge bridge = srBridge;
        return bridge != null && bridge.isAvailable();
    }

    /** Seeds a persisted offline player skin snapshot (essential for offline/proxy SkinsRestorer setups). */
    public void seedPlayerSnapshot(UUID playerId, @Nullable String playerName, ResolvedSkin skin) {
        putPlayer(Objects.requireNonNull(playerId, "playerId"), playerName, Objects.requireNonNull(skin, "skin"));
    }

    /** Reads an online player's live {@code PlayerProfile} (always reflecting live SkinsRestorer changes). */
    public Optional<ResolvedSkin> cacheLivePlayer(@Nullable Player player) {
        if (player == null) return Optional.empty();
        Optional<ResolvedSkin> live = ResolvedSkin.fromPlayer(player);
        live.ifPresent(skin -> putPlayer(player.getUniqueId(), player.getName(), skin));
        return live;
    }

    public void invalidatePlayer(UUID playerId) { cache.invalidate(SkinCacheStore.playerKey(Objects.requireNonNull(playerId, "playerId"))); }
    public void clearCaches() { cache.clearAll(); }

    /** Zero-IO synchronous fast path: static textures, live players, PaperFilledProfileCache, or local cache. */
    public Optional<ResolvedSkin> resolveSync(SkinSource source, @Nullable Player contextPlayer) {
        Objects.requireNonNull(source, "source");
        return switch (source) {
            case SkinSource.Texture tex -> Optional.of(tex.toResolvedSkin());
            case SkinSource.Mirror ignored -> resolveMirrorSync(contextPlayer);
            case SkinSource.PlayerId pid -> resolvePlayerSync(pid.uuid(), pid.lastKnownName());
            case SkinSource.Named n -> resolveNamedSync(n.name(), n.explicitSkinsRestorer());
            case SkinSource.Url u -> unwrap(cache.get(SkinCacheStore.urlKey(u.url(), u.slim())));
        };
    }

    /** Resolves {@code source} on L0 fast path or once on {@link IoDomain#NETWORK} virtual threads. */
    public CompletableFuture<Optional<ResolvedSkin>> resolveAsync(SkinSource source, @Nullable Player contextPlayer) {
        Objects.requireNonNull(source, "source");
        return switch (source) {
            case SkinSource.Texture tex -> CompletableFuture.completedFuture(Optional.of(tex.toResolvedSkin()));
            case SkinSource.Mirror ignored -> resolveMirrorAsync(contextPlayer);
            case SkinSource.PlayerId pid -> resolvePlayerAsync(pid.uuid(), pid.lastKnownName());
            case SkinSource.Named n -> resolveNamedAsync(n.name(), n.explicitSkinsRestorer());
            case SkinSource.Url u -> resolveUrlAsync(u.url(), u.slim());
        };
    }

    public CompletableFuture<Optional<ResolvedSkin>> resolvePlayerAsync(UUID uuid, @Nullable String lastKnownName) {
        Objects.requireNonNull(uuid, "uuid");
        Optional<ResolvedSkin> live = resolveOnlineByUuid(uuid);
        if (live.isPresent()) return CompletableFuture.completedFuture(live);
        String key = SkinCacheStore.playerKey(uuid);
        SkinCacheStore.Entry cached = cache.get(key);
        if (cached != null) return CompletableFuture.completedFuture(Optional.ofNullable(cached.skin()));
        Optional<ResolvedSkin> paperHit = SkinCacheStore.lookupPaperFilledCache(uuid, lastKnownName);
        if (paperHit.isPresent()) { putPlayer(uuid, lastKnownName, paperHit.get()); return CompletableFuture.completedFuture(paperHit); }
        return resolveCachedBlocking(key, () -> queryBlockingPlayer(uuid, lastKnownName), skin -> {
            if (skin != null && lastKnownName != null && !lastKnownName.isBlank()) {
                cache.put(SkinCacheStore.namedKey(lastKnownName, false), skin);
            }
        });
    }

    public CompletableFuture<Optional<ResolvedSkin>> resolveNamedAsync(String name) { return resolveNamedAsync(name, false); }

    public CompletableFuture<Optional<ResolvedSkin>> resolveNamedAsync(String name, boolean explicitSkinsRestorer) {
        String trimmed = Objects.requireNonNull(name, "name").strip();
        if (trimmed.isEmpty()) return CompletableFuture.completedFuture(Optional.empty());
        String key = SkinCacheStore.namedKey(trimmed, explicitSkinsRestorer);
        SkinCacheStore.Entry cached = cache.get(key);
        if (cached != null) return CompletableFuture.completedFuture(Optional.ofNullable(cached.skin()));
        if (!explicitSkinsRestorer) {
            Optional<ResolvedSkin> paperHit = SkinCacheStore.lookupPaperFilledCache(null, trimmed);
            if (paperHit.isPresent()) { cache.put(key, paperHit.get()); return CompletableFuture.completedFuture(paperHit); }
        }
        return resolveCachedBlocking(key, () -> queryBlockingNamed(trimmed, explicitSkinsRestorer), null);
    }

    public CompletableFuture<Optional<ResolvedSkin>> resolveUrlAsync(String url, boolean slim) {
        String trimmed = Objects.requireNonNull(url, "url").strip();
        if (trimmed.isEmpty()) return CompletableFuture.completedFuture(Optional.empty());
        String key = SkinCacheStore.urlKey(trimmed, slim);
        SkinCacheStore.Entry cached = cache.get(key);
        if (cached != null) return CompletableFuture.completedFuture(Optional.ofNullable(cached.skin()));
        return resolveCachedBlocking(key, () -> queryBlockingUrl(trimmed, slim), null);
    }

    /** Convenience adapter for {@code MenuScreen#asyncSlot}: resolves skin and builds a decorated {@code PLAYER_HEAD}. */
    public CompletableFuture<ItemStack> resolveSkullAsync(
            SkinSource source, @Nullable Player contextPlayer, @Nullable UnaryOperator<ItemStack> decorator
    ) {
        return resolveAsync(source, contextPlayer).thenApply(opt -> {
            ItemStack head = opt.map(ResolvedSkin::toSkullItem).orElseGet(() -> ItemStack.of(Material.PLAYER_HEAD));
            return decorator != null ? Objects.requireNonNull(decorator.apply(head), "decorator result") : head;
        });
    }

    void attachSkinsRestorer(SkinsRestorerBridge bridge) { this.srBridge = Objects.requireNonNull(bridge, "bridge"); }
    void detachSkinsRestorer(SkinsRestorerBridge bridge) { if (this.srBridge == bridge) this.srBridge = null; }

    void handleExternalSkinApplied(UUID playerId, ResolvedSkin skin) {
        if (closed.get()) return;
        putPlayer(playerId, null, skin);
        for (ChangeListener listener : changeListeners) {
            try { listener.onSkinChanged(playerId, skin); }
            catch (RuntimeException ex) { LOGGER.warn("SkinService ChangeListener failed for {}", playerId, ex); }
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        if (lifecycle != null) lifecycle.close();
        srBridge = null;
        changeListeners.clear();
        snapshotLookups.clear();
        cache.clearAll();
    }

    private CompletableFuture<Optional<ResolvedSkin>> resolveCachedBlocking(
            String key, Supplier<Optional<ResolvedSkin>> work, @Nullable Consumer<@Nullable ResolvedSkin> afterPut
    ) {
        return cache.singleFlight(key, () -> {
            Optional<ResolvedSkin> resolved = work.get();
            ResolvedSkin val = resolved.orElse(null);
            cache.put(key, val);
            if (afterPut != null) afterPut.accept(val);
            return resolved;
        });
    }

    private Optional<ResolvedSkin> resolveMirrorSync(@Nullable Player player) {
        if (player == null) return Optional.empty();
        Optional<ResolvedSkin> live = cacheLivePlayer(player);
        return live.isPresent() ? live : unwrap(cache.get(SkinCacheStore.playerKey(player.getUniqueId())));
    }

    private CompletableFuture<Optional<ResolvedSkin>> resolveMirrorAsync(@Nullable Player player) {
        if (player == null) return CompletableFuture.completedFuture(Optional.empty());
        Optional<ResolvedSkin> live = cacheLivePlayer(player);
        return live.isPresent() ? CompletableFuture.completedFuture(live) : resolvePlayerAsync(player.getUniqueId(), player.getName());
    }

    private Optional<ResolvedSkin> resolvePlayerSync(UUID uuid, @Nullable String lastKnownName) {
        Optional<ResolvedSkin> live = resolveOnlineByUuid(uuid);
        if (live.isPresent()) return live;
        Optional<ResolvedSkin> cached = unwrap(cache.get(SkinCacheStore.playerKey(uuid)));
        if (cached.isPresent()) return cached;
        Optional<ResolvedSkin> paperHit = SkinCacheStore.lookupPaperFilledCache(uuid, lastKnownName);
        paperHit.ifPresent(s -> putPlayer(uuid, lastKnownName, s));
        return paperHit;
    }

    private Optional<ResolvedSkin> resolveNamedSync(String name, boolean explicitSr) {
        Optional<ResolvedSkin> cached = unwrap(cache.get(SkinCacheStore.namedKey(name, explicitSr)));
        if (cached.isPresent() || explicitSr) return cached;
        Optional<ResolvedSkin> paperHit = SkinCacheStore.lookupPaperFilledCache(null, name);
        paperHit.ifPresent(s -> cache.put(SkinCacheStore.namedKey(name, false), s));
        return paperHit;
    }

    private Optional<ResolvedSkin> resolveOnlineByUuid(UUID uuid) {
        if (Bukkit.getServer() == null) return Optional.empty();
        Player online = Bukkit.getPlayer(uuid);
        return online != null ? cacheLivePlayer(online) : Optional.empty();
    }

    private Optional<ResolvedSkin> queryBlockingPlayer(UUID uuid, @Nullable String name) {
        for (SnapshotLookup lookup : snapshotLookups) {
            Optional<ResolvedSkin> hit = lookup.find(uuid, name);
            if (hit.isPresent()) return hit;
        }
        SkinsRestorerBridge sr = srBridge;
        if (sr != null && sr.isAvailable()) {
            Optional<ResolvedSkin> srHit = sr.resolvePlayerBlocking(uuid, name);
            if (srHit.isPresent()) return srHit;
        }
        return SkinCacheStore.completeViaPaperProfile(uuid, name);
    }

    private Optional<ResolvedSkin> queryBlockingNamed(String name, boolean explicitSr) {
        SkinsRestorerBridge sr = srBridge;
        if (sr != null && sr.isAvailable()) {
            Optional<ResolvedSkin> srHit = sr.resolveNamedBlocking(name);
            if (srHit.isPresent()) return srHit;
        }
        return explicitSr ? Optional.empty() : SkinCacheStore.completeViaPaperProfile(null, name);
    }

    private Optional<ResolvedSkin> queryBlockingUrl(String url, boolean slim) {
        SkinsRestorerBridge sr = srBridge;
        return (sr != null && sr.isAvailable()) ? sr.resolveUrlBlocking(url, slim) : Optional.empty();
    }

    private void putPlayer(UUID uuid, @Nullable String name, ResolvedSkin skin) {
        cache.put(SkinCacheStore.playerKey(uuid), skin);
        if (name != null && !name.isBlank()) cache.put(SkinCacheStore.namedKey(name, false), skin);
    }

    private static Optional<ResolvedSkin> unwrap(SkinCacheStore.@Nullable Entry entry) {
        return entry != null ? Optional.ofNullable(entry.skin()) : Optional.empty();
    }
}
