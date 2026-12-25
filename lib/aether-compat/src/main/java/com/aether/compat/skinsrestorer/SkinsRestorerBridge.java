package com.aether.compat.skinsrestorer;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.runtime.SoftPluginBinder;
import com.aether.engine.skin.ResolvedSkin;
import com.aether.engine.skin.SkinProvider;
import com.aether.engine.skin.SkinService;
import net.skinsrestorer.api.SkinsRestorer;
import net.skinsrestorer.api.SkinsRestorerProvider;
import net.skinsrestorer.api.event.SkinApplyEvent;
import net.skinsrestorer.api.exception.DataRequestException;
import net.skinsrestorer.api.exception.MineSkinException;
import net.skinsrestorer.api.property.InputDataResult;
import net.skinsrestorer.api.property.SkinProperty;
import net.skinsrestorer.api.property.SkinVariant;
import net.skinsrestorer.api.storage.PlayerStorage;
import net.skinsrestorer.api.storage.SkinStorage;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * Classloader-isolated bridge to SkinsRestorer implementing {@link SkinProvider}.
 * Degrades cleanly when the backend runs in proxy mode without local storage.
 */
@ThreadSafe
final class SkinsRestorerBridge implements SkinProvider {

    private static final Logger LOGGER = LoggerFactory.getLogger(SkinsRestorerBridge.class);

    private final Supplier<@Nullable SkinsRestorer> apiSupplier;
    private final AtomicBoolean active = new AtomicBoolean(true);

    SkinsRestorerBridge() {
        this(SkinsRestorerBridge::lookupGlobalApi);
    }

    SkinsRestorerBridge(Supplier<@Nullable SkinsRestorer> apiSupplier) {
        this.apiSupplier = Objects.requireNonNull(apiSupplier, "apiSupplier");
    }

    static Registration attach(Plugin owner, SkinService service) {
        SkinsRestorerBridge bridge = new SkinsRestorerBridge();
        Registration eventReg = bridge.subscribeApplyEvent(owner, service::notifyExternalSkinApplied);
        service.setProvider(bridge);
        return () -> {
            bridge.deactivate();
            eventReg.close();
            service.clearProvider(bridge);
        };
    }

    @Override
    public boolean isAvailable() {
        return active.get() && resolveApi() != null;
    }

    @Override
    public Optional<ResolvedSkin> resolvePlayerBlocking(UUID uuid, @Nullable String lastKnownName) {
        SkinsRestorer api = resolveApi();
        if (api == null) return Optional.empty();
        try {
            PlayerStorage storage = api.getPlayerStorage();
            Optional<SkinProperty> prop = (lastKnownName != null && !lastKnownName.isBlank())
                    ? storage.getSkinForPlayer(uuid, lastKnownName, false)
                    : storage.getSkinOfPlayer(uuid);
            return prop.flatMap(SkinsRestorerBridge::toResolvedSkin);
        } catch (DataRequestException | IllegalStateException | UnsupportedOperationException ex) {
            LOGGER.debug("SkinsRestorer player lookup degraded for {} ({})", uuid, ex.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public Optional<ResolvedSkin> resolveNamedBlocking(String name) {
        SkinsRestorer api = resolveApi();
        if (api == null) return Optional.empty();
        try {
            SkinStorage storage = api.getSkinStorage();
            Optional<InputDataResult> cached = storage.findSkinData(name);
            if (cached.isPresent()) return toResolvedSkin(cached.get().getProperty());
            Optional<InputDataResult> created = storage.findOrCreateSkinData(name);
            return created.flatMap(r -> toResolvedSkin(r.getProperty()));
        } catch (DataRequestException | MineSkinException | IllegalStateException | UnsupportedOperationException ex) {
            LOGGER.debug("SkinsRestorer named lookup degraded for '{}' ({})", name, ex.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public Optional<ResolvedSkin> resolveUrlBlocking(String url, boolean slim) {
        SkinsRestorer api = resolveApi();
        if (api == null) return Optional.empty();
        SkinVariant variant = slim ? SkinVariant.SLIM : SkinVariant.CLASSIC;
        try {
            SkinStorage storage = api.getSkinStorage();
            Optional<InputDataResult> cached = storage.findSkinData(url, variant);
            if (cached.isPresent()) return toResolvedSkin(cached.get().getProperty());
            Optional<InputDataResult> created = storage.findOrCreateSkinData(url, variant);
            return created.flatMap(r -> toResolvedSkin(r.getProperty()));
        } catch (DataRequestException | MineSkinException | IllegalStateException | UnsupportedOperationException ex) {
            LOGGER.debug("SkinsRestorer URL lookup degraded for '{}' ({})", url, ex.getMessage());
            return Optional.empty();
        }
    }

    Registration subscribeApplyEvent(Plugin hostPlugin, BiConsumer<UUID, ResolvedSkin> onApplied) {
        Objects.requireNonNull(hostPlugin, "hostPlugin");
        Objects.requireNonNull(onApplied, "onApplied");
        SkinsRestorer api = resolveApi();
        if (api == null) return () -> {};
        AtomicBoolean subscribed = new AtomicBoolean(true);
        try {
            api.getEventBus().subscribe(hostPlugin, SkinApplyEvent.class, event -> {
                if (!subscribed.get() || !active.get() || event.isCancelled()) return;
                handleApplyEvent(event, onApplied);
            });
        } catch (IllegalStateException | UnsupportedOperationException ex) {
            LOGGER.debug("SkinsRestorer event bus unavailable ({})", ex.getMessage());
            return () -> {};
        }
        return () -> subscribed.set(false);
    }

    void deactivate() {
        active.set(false);
    }

    private void handleApplyEvent(SkinApplyEvent event, BiConsumer<UUID, ResolvedSkin> onApplied) {
        Optional<ResolvedSkin> skin = toResolvedSkin(event.getProperty());
        if (skin.isEmpty()) return;
        Player player;
        try {
            player = event.getPlayer(Player.class);
        } catch (ClassCastException | IllegalArgumentException ex) {
            LOGGER.debug("Ignoring SkinsRestorer SkinApplyEvent for non-Bukkit player ({})", ex.getMessage());
            return;
        }
        if (player != null) onApplied.accept(player.getUniqueId(), skin.get());
    }

    private @Nullable SkinsRestorer resolveApi() {
        if (!active.get()) return null;
        try {
            return apiSupplier.get();
        } catch (IllegalStateException ex) {
            LOGGER.debug("SkinsRestorer API not initialized ({})", ex.getMessage());
            return null;
        }
    }

    private static @Nullable SkinsRestorer lookupGlobalApi() {
        if (!SoftPluginBinder.isEnabled(SkinsRestorerCompatModule.PLUGIN_NAME)) return null;
        return SkinsRestorerProvider.get();
    }

    private static Optional<ResolvedSkin> toResolvedSkin(@Nullable SkinProperty property) {
        if (property == null) return Optional.empty();
        String value = property.getValue();
        if (value == null || value.isBlank()) return Optional.empty();
        return Optional.of(new ResolvedSkin(value, property.getSignature()));
    }
}
