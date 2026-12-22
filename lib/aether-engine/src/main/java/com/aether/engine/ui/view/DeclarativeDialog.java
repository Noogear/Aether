package com.aether.engine.ui.view;

import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.ui.view.DeclarativeMenu.Services;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Fluent builder binding a compiled {@link DialogTemplate} to data sources, arguments, table
 * variables, hosted {@link MenuNavHub} navigation, {@link MenuCatalog} transitions, and optional
 * {@code fallback-menu} Chest degradation.
 */
public final class DeclarativeDialog {

    record Config(
            DialogTemplate template,
            String menuId,
            String initialLayout,
            Map<String, String> args,
            Map<String, String> initialVars,
            Map<String, MenuDataSource> sources,
            DeclarativeMenu.Services services,
            @Nullable Predicate<Player> dialogSupported
    ) {}

    private final DialogTemplate template;
    private @Nullable String menuId;
    private @Nullable String initialLayout;
    private final Map<String, String> args = new LinkedHashMap<>();
    private final Map<String, String> initialVars = new LinkedHashMap<>();
    private final Map<String, MenuDataSource> sources = new LinkedHashMap<>();
    private @Nullable MenuCatalog catalog;
    private @Nullable PlaceholderService placeholders;
    private @Nullable ItemRegistry items;
    private @Nullable AetherScheduler scheduler;
    private @Nullable MenuNavHub navHub;
    private @Nullable Predicate<String> permissionChecker;
    private @Nullable Predicate<Player> dialogSupported;
    private @Nullable Runnable onBack;

    private DeclarativeDialog(DialogTemplate template) {
        this.template = Objects.requireNonNull(template, "template");
    }

    public static DeclarativeDialog of(DialogTemplate template) { return new DeclarativeDialog(template); }

    public DeclarativeDialog menuId(String menuId) { this.menuId = Objects.requireNonNull(menuId, "menuId"); return this; }
    public DeclarativeDialog catalog(@Nullable MenuCatalog catalog) { this.catalog = catalog; return this; }
    public DeclarativeDialog initialLayout(String layoutId) { this.initialLayout = Objects.requireNonNull(layoutId, "layoutId"); return this; }

    public DeclarativeDialog arg(String key, String value) {
        args.put(Objects.requireNonNull(key, "key"), Objects.requireNonNull(value, "value"));
        return this;
    }

    public DeclarativeDialog args(Map<String, String> values) {
        args.putAll(Objects.requireNonNull(values, "values"));
        return this;
    }

    public DeclarativeDialog var(String key, String value) {
        initialVars.put(Objects.requireNonNull(key, "key"), Objects.requireNonNull(value, "value"));
        return this;
    }

    public DeclarativeDialog vars(Map<String, String> values) {
        initialVars.putAll(Objects.requireNonNull(values, "values"));
        return this;
    }

    public DeclarativeDialog source(String sourceId, MenuDataSource source) {
        sources.put(Objects.requireNonNull(sourceId, "sourceId"), Objects.requireNonNull(source, "source"));
        return this;
    }

    public DeclarativeDialog placeholders(@Nullable PlaceholderService placeholders) { this.placeholders = placeholders; return this; }
    public DeclarativeDialog items(@Nullable ItemRegistry items) { this.items = items; return this; }
    public DeclarativeDialog scheduler(@Nullable AetherScheduler scheduler) { this.scheduler = scheduler; return this; }
    public DeclarativeDialog navHub(@Nullable MenuNavHub navHub) { this.navHub = navHub; return this; }
    public DeclarativeDialog permissionChecker(@Nullable Predicate<String> checker) { this.permissionChecker = checker; return this; }
    public DeclarativeDialog dialogSupported(@Nullable Predicate<Player> checker) { this.dialogSupported = checker; return this; }
    public DeclarativeDialog onBack(@Nullable Runnable onBack) { this.onBack = onBack; return this; }

    /** Opens a live declarative dialog session on {@code viewer}'s entity thread, or falls back when unsupported. */
    @TickThreadOnly
    public @Nullable DeclarativeDialogSession open(Player viewer) {
        Objects.requireNonNull(viewer, "viewer");
        Config config = buildConfig(true);
        return openInternal(viewer, config, new DeclarativeBridge.Live(config.services().scheduler()));
    }

    @Nullable DeclarativeDialogSession openWithBridge(Player viewer, DeclarativeBridge bridge) {
        Objects.requireNonNull(viewer, "viewer");
        Objects.requireNonNull(bridge, "bridge");
        return openInternal(viewer, buildConfig(false), bridge);
    }

    private @Nullable DeclarativeDialogSession openInternal(Player viewer, Config config, DeclarativeBridge bridge) {
        if (!config.services().isPermitted(viewer, config.template())) return null;
        if (config.dialogSupported() != null && !config.dialogSupported().test(viewer)) {
            openFallbackMenu(viewer, config);
            return null;
        }
        DeclarativeDialogSession session = new DeclarativeDialogSession(viewer, config, bridge);
        return session.start() ? session : null;
    }

    private static void openFallbackMenu(Player viewer, Config config) {
        String fallback = config.template().fallbackMenuId();
        MenuCatalog cat = config.services().catalog();
        if (!fallback.isEmpty() && cat != null) {
            cat.open(viewer, fallback, null, config.args(), config.services().permissionChecker());
        }
    }

    private Config buildConfig(boolean resolveHubDefaults) {
        String resolvedId = Services.resolveViewId(template, menuId, catalog, "dialog");
        String layout = (initialLayout != null && template.hasLayout(initialLayout))
                ? initialLayout : template.defaultLayoutId();
        Services svc = Services.resolve(
                catalog, placeholders, items, scheduler, navHub, null, permissionChecker, onBack, resolveHubDefaults
        );
        return new Config(template, resolvedId, layout, Map.copyOf(args), Map.copyOf(initialVars),
                Collections.unmodifiableMap(new LinkedHashMap<>(sources)), svc, dialogSupported);
    }
}
