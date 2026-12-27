package com.aether.engine.ui.view.core;

import com.aether.engine.text.TextParams;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.ui.menu.MenuRefreshBus;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.function.Predicate;

/**
 * Shared service bundle bound to live declarative view sessions (container, dialog, or custom
 * view types) with lazy {@link AetherServiceHub} default resolution and permission checks.
 */
public record ViewServices(
        @Nullable ViewCatalog catalog,
        @Nullable PlaceholderService placeholders,
        @Nullable ItemRegistry items,
        @Nullable AetherScheduler scheduler,
        @Nullable ViewNavHub navHub,
        @Nullable MenuRefreshBus refreshBus,
        @Nullable Predicate<String> permissionChecker,
        @Nullable Runnable onBack,
        TextParams params
) {
    /** Engine-owned destination for messages emitted by declarative view actions. */
    @FunctionalInterface
    public interface ActionBarOutput {
        void send(Player viewer, Component message);
    }

    /** Resolves optional hub-backed defaults when {@code hubDefaults} is {@code true}. */
    public static ViewServices resolve(ViewServices raw, boolean hubDefaults) {
        if (!hubDefaults) return raw;
        return new ViewServices(
                raw.catalog(),
                raw.placeholders() != null ? raw.placeholders() : AetherServiceHub.find(PlaceholderService.class),
                raw.items() != null ? raw.items() : AetherServiceHub.find(ItemRegistry.class),
                raw.scheduler() != null ? raw.scheduler() : AetherServiceHub.find(AetherScheduler.class),
                raw.navHub() != null ? raw.navHub() : AetherServiceHub.find(ViewNavHub.class),
                raw.refreshBus() != null ? raw.refreshBus() : AetherServiceHub.find(MenuRefreshBus.class),
                raw.permissionChecker(),
                raw.onBack(),
                raw.params()
        );
    }

    public static String resolveViewId(
            ViewTemplate template, @Nullable String explicitId, @Nullable ViewCatalog catalog, String fallback
    ) {
        if (explicitId != null && !explicitId.isBlank()) return explicitId;
        String base = template.id().isEmpty() ? fallback : template.id();
        return catalog != null ? catalog.qualify(base) : base;
    }
}
