package com.aether.engine.ui.view.dialog;

import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.engine.ui.view.internal.ViewBridge;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.ui.view.core.ViewCatalog;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.engine.ui.view.core.ViewServices;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Fluent builder binding a compiled {@link DialogTemplate} to data sources, arguments, variables,
 * hosted {@link ViewNavHub} navigation, {@link ViewCatalog} transitions, and optional
 * {@code fallback-menu} degradation.
 */
public final class DialogView {

    @FunctionalInterface
    interface Presenter {
        void show(Player viewer, DialogFrame frame);
    }

    record Config(
            DialogTemplate template,
            String menuId,
            String initialLayout,
            Map<String, String> args,
            Map<String, String> initialVars,
            Map<String, ViewDataSource> sources,
            ViewServices services,
            @Nullable Predicate<Player> dialogSupported
    ) {}

    private static final Presenter LIVE_PRESENTER = (viewer, frame) -> viewer.showDialog(DialogPaperAssembler.toPaperDialog(frame));

    private final DialogTemplate template;
    private @Nullable String menuId;
    private @Nullable String initialLayout;
    private final Map<String, String> args = new LinkedHashMap<>();
    private final Map<String, String> initialVars = new LinkedHashMap<>();
    private final Map<String, ViewDataSource> sources = new LinkedHashMap<>();
    private @Nullable ViewCatalog catalog;
    private @Nullable PlaceholderService placeholders;
    private @Nullable ItemRegistry items;
    private @Nullable AetherScheduler scheduler;
    private @Nullable ViewNavHub navHub;
    private @Nullable Predicate<String> permissionChecker;
    private @Nullable Predicate<Player> dialogSupported;
    private @Nullable Runnable onBack;

    private DialogView(DialogTemplate template) {
        this.template = Objects.requireNonNull(template, "template");
    }

    public static DialogView of(DialogTemplate template) { return new DialogView(template); }

    public DialogView menuId(String menuId) { this.menuId = Objects.requireNonNull(menuId, "menuId"); return this; }
    public DialogView catalog(@Nullable ViewCatalog catalog) { this.catalog = catalog; return this; }
    public DialogView initialLayout(String layoutId) { this.initialLayout = Objects.requireNonNull(layoutId, "layoutId"); return this; }

    public DialogView arg(String key, String value) {
        args.put(Objects.requireNonNull(key, "key"), Objects.requireNonNull(value, "value"));
        return this;
    }

    public DialogView args(Map<String, String> values) {
        args.putAll(Objects.requireNonNull(values, "values"));
        return this;
    }

    public DialogView var(String key, String value) {
        initialVars.put(Objects.requireNonNull(key, "key"), Objects.requireNonNull(value, "value"));
        return this;
    }

    public DialogView vars(Map<String, String> values) {
        initialVars.putAll(Objects.requireNonNull(values, "values"));
        return this;
    }

    public DialogView source(String sourceId, ViewDataSource source) {
        sources.put(Objects.requireNonNull(sourceId, "sourceId"), Objects.requireNonNull(source, "source"));
        return this;
    }

    public DialogView placeholders(@Nullable PlaceholderService placeholders) { this.placeholders = placeholders; return this; }
    public DialogView items(@Nullable ItemRegistry items) { this.items = items; return this; }
    public DialogView scheduler(@Nullable AetherScheduler scheduler) { this.scheduler = scheduler; return this; }
    public DialogView navHub(@Nullable ViewNavHub navHub) { this.navHub = navHub; return this; }
    public DialogView permissionChecker(@Nullable Predicate<String> checker) { this.permissionChecker = checker; return this; }
    public DialogView dialogSupported(@Nullable Predicate<Player> checker) { this.dialogSupported = checker; return this; }
    public DialogView onBack(@Nullable Runnable onBack) { this.onBack = onBack; return this; }

    @TickThreadOnly
    public @Nullable DialogSession open(Player viewer) {
        Objects.requireNonNull(viewer, "viewer");
        Config config = buildConfig(true);
        return openInternal(viewer, config, new ViewBridge.Live(config.services().scheduler()), LIVE_PRESENTER);
    }

    @Nullable DialogSession openWithBridge(Player viewer, ViewBridge bridge, Presenter presenter) {
        Objects.requireNonNull(viewer, "viewer");
        Objects.requireNonNull(bridge, "bridge");
        Objects.requireNonNull(presenter, "presenter");
        return openInternal(viewer, buildConfig(false), bridge, presenter);
    }

    private @Nullable DialogSession openInternal(Player viewer, Config config, ViewBridge bridge, Presenter presenter) {
        if (!config.services().isPermitted(viewer, config.template())) return null;
        if (config.dialogSupported() != null && !config.dialogSupported().test(viewer)) {
            openFallbackMenu(viewer, config);
            return null;
        }
        DialogSession session = new DialogSession(viewer, config, bridge, presenter);
        return session.start() ? session : null;
    }

    private static void openFallbackMenu(Player viewer, Config config) {
        String fallback = config.template().fallbackMenuId();
        ViewCatalog cat = config.services().catalog();
        if (!fallback.isEmpty() && cat != null) {
            cat.open(viewer, fallback, null, config.args(), config.services().permissionChecker());
        }
    }

    private Config buildConfig(boolean resolveHubDefaults) {
        String resolvedId = ViewServices.resolveViewId(template, menuId, catalog, "dialog");
        String layout = (initialLayout != null && template.hasLayout(initialLayout))
                ? initialLayout : template.defaultLayoutId();
        ViewServices svc = ViewServices.resolve(new ViewServices(
                catalog, placeholders, items, scheduler, navHub, null, permissionChecker, onBack
        ), resolveHubDefaults);
        return new Config(template, resolvedId, layout, Map.copyOf(args), Map.copyOf(initialVars),
                Collections.unmodifiableMap(new LinkedHashMap<>(sources)), svc, dialogSupported);
    }
}
