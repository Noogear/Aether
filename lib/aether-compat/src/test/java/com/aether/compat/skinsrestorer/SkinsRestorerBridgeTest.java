package com.aether.compat.skinsrestorer;

import com.aether.compat.bootstrap.CompatBootstrap;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.skin.ResolvedSkin;
import com.aether.engine.skin.SkinService;
import com.aether.engine.skin.SkinSource;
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
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link CompatBootstrap} status formatting and {@link SkinsRestorerBridge}
 * integration (including proxy-mode degradation).
 */
final class SkinsRestorerBridgeTest {

    @Test
    void compatBootstrapReportsAllSixHooksSafelyWithoutServer() {
        String summary = CompatBootstrap.formatStatusSummary();
        assertTrue(summary.contains("CraftEngine=off"));
        assertTrue(summary.contains("PlaceholderAPI=off"));
        assertTrue(summary.contains("LuckPerms=off"));
        assertTrue(summary.contains("BlueMap=off"));
        assertTrue(summary.contains("Vault=off"));
        assertTrue(summary.contains("SkinsRestorer=off"));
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
            service.setProvider(bridge);
            assertTrue(service.hasExternalProvider());

            assertEquals(Optional.of(new ResolvedSkin("sr_player_tex", "sr_player_sig")),
                    service.resolveAsync(SkinSource.player(pid, "Alice"), null).get(3, TimeUnit.SECONDS));
            assertEquals(Optional.of(new ResolvedSkin("sr_custom_tex", "sr_custom_sig")),
                    service.resolveAsync(SkinSource.external("MyCustomSkin"), null).get(3, TimeUnit.SECONDS));
            assertEquals(Optional.of(new ResolvedSkin("sr_url_tex", "sr_url_sig")),
                    service.resolveAsync(SkinSource.url("https://example.com/a.png", true), null).get(3, TimeUnit.SECONDS));

            Plugin host = proxy(Plugin.class, (m, a) -> null);
            Registration eventReg = bridge.subscribeApplyEvent(host, service::notifyExternalSkinApplied);
            assertInstanceOf(Consumer.class, capturedHandler.get());
            List<ResolvedSkin> applied = new ArrayList<>();
            service.addChangeListener((id, s) -> {
                if (pid.equals(id)) applied.add(s);
            });

            Player bukkitPlayer = proxy(Player.class, (m, a) -> "getUniqueId".equals(m) ? pid : null);
            capturedHandler.get().accept(stubApplyEvent(true, bukkitPlayer, SkinProperty.of("ignored", "sig")));
            assertTrue(applied.isEmpty());

            SkinApplyEvent liveEvent = stubApplyEvent(false, bukkitPlayer, SkinProperty.of("new_sr_val", "new_sr_sig"));
            capturedHandler.get().accept(liveEvent);
            assertEquals(List.of(new ResolvedSkin("new_sr_val", "new_sr_sig")), applied);

            eventReg.close();
            capturedHandler.get().accept(liveEvent);
            assertEquals(1, applied.size());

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
}
