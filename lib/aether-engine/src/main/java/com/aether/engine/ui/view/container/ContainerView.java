package com.aether.engine.ui.view.container;

import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.engine.ui.view.internal.ViewBridge;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.ui.menu.MenuExtensionRegistry;
import com.aether.engine.ui.menu.MenuRefreshBus;
import com.aether.engine.ui.view.core.ViewCatalog;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.engine.ui.view.core.ViewServices;
import net.kyori.adventure.key.Key;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Fluent builder binding a compiled {@link ContainerTemplate} to data sources, arguments, table
 * variables, hosted {@link ViewNavHub} navigation, {@link ViewCatalog} plugin-isolated transitions,
 * {@link MenuRefreshBus} topics, and {@link MenuExtensionRegistry} extension slots.
 */
public final class ContainerView {

    record Config(
            ContainerTemplate template,
            String menuId,
            String initialLayout,
            Map<String, String> args,
            Map<String, String> initialVars,
            Map<String, ViewDataSource> sources,
            Set<Key> refreshTopics,
            ViewServices services
    ) {}

    private final ContainerTemplate template;
    private @Nullable String menuId;
    private @Nullable String initialLayout;
    private @Nullable Map<String, String> frozenArgs;
    private @Nullable Map<String, String> mutableArgs;
    private final Map<String, String> initialVars = new LinkedHashMap<>();
    private final Map<String, ViewDataSource> sources = new LinkedHashMap<>();
    private final Set<Key> refreshTopics = new LinkedHashSet<>();
    private @Nullable ViewCatalog catalog;
    private @Nullable PlaceholderService placeholders;
    private @Nullable ItemRegistry items;
    private @Nullable AetherScheduler scheduler;
    private @Nullable ViewNavHub navHub;
    private @Nullable MenuRefreshBus refreshBus;
    private @Nullable Predicate<String> permissionChecker;
    private boolean permissionVerified;
    private @Nullable Runnable onBack;

    private ContainerView(ContainerTemplate template) {
        this.template = Objects.requireNonNull(template, "template");
    }

    public static ContainerView of(ContainerTemplate template) { return new ContainerView(template); }

    public ContainerView menuId(String menuId) { this.menuId = Objects.requireNonNull(menuId, "menuId"); return this; }
    public ContainerView catalog(@Nullable ViewCatalog catalog) { this.catalog = catalog; return this; }
    public ContainerView initialLayout(String layoutId) {
        Objects.requireNonNull(layoutId, "layoutId");
        if (!template.hasLayout(layoutId)) {
            throw new IllegalArgumentException("Unknown layout '" + layoutId + "' for view '" + template.id() + "'");
        }
        this.initialLayout = layoutId;
        return this;
    }

    public ContainerView arg(String key, String value) {
        ensureMutableArgs().put(Objects.requireNonNull(key, "key"), Objects.requireNonNull(value, "value"));
        return this;
    }

    public ContainerView args(Map<String, String> values) {
        Objects.requireNonNull(values, "values");
        if (values.isEmpty()) return this;
        if (mutableArgs == null && frozenArgs == null) {
            frozenArgs = Map.copyOf(values);
        } else {
            ensureMutableArgs().putAll(values);
        }
        return this;
    }

    ContainerView frozenArgs(Map<String, String> values) {
        if (mutableArgs == null && frozenArgs == null) {
            frozenArgs = values;
        } else if (!values.isEmpty()) {
            ensureMutableArgs().putAll(values);
        }
        return this;
    }

    ContainerView initialLayoutTrusted(String layoutId) {
        this.initialLayout = layoutId;
        return this;
    }

    ContainerView markPermissionVerified() {
        this.permissionVerified = true;
        return this;
    }

    private Map<String, String> ensureMutableArgs() {
        if (mutableArgs == null) {
            mutableArgs = frozenArgs != null ? new LinkedHashMap<>(frozenArgs) : new LinkedHashMap<>();
            frozenArgs = null;
        }
        return mutableArgs;
    }

    public ContainerView var(String key, String value) {
        initialVars.put(Objects.requireNonNull(key, "key"), Objects.requireNonNull(value, "value"));
        return this;
    }

    public ContainerView vars(Map<String, String> values) {
        initialVars.putAll(Objects.requireNonNull(values, "values"));
        return this;
    }

    public ContainerView source(String sourceId, ViewDataSource source) {
        sources.put(Objects.requireNonNull(sourceId, "sourceId"), Objects.requireNonNull(source, "source"));
        return this;
    }

    public ContainerView extensions(MenuExtensionRegistry registry, Key targetMenu) {
        return extensions(registry, targetMenu, Set.of());
    }

    public ContainerView extensions(MenuExtensionRegistry registry, Key targetMenu, Set<Key> pinnedIds) {
        Objects.requireNonNull(registry, "registry");
        Objects.requireNonNull(targetMenu, "targetMenu");
        Set<Key> excluded = Set.copyOf(Objects.requireNonNull(pinnedIds, "pinnedIds"));
        sources.put(ContainerTemplate.EXTENSION_SOURCE_ID, ViewDataSource.sync(ctx -> {
            List<MenuExtensionRegistry.ExtensionItem> flow = registry.resolveFlow(targetMenu, excluded, ctx.viewer());
            List<Entry> entries = new ArrayList<>(flow.size());
            for (int i = 0, n = flow.size(); i < n; i++) {
                MenuExtensionRegistry.ExtensionItem item = flow.get(i);
                entries.add(Entry.extension(item.iconFactory().apply(ctx.viewer()), item.onClick()));
            }
            return entries;
        }));
        return this;
    }

    public ContainerView placeholders(@Nullable PlaceholderService placeholders) { this.placeholders = placeholders; return this; }
    public ContainerView items(@Nullable ItemRegistry items) { this.items = items; return this; }
    public ContainerView scheduler(@Nullable AetherScheduler scheduler) { this.scheduler = scheduler; return this; }
    public ContainerView navHub(@Nullable ViewNavHub navHub) { this.navHub = navHub; return this; }
    public ContainerView refreshBus(@Nullable MenuRefreshBus refreshBus) { this.refreshBus = refreshBus; return this; }
    public ContainerView permissionChecker(@Nullable Predicate<String> checker) { this.permissionChecker = checker; return this; }
    public ContainerView onBack(@Nullable Runnable onBack) { this.onBack = onBack; return this; }

    public ContainerView refreshOn(Key... topics) {
        Objects.requireNonNull(topics, "topics");
        for (Key topic : topics) refreshTopics.add(Objects.requireNonNull(topic, "topic"));
        return this;
    }

    @TickThreadOnly
    public @Nullable ContainerSession open(Player viewer) {
        Objects.requireNonNull(viewer, "viewer");
        Config config = buildConfig(true);
        return openInternal(viewer, config, new ViewBridge.Live(config.services().scheduler()));
    }

    @Nullable ContainerSession openWithBridge(Player viewer, ViewBridge bridge) {
        return openInternal(viewer, buildConfig(false), bridge);
    }

    private @Nullable ContainerSession openInternal(Player viewer, Config config, ViewBridge bridge) {
        if (!permissionVerified && !config.services().isPermitted(viewer, config.template())) return null;
        ContainerSession session = new ContainerSession(viewer, config, bridge);
        return session.start() ? session : null;
    }

    private Config buildConfig(boolean resolveHubDefaults) {
        String resolvedId = ViewServices.resolveViewId(template, menuId, catalog, "menu");
        String layout = initialLayout != null ? initialLayout : template.defaultLayoutId();
        ViewServices svc = ViewServices.resolve(new ViewServices(
                catalog, placeholders, items, scheduler, navHub, refreshBus, permissionChecker, onBack
        ), resolveHubDefaults);
        Map<String, String> finalArgs = mutableArgs != null ? Map.copyOf(mutableArgs)
                : (frozenArgs != null ? frozenArgs : Map.of());
        Map<String, String> finalVars = initialVars.isEmpty() ? Map.of() : Map.copyOf(initialVars);
        Map<String, ViewDataSource> finalSources = sources.isEmpty()
                ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(sources));
        Set<Key> finalTopics = refreshTopics.isEmpty() ? Set.of() : Set.copyOf(refreshTopics);
        return new Config(template, resolvedId, layout, finalArgs, finalVars, finalSources, finalTopics, svc);
    }
}
