package com.aether.engine.skin;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ResourceScope.Registration;
import com.destroystokyo.paper.profile.PlayerProfile;
import com.destroystokyo.paper.profile.ProfileProperty;
import com.google.common.collect.ImmutableMultimap;
import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import com.mojang.authlib.properties.PropertyMap;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link ResolvedSkin}, {@link SkinSource#parse}, {@link SkinService} virtual-thread
 * single-flight deduplication, positive/negative caching, offline snapshots, live player refresh,
 * and {@link SkinProvider} SPI dispatch.
 */
final class SkinServiceTest {

    @Test
    void skinSourceParserCoversAllDeclarativeForms() {
        UUID sampleId = UUID.fromString("123e4567-e89b-12d3-a456-426614174000");
        String longBase64 = "eyJ0ZXh0dXJlcyI6eyJTS0lOIjp7InVybCI6Imh0dHBzOi8vdGV4dHVyZXMubWluZWNyYWZ0Lm5ldC90ZXh0dXJlL2FiYyJ9fX0=";

        assertEquals(SkinSource.Mirror.INSTANCE, SkinSource.parse("mirror"));
        assertEquals(SkinSource.Mirror.INSTANCE, SkinSource.parse("MIRROR"));
        assertEquals(new SkinSource.Named("Dream", true), SkinSource.parse("sr:Dream"));
        assertEquals(new SkinSource.Named("Dream", true), SkinSource.parse("external:Dream"));
        assertEquals(new SkinSource.Url("https://example.com/skin.png", false), SkinSource.parse("url:https://example.com/skin.png"));
        assertEquals(new SkinSource.Url("https://example.com/slim.png", true), SkinSource.parse("slim-url:https://example.com/slim.png"));
        assertEquals(new SkinSource.Url("https://example.com/raw.png", false), SkinSource.parse("https://example.com/raw.png"));
        assertEquals(new SkinSource.PlayerId(sampleId, null), SkinSource.parse(sampleId.toString()));
        assertEquals(new SkinSource.PlayerId(sampleId, null), SkinSource.parse("uuid:" + sampleId));
        assertEquals(new SkinSource.Texture(longBase64, null), SkinSource.parse(longBase64));
        assertEquals(new SkinSource.Texture("abc123", null), SkinSource.parse("texture:abc123"));
        assertEquals(new SkinSource.Named("Alex", false), SkinSource.parse("Alex"));
        assertNull(SkinSource.parse("   "));
        assertThrows(IllegalArgumentException.class, () -> SkinSource.parse("uuid:bad"));
        assertThrows(IllegalArgumentException.class, () -> SkinSource.parse("url:"));
        assertThrows(IllegalArgumentException.class, () -> SkinSource.parse("url:   "));
        assertThrows(IllegalArgumentException.class, () -> SkinSource.parse("external: "));
        assertThrows(IllegalArgumentException.class, () -> SkinSource.parse("sr:"));
        assertThrows(IllegalArgumentException.class, () -> SkinSource.parse("texture:"));

        assertTrue(SkinCacheStore.isOnlineMojangUuid(UUID.randomUUID()));
        assertFalse(SkinCacheStore.isOnlineMojangUuid(UUID.nameUUIDFromBytes("OfflinePlayer:Alex".getBytes(StandardCharsets.UTF_8))));
        assertFalse(SkinCacheStore.isOnlineMojangUuid(null));
        GameProfile gp = new GameProfile(
                UUID.randomUUID(), "Alex",
                new PropertyMap(ImmutableMultimap.of("textures", new Property("textures", "gp_val", "gp_sig")))
        );
        assertEquals(Optional.of(new ResolvedSkin("gp_val", "gp_sig")), SkinCacheStore.fromGameProfile(gp));

        ResolvedSkin signed = new ResolvedSkin(" val ", " sig ");
        assertEquals("val", signed.value());
        assertEquals("sig", signed.signature());
        assertTrue(signed.hasSignature());
        assertFalse(new ResolvedSkin("val", "   ").hasSignature());
        assertThrows(IllegalArgumentException.class, () -> new ResolvedSkin("  ", null));
    }

    @Test
    void skinServiceDeduplicatesRequestsRespectsCachesAndDispatchesExternalProviderSpi() throws Exception {
        UUID offlineId = UUID.randomUUID();
        ResolvedSkin expected = new ResolvedSkin("tex_offline_v1", "sig_offline_v1");
        AtomicInteger blockingCalls = new AtomicInteger();
        AtomicReference<Boolean> ranOnVirtualThread = new AtomicReference<>(false);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        try (BackgroundIoExecutor io = new BackgroundIoExecutor("skin-test", 16);
             SkinService service = new SkinService(io)) {
            Registration lookupReg = service.registerSnapshotLookup((uuid, lastKnownName) -> {
                if (!offlineId.equals(uuid)) return Optional.empty();
                blockingCalls.incrementAndGet();
                ranOnVirtualThread.set(Thread.currentThread().isVirtual());
                entered.countDown();
                try {
                    release.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
                return Optional.of(expected);
            });

            List<CompletableFuture<Optional<ResolvedSkin>>> futures = new ArrayList<>();
            for (int i = 0; i < 16; i++) futures.add(service.resolvePlayerAsync(offlineId, "OfflineHero"));
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            release.countDown();
            for (var f : futures) assertEquals(Optional.of(expected), f.get(3, TimeUnit.SECONDS));
            assertEquals(1, blockingCalls.get());
            assertTrue(ranOnVirtualThread.get());
            lookupReg.close();

            assertEquals(Optional.of(expected), service.resolveSync(SkinSource.player(offlineId, "OfflineHero"), null));
            assertEquals(Optional.of(expected), service.resolvePlayerAsync(offlineId, "OfflineHero").get(1, TimeUnit.SECONDS));
            assertEquals(1, blockingCalls.get());

            AtomicInteger namedCalls = new AtomicInteger();
            SkinProvider stubProvider = new SkinProvider() {
                @Override public boolean isAvailable() { return true; }
                @Override public Optional<ResolvedSkin> resolvePlayerBlocking(UUID id, @Nullable String name) {
                    return "ExtPlayer".equals(name) ? Optional.of(new ResolvedSkin("ext_p", "sig_p")) : Optional.empty();
                }
                @Override public Optional<ResolvedSkin> resolveNamedBlocking(String name) {
                    namedCalls.incrementAndGet();
                    return "CustomSkin".equals(name) ? Optional.of(new ResolvedSkin("ext_n", "sig_n")) : Optional.empty();
                }
                @Override public Optional<ResolvedSkin> resolveUrlBlocking(String url, boolean slim) {
                    return slim ? Optional.of(new ResolvedSkin("ext_u", "sig_u")) : Optional.empty();
                }
            };
            service.setProvider(stubProvider);
            assertTrue(service.hasExternalProvider());
            assertEquals(Optional.empty(), service.resolveNamedAsync("NoSuchPlayer").get(3, TimeUnit.SECONDS));
            assertEquals(Optional.empty(), service.resolveNamedAsync("NoSuchPlayer").get(3, TimeUnit.SECONDS));
            assertEquals(1, namedCalls.get());
            assertEquals(Optional.of(new ResolvedSkin("ext_n", "sig_n")),
                    service.resolveAsync(SkinSource.external("CustomSkin"), null).get(3, TimeUnit.SECONDS));
            assertEquals(Optional.of(new ResolvedSkin("ext_u", "sig_u")),
                    service.resolveAsync(SkinSource.url("https://example.com/a.png", true), null).get(3, TimeUnit.SECONDS));
            assertThrows(IllegalArgumentException.class, () -> service.resolveNamedAsync("   "));
            assertThrows(IllegalArgumentException.class, () -> service.resolveUrlAsync("   ", false));

            List<ResolvedSkin> updates = new ArrayList<>();
            UUID liveId = UUID.randomUUID();
            Registration listenerReg = service.addChangeListener((id, s) -> {
                if (liveId.equals(id)) updates.add(s);
            });
            service.notifyExternalSkinApplied(liveId, new ResolvedSkin("pushed_v1", "sig_1"));
            assertEquals(List.of(new ResolvedSkin("pushed_v1", "sig_1")), updates);
            listenerReg.close();

            service.clearProvider(stubProvider);
            assertFalse(service.hasExternalProvider());

            Player player = stubPlayerWithSkin(liveId, "LivePlayer", "live_v1", "sig_1");
            assertEquals(Optional.of(new ResolvedSkin("live_v1", "sig_1")), service.resolveSync(SkinSource.mirror(), player));
            service.invalidatePlayer(liveId);
            Player updatedPlayer = stubPlayerWithSkin(liveId, "LivePlayer", "live_v2", "sig_2");
            assertEquals(Optional.of(new ResolvedSkin("live_v2", "sig_2")), service.resolveSync(SkinSource.mirror(), updatedPlayer));
        }
    }

    @FunctionalInterface
    private interface ProxyDispatch {
        @Nullable Object invoke(String method, Object[] args) throws Throwable;
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> iface, ProxyDispatch dispatch) {
        return (T) Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface}, (p, m, a) -> switch (m.getName()) {
            case "equals" -> p == a[0];
            case "hashCode" -> System.identityHashCode(p);
            case "toString" -> iface.getSimpleName() + "Stub";
            default -> dispatch.invoke(m.getName(), a == null ? new Object[0] : a);
        });
    }

    private static Player stubPlayerWithSkin(UUID uuid, String name, String value, String signature) {
        Set<ProfileProperty> props = Set.of(new ProfileProperty("textures", value, signature));
        PlayerProfile profile = proxy(PlayerProfile.class, (m, a) -> "getProperties".equals(m) ? props : null);
        return proxy(Player.class, (m, a) -> switch (m) {
            case "getUniqueId" -> uuid;
            case "getName" -> name;
            case "getPlayerProfile" -> profile;
            default -> null;
        });
    }

    @Test
    void cancelledCallerCannotStrandFlightAndRejectedSubmissionCompletes() throws Exception {
        var io = new BackgroundIoExecutor("skin-rejection", 1);
        var cache = new SkinCacheStore(io, () -> false);
        var gate = new CountDownLatch(1);
        try (io) {
            var a = cache.singleFlight("x", () -> {
                awaitGate(gate);
                return Optional.of(new ResolvedSkin("one", "s"));
            });
            var b = cache.singleFlight("x", Optional::empty);
            a.cancel(false);
            gate.countDown();
            assertTrue(b.get(5, TimeUnit.SECONDS).isPresent());
        } finally {
            gate.countDown();
        }
        assertTrue(cache.singleFlight("x", Optional::empty).isCompletedExceptionally());
        assertTrue(cache.singleFlight("y", Optional::empty).isCompletedExceptionally());
    }

    private static void awaitGate(CountDownLatch gate) {
        try {
            assertTrue(gate.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

}
