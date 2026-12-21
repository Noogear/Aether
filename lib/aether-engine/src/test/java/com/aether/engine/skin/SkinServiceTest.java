package com.aether.engine.skin;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ResourceScope.Registration;
import com.destroystokyo.paper.profile.PlayerProfile;
import com.destroystokyo.paper.profile.ProfileProperty;
import com.google.common.collect.ImmutableMultimap;
import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import com.mojang.authlib.properties.PropertyMap;
import net.skinsrestorer.api.SkinsRestorer;
import net.skinsrestorer.api.event.EventBus;
import net.skinsrestorer.api.event.SkinApplyEvent;
import net.skinsrestorer.api.exception.DataRequestException;
import net.skinsrestorer.api.property.InputDataResult;
import net.skinsrestorer.api.property.SkinIdentifier;
import net.skinsrestorer.api.property.SkinProperty;
import net.skinsrestorer.api.property.SkinVariant;
import net.skinsrestorer.api.storage.PlayerStorage;
import net.skinsrestorer.api.storage.SkinStorage;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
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
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link ResolvedSkin}, {@link SkinSource#parse}, {@link SkinService} virtual-thread
 * single-flight deduplication, positive/negative caching, offline snapshots, live player refresh,
 * and zero-reflection {@link SkinsRestorerBridge} (including Velocity/BungeeCord proxy degradation).
 */
final class SkinServiceTest {

    @Test
    void skinSourceParserCoversAllDeclarativeForms() {
        UUID sampleId = UUID.fromString("123e4567-e89b-12d3-a456-426614174000");
        String longBase64 = "eyJ0ZXh0dXJlcyI6eyJTS0lOIjp7InVybCI6Imh0dHBzOi8vdGV4dHVyZXMubWluZWNyYWZ0Lm5ldC90ZXh0dXJlL2FiYyJ9fX0=";

        assertEquals(SkinSource.Mirror.INSTANCE, SkinSource.parse("mirror"));
        assertEquals(SkinSource.Mirror.INSTANCE, SkinSource.parse("MIRROR"));
        assertEquals(new SkinSource.Named("Dream", true), SkinSource.parse("sr:Dream"));
        assertEquals(new SkinSource.Url("https://example.com/skin.png", false), SkinSource.parse("url:https://example.com/skin.png"));
        assertEquals(new SkinSource.Url("https://example.com/slim.png", true), SkinSource.parse("slim-url:https://example.com/slim.png"));
        assertEquals(new SkinSource.Url("https://example.com/raw.png", false), SkinSource.parse("https://example.com/raw.png"));
        assertEquals(new SkinSource.PlayerId(sampleId, null), SkinSource.parse(sampleId.toString()));
        assertEquals(new SkinSource.PlayerId(sampleId, null), SkinSource.parse("uuid:" + sampleId));
        assertEquals(new SkinSource.Texture(longBase64, null), SkinSource.parse(longBase64));
        assertEquals(new SkinSource.Texture("abc123", null), SkinSource.parse("texture:abc123"));
        assertEquals(new SkinSource.Named("Alex", false), SkinSource.parse("Alex"));
        assertNull(SkinSource.parse("   "));

        // Verify v4 Mojang UUID vs v3 offline UUID discrimination & GameProfile extraction
        assertTrue(SkinCacheStore.isOnlineMojangUuid(UUID.randomUUID()));
        assertFalse(SkinCacheStore.isOnlineMojangUuid(UUID.nameUUIDFromBytes("OfflinePlayer:Alex".getBytes(java.nio.charset.StandardCharsets.UTF_8))));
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
    void skinServiceDeduplicatesConcurrentRequestsOnVirtualThreadsAndRespectsPositiveNegativeCache() throws Exception {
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
                try { release.await(3, TimeUnit.SECONDS); }
                catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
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

            // Negative cache prevents repeated misses for unknown names
            AtomicInteger namedMisses = new AtomicInteger();
            SkinStorage missStorage = proxy(SkinStorage.class, (m, a) -> {
                if ("findSkinData".equals(m)) namedMisses.incrementAndGet();
                return Optional.empty();
            });
            SkinsRestorer missApi = proxy(SkinsRestorer.class, (m, a) -> "getSkinStorage".equals(m) ? missStorage : null);
            service.attachSkinsRestorer(new SkinsRestorerBridge(() -> missApi));
            assertEquals(Optional.empty(), service.resolveNamedAsync("NoSuchPlayer").get(3, TimeUnit.SECONDS));
            assertEquals(Optional.empty(), service.resolveNamedAsync("NoSuchPlayer").get(3, TimeUnit.SECONDS));
            assertEquals(1, namedMisses.get());

            UUID liveId = UUID.randomUUID();
            Player player = stubPlayerWithSkin(liveId, "LivePlayer", "live_v1", "sig_1");
            assertEquals(Optional.of(new ResolvedSkin("live_v1", "sig_1")), service.resolveSync(SkinSource.mirror(), player));
            service.invalidatePlayer(liveId);
            Player updatedPlayer = stubPlayerWithSkin(liveId, "LivePlayer", "live_v2", "sig_2");
            assertEquals(Optional.of(new ResolvedSkin("live_v2", "sig_2")), service.resolveSync(SkinSource.mirror(), updatedPlayer));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void skinsRestorerBridgeResolvesPlayersNamedUrlsEventsAndDegradesSafelyInProxyMode() throws Exception {
        UUID pid = UUID.randomUUID();
        SkinProperty playerProp = SkinProperty.of("sr_player_tex", "sr_player_sig");
        SkinProperty namedProp = SkinProperty.of("sr_custom_tex", "sr_custom_sig");
        SkinProperty urlProp = SkinProperty.of("sr_url_tex", "sr_url_sig");
        AtomicReference<Consumer<SkinApplyEvent>> capturedHandler = new AtomicReference<>();

        PlayerStorage playerStorage = proxy(PlayerStorage.class, (m, a) -> switch (m) {
            case "getSkinForPlayer" -> pid.equals(a[0]) && "Alice".equals(a[1]) ? Optional.of(playerProp) : Optional.empty();
            default -> Optional.empty();
        });
        SkinStorage skinStorage = proxy(SkinStorage.class, (m, a) -> switch (m) {
            case "findSkinData" -> "MyCustomSkin".equals(a[0])
                    ? Optional.of(InputDataResult.of(SkinIdentifier.ofCustom("MyCustomSkin"), namedProp))
                    : Optional.empty();
            case "findOrCreateSkinData" -> {
                if ("https://example.com/a.png".equals(a[0]) && a.length == 2 && a[1] == SkinVariant.SLIM) {
                    yield Optional.of(InputDataResult.of(SkinIdentifier.ofURL("https://example.com/a.png", SkinVariant.SLIM), urlProp));
                }
                if ("BrokenSkin".equals(a[0])) throw new DataRequestException("simulated Mojang failure") {};
                yield Optional.empty();
            }
            default -> Optional.empty();
        });
        EventBus eventBus = proxy(EventBus.class, (m, a) -> {
            if ("subscribe".equals(m) && a[1] == SkinApplyEvent.class) capturedHandler.set((Consumer<SkinApplyEvent>) a[2]);
            return null;
        });
        SkinsRestorer api = proxy(SkinsRestorer.class, (m, a) -> switch (m) {
            case "getPlayerStorage" -> playerStorage;
            case "getSkinStorage" -> skinStorage;
            case "getEventBus" -> eventBus;
            default -> null;
        });

        try (BackgroundIoExecutor io = new BackgroundIoExecutor("sr-test", 8);
             SkinService service = new SkinService(io)) {
            SkinsRestorerBridge bridge = new SkinsRestorerBridge(() -> api);
            service.attachSkinsRestorer(bridge);
            assertTrue(service.isSkinsRestorerActive());

            assertEquals(Optional.of(new ResolvedSkin("sr_player_tex", "sr_player_sig")),
                    service.resolveAsync(SkinSource.player(pid, "Alice"), null).get(3, TimeUnit.SECONDS));
            assertEquals(Optional.of(new ResolvedSkin("sr_custom_tex", "sr_custom_sig")),
                    service.resolveAsync(SkinSource.skinsRestorer("MyCustomSkin"), null).get(3, TimeUnit.SECONDS));
            assertEquals(Optional.of(new ResolvedSkin("sr_url_tex", "sr_url_sig")),
                    service.resolveAsync(SkinSource.url("https://example.com/a.png", true), null).get(3, TimeUnit.SECONDS));

            Plugin host = proxy(Plugin.class, (m, a) -> null);
            Registration eventReg = bridge.subscribeApplyEvent(host, service::handleExternalSkinApplied);
            assertInstanceOf(Consumer.class, capturedHandler.get());
            List<ResolvedSkin> applied = new ArrayList<>();
            service.addChangeListener((id, s) -> { if (pid.equals(id)) applied.add(s); });

            Player bukkitPlayer = stubPlayerWithSkin(pid, "Alice", "old", "oldSig");
            capturedHandler.get().accept(stubApplyEvent(true, bukkitPlayer, SkinProperty.of("ignored", "sig")));
            assertTrue(applied.isEmpty());

            SkinApplyEvent liveEvent = stubApplyEvent(false, bukkitPlayer, SkinProperty.of("new_sr_val", "new_sr_sig"));
            capturedHandler.get().accept(liveEvent);
            assertEquals(List.of(new ResolvedSkin("new_sr_val", "new_sr_sig")), applied);

            eventReg.close();
            capturedHandler.get().accept(liveEvent);
            assertEquals(1, applied.size());

            // Seeded snapshot survives Proxy mode where PlayerStorage throws IllegalStateException
            UUID proxyOfflineId = UUID.randomUUID();
            ResolvedSkin seeded = new ResolvedSkin("seeded_proxy_tex", "seeded_proxy_sig");
            service.seedPlayerSnapshot(proxyOfflineId, "ProxyUser", seeded);
            assertEquals(Optional.of(seeded), service.resolveSync(SkinSource.player(proxyOfflineId, "ProxyUser"), null));

            SkinsRestorer proxyApi = proxy(SkinsRestorer.class, (m, a) -> switch (m) {
                case "getPlayerStorage" -> throw new IllegalStateException("Proxy mode");
                case "getSkinStorage" -> skinStorage;
                default -> null;
            });
            SkinsRestorerBridge proxyBridge = new SkinsRestorerBridge(() -> proxyApi);
            assertEquals(Optional.empty(), proxyBridge.resolvePlayerBlocking(UUID.randomUUID(), "Nobody"));
            assertEquals(Optional.empty(), proxyBridge.resolveNamedBlocking("BrokenSkin"));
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

    private static SkinApplyEvent stubApplyEvent(boolean cancelled, Player player, SkinProperty prop) {
        return proxy(SkinApplyEvent.class, (m, a) -> switch (m) {
            case "isCancelled" -> cancelled;
            case "getProperty" -> prop;
            case "getPlayer" -> player;
            default -> null;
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
}
