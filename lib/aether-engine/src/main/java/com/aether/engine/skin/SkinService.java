package com.aether.engine.skin;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.exec.BackgroundIoExecutor.IoDomain;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionListener;
import com.aether.engine.session.SessionRegistry;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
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
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * Managed asynchronous skin and player-head resolution service combining Paper 26.3's native
 * {@code PaperFilledProfileCache} (in-memory L0 lookup), unified positive/negative caching,
 * single-flight deduplication on {@link IoDomain#NETWORK} virtual threads, and an optional
 * {@link SkinProvider} SPI for external skin backends.
 */
@ThreadSafe
public final class SkinService implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(SkinService.class);
    public static final int DEFAULT_MAX_ENTRIES = 2048;

    /** Callback notified asynchronously whenever a player's live skin changes. */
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
    private final @Nullable Registration sessionListenerReg;
    private final Set<ChangeListener> changeListeners = ConcurrentHashMap.newKeySet();
    private final Set<SnapshotLookup> snapshotLookups = ConcurrentHashMap.newKeySet();
    private final AtomicReference<@Nullable SkinProvider> externalProvider = new AtomicReference<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public SkinService(BackgroundIoExecutor io) {
        this(null, io);
    }

    public SkinService(@Nullable SessionRegistry sessions, BackgroundIoExecutor io) {
        Objects.requireNonNull(io, "io");
        this.cache = new SkinCacheStore(io.lane(IoDomain.NETWORK), closed::get);
        if (sessions != null) {
            this.sessionListenerReg = sessions.addListener(new SessionListener() {
                @Override
                public void onJoin(AetherSession session, Player player) {
                    if (!closed.get()) cacheLivePlayer(player);
                }
            });
        } else {
            this.sessionListenerReg = null;
        }
    }

    /** Attaches or detaches an external {@link SkinProvider} bridge. */
    public void setProvider(@Nullable SkinProvider provider) {
        externalProvider.set(provider);
    }

    /** Atomically detaches {@code expected} only if it is still the active external provider. */
    public void clearProvider(SkinProvider expected) {
        Objects.requireNonNull(expected, "expected");
        externalProvider.compareAndSet(expected, null);
    }

    public boolean hasExternalProvider() {
        SkinProvider provider = externalProvider.get();
        return provider != null && provider.isAvailable();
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

    /** Seeds a persisted offline player skin snapshot (for offline/proxy server setups). */
    public void seedPlayerSnapshot(UUID playerId, @Nullable String playerName, ResolvedSkin skin) {
        putPlayer(Objects.requireNonNull(playerId, "playerId"), normalizeOptionalName(playerName), Objects.requireNonNull(skin, "skin"));
    }

    /** Reads an online player's live {@code PlayerProfile} (including externally applied live skin updates). */
    public Optional<ResolvedSkin> cacheLivePlayer(Player player) {
        Objects.requireNonNull(player, "player");
        Optional<ResolvedSkin> live = ResolvedSkin.fromPlayer(player);
        live.ifPresent(skin -> putPlayer(player.getUniqueId(), normalizeOptionalName(player.getName()), skin));
        return live;
    }

    public void invalidatePlayer(UUID playerId) { cache.invalidate(SkinCacheStore.playerKey(Objects.requireNonNull(playerId, "playerId"))); }
    public void clearCaches() { cache.clearAll(); }

    /** Synchronous in-memory lookup: static textures, live players, PaperFilledProfileCache, or local cache. */
    public Optional<ResolvedSkin> resolveSync(SkinSource source, @Nullable Player contextPlayer) {
        Objects.requireNonNull(source, "source");
        return switch (source) {
            case SkinSource.Texture tex -> Optional.of(tex.toResolvedSkin());
            case SkinSource.Mirror ignored -> resolveMirrorSync(contextPlayer);
            case SkinSource.PlayerId pid -> resolvePlayerSync(pid.uuid(), pid.lastKnownName());
            case SkinSource.Named n -> resolveNamedSync(n.name(), n.externalOnly());
            case SkinSource.Url u -> unwrap(cache.get(SkinCacheStore.urlKey(u.url(), u.slim())));
        };
    }

    /** Resolves {@code source} from in-memory caches or asynchronously on {@link IoDomain#NETWORK} virtual threads. */
    public CompletableFuture<Optional<ResolvedSkin>> resolveAsync(SkinSource source, @Nullable Player contextPlayer) {
        Objects.requireNonNull(source, "source");
        return switch (source) {
            case SkinSource.Texture tex -> CompletableFuture.completedFuture(Optional.of(tex.toResolvedSkin()));
            case SkinSource.Mirror ignored -> resolveMirrorAsync(contextPlayer);
            case SkinSource.PlayerId pid -> resolvePlayerTrusted(pid.uuid(), pid.lastKnownName());
            case SkinSource.Named n -> resolveNamedTrusted(n.name(), n.externalOnly());
            case SkinSource.Url u -> resolveUrlTrusted(u.url(), u.slim());
        };
    }

    public CompletableFuture<Optional<ResolvedSkin>> resolvePlayerAsync(UUID uuid, @Nullable String lastKnownName) {
        return resolvePlayerTrusted(Objects.requireNonNull(uuid, "uuid"), normalizeOptionalName(lastKnownName));
    }

    public CompletableFuture<Optional<ResolvedSkin>> resolveNamedAsync(String name) { return resolveNamedAsync(name, false); }

    public CompletableFuture<Optional<ResolvedSkin>> resolveNamedAsync(String name, boolean externalOnly) {
        String trimmed = Objects.requireNonNull(name, "name").strip();
        if (trimmed.isEmpty()) throw new IllegalArgumentException("Skin name must not be blank");
        return resolveNamedTrusted(trimmed, externalOnly);
    }

    public CompletableFuture<Optional<ResolvedSkin>> resolveUrlAsync(String url, boolean slim) {
        String trimmed = Objects.requireNonNull(url, "url").strip();
        if (trimmed.isEmpty()) throw new IllegalArgumentException("Skin URL must not be blank");
        return resolveUrlTrusted(trimmed, slim);
    }

    private CompletableFuture<Optional<ResolvedSkin>> resolvePlayerTrusted(UUID uuid, @Nullable String normalizedName) {
        Optional<ResolvedSkin> live = resolveOnlineByUuid(uuid);
        if (live.isPresent()) return CompletableFuture.completedFuture(live);
        String key = SkinCacheStore.playerKey(uuid);
        SkinCacheStore.Entry cached = cache.get(key);
        if (cached != null) return CompletableFuture.completedFuture(Optional.ofNullable(cached.skin()));
        Optional<ResolvedSkin> paperHit = SkinCacheStore.lookupPaperFilledCache(uuid, normalizedName);
        if (paperHit.isPresent()) {
            putPlayer(uuid, normalizedName, paperHit.get());
            return CompletableFuture.completedFuture(paperHit);
        }
        return resolveCachedBlocking(key, () -> queryBlockingPlayer(uuid, normalizedName), skin -> {
            if (skin != null && normalizedName != null) {
                cache.put(SkinCacheStore.namedKey(normalizedName, false), skin);
            }
        });
    }

    private CompletableFuture<Optional<ResolvedSkin>> resolveNamedTrusted(String name, boolean externalOnly) {
        String key = SkinCacheStore.namedKey(name, externalOnly);
        SkinCacheStore.Entry cached = cache.get(key);
        if (cached != null) return CompletableFuture.completedFuture(Optional.ofNullable(cached.skin()));
        if (!externalOnly) {
            Optional<ResolvedSkin> paperHit = SkinCacheStore.lookupPaperFilledCache(null, name);
            if (paperHit.isPresent()) {
                cache.put(key, paperHit.get());
                return CompletableFuture.completedFuture(paperHit);
            }
        }
        return resolveCachedBlocking(key, () -> queryBlockingNamed(name, externalOnly), null);
    }

    private CompletableFuture<Optional<ResolvedSkin>> resolveUrlTrusted(String url, boolean slim) {
        String key = SkinCacheStore.urlKey(url, slim);
        SkinCacheStore.Entry cached = cache.get(key);
        if (cached != null) return CompletableFuture.completedFuture(Optional.ofNullable(cached.skin()));
        return resolveCachedBlocking(key, () -> queryBlockingUrl(url, slim), null);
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

    /** Publishes an externally applied player skin update (e.g. from a {@link SkinProvider} event hook). */
    public void notifyExternalSkinApplied(UUID playerId, ResolvedSkin skin) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(skin, "skin");
        if (closed.get()) return;
        putPlayer(playerId, null, skin);
        for (ChangeListener listener : changeListeners) {
            try {
                listener.onSkinChanged(playerId, skin);
            } catch (RuntimeException ex) {
                LOGGER.warn("SkinService ChangeListener failed for {}", playerId, ex);
            }
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        if (sessionListenerReg != null) sessionListenerReg.close();
        externalProvider.set(null);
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
        return live.isPresent()
                ? CompletableFuture.completedFuture(live)
                : resolvePlayerTrusted(player.getUniqueId(), normalizeOptionalName(player.getName()));
    }

    private Optional<ResolvedSkin> resolvePlayerSync(UUID uuid, @Nullable String normalizedName) {
        Optional<ResolvedSkin> live = resolveOnlineByUuid(uuid);
        if (live.isPresent()) return live;
        Optional<ResolvedSkin> cached = unwrap(cache.get(SkinCacheStore.playerKey(uuid)));
        if (cached.isPresent()) return cached;
        Optional<ResolvedSkin> paperHit = SkinCacheStore.lookupPaperFilledCache(uuid, normalizedName);
        paperHit.ifPresent(s -> putPlayer(uuid, normalizedName, s));
        return paperHit;
    }

    private Optional<ResolvedSkin> resolveNamedSync(String name, boolean externalOnly) {
        Optional<ResolvedSkin> cached = unwrap(cache.get(SkinCacheStore.namedKey(name, externalOnly)));
        if (cached.isPresent() || externalOnly) return cached;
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
        SkinProvider provider = externalProvider.get();
        if (provider != null && provider.isAvailable()) {
            Optional<ResolvedSkin> extHit = provider.resolvePlayerBlocking(uuid, name);
            if (extHit.isPresent()) return extHit;
        }
        return SkinCacheStore.completeViaPaperProfile(uuid, name);
    }

    private Optional<ResolvedSkin> queryBlockingNamed(String name, boolean externalOnly) {
        SkinProvider provider = externalProvider.get();
        if (provider != null && provider.isAvailable()) {
            Optional<ResolvedSkin> extHit = provider.resolveNamedBlocking(name);
            if (extHit.isPresent()) return extHit;
        }
        return externalOnly ? Optional.empty() : SkinCacheStore.completeViaPaperProfile(null, name);
    }

    private Optional<ResolvedSkin> queryBlockingUrl(String url, boolean slim) {
        SkinProvider provider = externalProvider.get();
        return (provider != null && provider.isAvailable()) ? provider.resolveUrlBlocking(url, slim) : Optional.empty();
    }

    private void putPlayer(UUID uuid, @Nullable String normalizedName, ResolvedSkin skin) {
        cache.put(SkinCacheStore.playerKey(uuid), skin);
        if (normalizedName != null) cache.put(SkinCacheStore.namedKey(normalizedName, false), skin);
    }

    private static @Nullable String normalizeOptionalName(@Nullable String name) {
        if (name == null) return null;
        String trimmed = name.strip();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static Optional<ResolvedSkin> unwrap(SkinCacheStore.@Nullable Entry entry) {
        return entry != null ? Optional.ofNullable(entry.skin()) : Optional.empty();
    }
}
