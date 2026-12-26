package com.aether.engine.ui.view.dialog;

import com.aether.engine.text.TextParams;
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
    private @Nullable Map<String, String> frozenArgs;
    private @Nullable Map<String, String> mutableArgs;
    private final Map<String, String> initialVars = new LinkedHashMap<>();
    private final Map<String, ViewDataSource> sources = new LinkedHashMap<>();
    private @Nullable ViewCatalog catalog;
    private @Nullable PlaceholderService placeholders;
    private @Nullable ItemRegistry items;
    private @Nullable AetherScheduler scheduler;
    private @Nullable ViewNavHub navHub;
    private TextParams params = TextParams.EMPTY;
    private @Nullable Predicate<String> permissionChecker;
    private @Nullable Player verifiedViewer;
    private @Nullable Predicate<Player> dialogSupported;
    private @Nullable Runnable onBack;

    private DialogView(DialogTemplate template) {
        this.template = Objects.requireNonNull(template, "template");
    }

    public static DialogView of(DialogTemplate template) { return new DialogView(template); }

    /** Use the exact template, layout and viewer authorized by the catalog. */
    public static DialogView from(ViewCatalog.OpenRequest request) {
        var view = of((DialogTemplate) request.template()).catalog(request.catalog()).menuId(request.qualifiedId())
                .permissionChecker(request.permissionChecker());
        view.frozenArgs = request.args();
        view.params = request.params();
        view.verifiedViewer = request.viewer();
        if (request.layoutId() != null && !request.layoutId().isEmpty()) view.initialLayout = request.layoutId();
        return view;
    }

    public DialogView menuId(String menuId) { this.menuId = Objects.requireNonNull(menuId, "menuId"); return this; }
    public DialogView catalog(@Nullable ViewCatalog catalog) { this.catalog = catalog; return this; }
    public DialogView initialLayout(String layoutId) {
        Objects.requireNonNull(layoutId, "layoutId");
        if (!template.hasLayout(layoutId)) {
            throw new IllegalArgumentException("Unknown layout '" + layoutId + "' for view '" + template.id() + "'");
        }
        this.initialLayout = layoutId;
        return this;
    }

    public DialogView arg(String key, String value) {
        ensureMutableArgs().put(Objects.requireNonNull(key, "key"), Objects.requireNonNull(value, "value"));
        return this;
    }

    public DialogView args(Map<String, String> values) {
        Objects.requireNonNull(values, "values");
        if (values.isEmpty()) return this;
        if (mutableArgs == null && frozenArgs == null) {
            frozenArgs = Map.copyOf(values);
        } else {
            ensureMutableArgs().putAll(values);
        }
        return this;
    }

    private Map<String, String> ensureMutableArgs() {
        if (mutableArgs == null) {
            mutableArgs = frozenArgs != null ? new LinkedHashMap<>(frozenArgs) : new LinkedHashMap<>();
            frozenArgs = null;
        }
        return mutableArgs;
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
        return openInternal(viewer, buildConfig(false), bridge, presenter);
    }

    private @Nullable DialogSession openInternal(Player viewer, Config config, ViewBridge bridge, Presenter presenter) {
        if (verifiedViewer != viewer && !template.isPermitted(viewer, config.services().permissionChecker())) return null;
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
            cat.open(viewer, fallback, null, config.args(), config.services().params(), config.services().permissionChecker());
        }
    }

    private Config buildConfig(boolean resolveHubDefaults) {
        String resolvedId = ViewServices.resolveViewId(template, menuId, catalog, "dialog");
        String layout = initialLayout != null ? initialLayout : template.defaultLayoutId();
        ViewServices svc = ViewServices.resolve(new ViewServices(
                catalog, placeholders, items, scheduler, navHub, null, permissionChecker, onBack, params
        ), resolveHubDefaults);
        Map<String, String> finalArgs = mutableArgs != null ? Map.copyOf(mutableArgs)
                : (frozenArgs != null ? frozenArgs : Map.of());
        Map<String, String> finalVars = initialVars.isEmpty() ? Map.of() : Map.copyOf(initialVars);
        Map<String, ViewDataSource> finalSources = sources.isEmpty()
                ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(sources));
        return new Config(template, resolvedId, layout, finalArgs, finalVars, finalSources, svc, dialogSupported);
    }
}
