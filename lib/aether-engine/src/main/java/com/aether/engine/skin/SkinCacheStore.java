package com.aether.engine.skin;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.engine.runtime.KeyedCoalescer;
import com.destroystokyo.paper.profile.PlayerProfile;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import io.papermc.paper.profile.PaperFilledProfileCache;
import net.minecraft.server.MinecraftServer;
import org.bukkit.Bukkit;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Package-private unified skin cache layer combining Paper 26.3's native {@link PaperFilledProfileCache}
 * (in-memory L0 lookup), bounded positive/negative Caffeine caching, single-flight virtual-thread
 * deduplication, and offline-UUID-safe Paper {@link PlayerProfile} Mojang fallback.
 */
@ThreadSafe
final class SkinCacheStore {

    private static final Logger LOGGER = LoggerFactory.getLogger(SkinCacheStore.class);
    private static final long POSITIVE_TTL_NANOS = TimeUnit.MINUTES.toNanos(30L);
    private static final long NEGATIVE_TTL_NANOS = TimeUnit.SECONDS.toNanos(60L);

    record Entry(@Nullable ResolvedSkin skin, long ttlNanos) {}

    private final BooleanSupplier closed;
    private final Cache<String, Entry> cache;
    private final KeyedCoalescer.Loads<String, Optional<ResolvedSkin>> inFlight;

    SkinCacheStore(BackgroundIoExecutor networkIo, BooleanSupplier closed) {
        inFlight = new KeyedCoalescer.Loads<>(networkIo);
        this.closed = closed;
        this.cache = Caffeine.newBuilder().maximumSize(SkinService.DEFAULT_MAX_ENTRIES).expireAfter(new Expiry<String, Entry>() {
            @Override public long expireAfterCreate(String k, Entry v, long now) { return v.ttlNanos(); }
            @Override public long expireAfterUpdate(String k, Entry v, long now, long rem) { return v.ttlNanos(); }
            @Override public long expireAfterRead(String k, Entry v, long now, long rem) { return rem; }
        }).build();
    }

    @Nullable Entry get(String key) { return cache.getIfPresent(key); }

    void put(String key, @Nullable ResolvedSkin skin) {
        cache.put(key, new Entry(skin, skin != null ? POSITIVE_TTL_NANOS : NEGATIVE_TTL_NANOS));
    }

    void invalidate(String key) { cache.invalidate(key); }

    void clearAll() {
        cache.invalidateAll();
        inFlight.clear();
    }

    CompletableFuture<Optional<ResolvedSkin>> singleFlight(String key, Supplier<Optional<ResolvedSkin>> work) {
        if (closed.getAsBoolean()) return CompletableFuture.completedFuture(Optional.empty());
        return inFlight.async(key, work);
    }

    /** In-memory lookup into Paper 26.3's server-wide {@link PaperFilledProfileCache}. */
    static Optional<ResolvedSkin> lookupPaperFilledCache(@Nullable UUID uuid, @Nullable String name) {
        if (Bukkit.getServer() == null) return Optional.empty();
        return NativeProfileCache.lookup(uuid, name);
    }

    /** Completes via Paper's Mojang profile fetcher, skipping offline v3 UUIDs to avoid guaranteed 404s. */
    static Optional<ResolvedSkin> completeViaPaperProfile(@Nullable UUID rawUuid, @Nullable String name) {
        UUID mojangUuid = isOnlineMojangUuid(rawUuid) ? rawUuid : null;
        if (Bukkit.getServer() == null || (mojangUuid == null && name == null)) {
            return Optional.empty();
        }
        try {
            PlayerProfile profile = Bukkit.createProfile(mojangUuid, name);
            if (profile.complete(true, true)) return ResolvedSkin.fromProfile(profile);
        } catch (RuntimeException ex) {
            LOGGER.debug("Paper PlayerProfile fallback failed for {}/{}: {}", mojangUuid, name, ex.getMessage());
        }
        return Optional.empty();
    }

    static boolean isOnlineMojangUuid(@Nullable UUID uuid) {
        return uuid != null && uuid.version() == 4;
    }

    static Optional<ResolvedSkin> fromGameProfile(@Nullable GameProfile profile) {
        return NativeProfileCache.fromGameProfile(profile);
    }

    static String playerKey(UUID id) { return "u:" + id; }
    static String namedKey(String name, boolean explicitSr) { return (explicitSr ? "sr:" : "n:") + name.toLowerCase(Locale.ROOT); }
    static String urlKey(String url, boolean slim) { return (slim ? "us:" : "uc:") + url; }

    private static final class NativeProfileCache {
        private NativeProfileCache() {}

        static Optional<ResolvedSkin> lookup(@Nullable UUID uuid, @Nullable String name) {
            MinecraftServer server = MinecraftServer.getServer();
            if (server == null) return Optional.empty();
            PaperFilledProfileCache filled = server.services().paper().filledProfileCache();
            GameProfile gp = uuid != null ? filled.getIfCached(uuid) : null;
            if (gp == null && name != null) gp = filled.getIfCached(name);
            return fromGameProfile(gp);
        }

        static Optional<ResolvedSkin> fromGameProfile(@Nullable GameProfile profile) {
            if (profile == null) return Optional.empty();
            for (Property prop : profile.properties().get(ResolvedSkin.TEXTURES_PROPERTY)) {
                if (!prop.value().isBlank()) return Optional.of(new ResolvedSkin(prop.value(), prop.signature()));
            }
            return Optional.empty();
        }
    }
}
