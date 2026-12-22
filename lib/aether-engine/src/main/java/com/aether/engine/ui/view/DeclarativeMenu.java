package com.aether.engine.ui.view;

import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.ui.view.MenuDataSource.MenuItemEntry;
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
 * Fluent builder binding a compiled {@link MenuTemplate} to data sources, arguments, table
 * variables, hosted {@link MenuNavHub} navigation, {@link MenuCatalog} plugin-isolated transitions,
 * {@link MenuRefreshBus} topics, and {@link MenuExtensionRegistry} extension slots.
 */
public final class DeclarativeMenu {

    record Services(
            @Nullable MenuCatalog catalog,
            @Nullable PlaceholderService placeholders,
            @Nullable ItemRegistry items,
            @Nullable AetherScheduler scheduler,
            @Nullable MenuNavHub navHub,
            @Nullable MenuRefreshBus refreshBus,
            @Nullable Predicate<String> permissionChecker,
            @Nullable Runnable onBack
    ) {
        static Services resolve(
                @Nullable MenuCatalog catalog, @Nullable PlaceholderService placeholders,
                @Nullable ItemRegistry items, @Nullable AetherScheduler scheduler,
                @Nullable MenuNavHub navHub, @Nullable MenuRefreshBus refreshBus,
                @Nullable Predicate<String> permissionChecker, @Nullable Runnable onBack,
                boolean hubDefaults
        ) {
            return new Services(
                    catalog,
                    placeholders != null ? placeholders : (hubDefaults ? AetherServiceHub.find(PlaceholderService.class) : null),
                    items != null ? items : (hubDefaults ? AetherServiceHub.find(ItemRegistry.class) : null),
                    scheduler,
                    navHub != null ? navHub : (hubDefaults ? AetherServiceHub.find(MenuNavHub.class) : null),
                    refreshBus != null ? refreshBus : (hubDefaults ? AetherServiceHub.find(MenuRefreshBus.class) : null),
                    permissionChecker, onBack
            );
        }

        boolean isPermitted(Player viewer, ViewTemplate template) {
            String perm = template.permission();
            if (perm.isEmpty()) return true;
            return permissionChecker != null ? permissionChecker.test(perm) : viewer.hasPermission(perm);
        }

        static String resolveViewId(
                ViewTemplate template, @Nullable String explicitId, @Nullable MenuCatalog catalog, String fallback
        ) {
            if (explicitId != null && !explicitId.isBlank()) return explicitId;
            String base = template.id().isEmpty() ? fallback : template.id();
            return catalog != null ? catalog.qualify(base) : base;
        }
    }

    record Config(
            MenuTemplate template,
            String menuId,
            String initialLayout,
            Map<String, String> args,
            Map<String, String> initialVars,
            Map<String, MenuDataSource> sources,
            Set<Key> refreshTopics,
            Services services
    ) {}

    private final MenuTemplate template;
    private @Nullable String menuId;
    private @Nullable String initialLayout;
    private final Map<String, String> args = new LinkedHashMap<>();
    private final Map<String, String> initialVars = new LinkedHashMap<>();
    private final Map<String, MenuDataSource> sources = new LinkedHashMap<>();
    private final Set<Key> refreshTopics = new LinkedHashSet<>();
    private @Nullable MenuCatalog catalog;
    private @Nullable PlaceholderService placeholders;
    private @Nullable ItemRegistry items;
    private @Nullable AetherScheduler scheduler;
    private @Nullable MenuNavHub navHub;
    private @Nullable MenuRefreshBus refreshBus;
    private @Nullable Predicate<String> permissionChecker;
    private @Nullable Runnable onBack;

    private DeclarativeMenu(MenuTemplate template) {
        this.template = Objects.requireNonNull(template, "template");
    }

    public static DeclarativeMenu of(MenuTemplate template) { return new DeclarativeMenu(template); }

    public DeclarativeMenu menuId(String menuId) { this.menuId = Objects.requireNonNull(menuId, "menuId"); return this; }
    public DeclarativeMenu catalog(@Nullable MenuCatalog catalog) { this.catalog = catalog; return this; }
    public DeclarativeMenu initialLayout(String layoutId) { this.initialLayout = Objects.requireNonNull(layoutId, "layoutId"); return this; }

    public DeclarativeMenu arg(String key, String value) {
        args.put(Objects.requireNonNull(key, "key"), Objects.requireNonNull(value, "value"));
        return this;
    }

    public DeclarativeMenu args(Map<String, String> values) {
        Objects.requireNonNull(values, "values");
        args.putAll(values);
        return this;
    }

    public DeclarativeMenu var(String key, String value) {
        initialVars.put(Objects.requireNonNull(key, "key"), Objects.requireNonNull(value, "value"));
        return this;
    }

    public DeclarativeMenu vars(Map<String, String> values) {
        Objects.requireNonNull(values, "values");
        initialVars.putAll(values);
        return this;
    }

    public DeclarativeMenu source(String sourceId, MenuDataSource source) {
        sources.put(Objects.requireNonNull(sourceId, "sourceId"), Objects.requireNonNull(source, "source"));
        return this;
    }

    /** Binds {@link MenuExtensionRegistry} flow items to the reserved {@code @extensions} data source. */
    public DeclarativeMenu extensions(MenuExtensionRegistry registry, Key targetMenu) {
        return extensions(registry, targetMenu, Set.of());
    }

    /** Binds {@link MenuExtensionRegistry} flow items excluding {@code pinnedIds} to {@code @extensions}. */
    public DeclarativeMenu extensions(MenuExtensionRegistry registry, Key targetMenu, Set<Key> pinnedIds) {
        Objects.requireNonNull(registry, "registry");
        Objects.requireNonNull(targetMenu, "targetMenu");
        Set<Key> excluded = Set.copyOf(Objects.requireNonNull(pinnedIds, "pinnedIds"));
        sources.put(MenuTemplate.EXTENSION_SOURCE_ID, MenuDataSource.sync(ctx -> {
            List<MenuExtensionRegistry.ExtensionItem> flow = registry.resolveFlow(targetMenu, excluded, ctx.viewer());
            List<MenuItemEntry> entries = new ArrayList<>(flow.size());
            for (int i = 0, n = flow.size(); i < n; i++) {
                MenuExtensionRegistry.ExtensionItem item = flow.get(i);
                if (ctx.viewer() != null) {
                    entries.add(MenuItemEntry.extension(item.iconFactory().apply(ctx.viewer()), item.onClick()));
                }
            }
            return entries;
        }));
        return this;
    }

    public DeclarativeMenu placeholders(@Nullable PlaceholderService placeholders) { this.placeholders = placeholders; return this; }
    public DeclarativeMenu items(@Nullable ItemRegistry items) { this.items = items; return this; }
    public DeclarativeMenu scheduler(@Nullable AetherScheduler scheduler) { this.scheduler = scheduler; return this; }
    public DeclarativeMenu navHub(@Nullable MenuNavHub navHub) { this.navHub = navHub; return this; }
    public DeclarativeMenu refreshBus(@Nullable MenuRefreshBus refreshBus) { this.refreshBus = refreshBus; return this; }
    public DeclarativeMenu permissionChecker(@Nullable Predicate<String> checker) { this.permissionChecker = checker; return this; }
    public DeclarativeMenu onBack(@Nullable Runnable onBack) { this.onBack = onBack; return this; }

    public DeclarativeMenu refreshOn(Key... topics) {
        Objects.requireNonNull(topics, "topics");
        for (Key topic : topics) refreshTopics.add(Objects.requireNonNull(topic, "topic"));
        return this;
    }

    /** Opens a live declarative session on {@code viewer}'s entity thread, returning {@code null} if blocked. */
    @TickThreadOnly
    public @Nullable DeclarativeSession open(Player viewer) {
        Objects.requireNonNull(viewer, "viewer");
        Config config = buildConfig(true);
        return openInternal(viewer, config, new DeclarativeBridge.Live(config.services().scheduler()));
    }

    @Nullable DeclarativeSession openWithBridge(Player viewer, DeclarativeBridge bridge) {
        Objects.requireNonNull(viewer, "viewer");
        Objects.requireNonNull(bridge, "bridge");
        return openInternal(viewer, buildConfig(false), bridge);
    }

    private @Nullable DeclarativeSession openInternal(Player viewer, Config config, DeclarativeBridge bridge) {
        if (!config.services().isPermitted(viewer, config.template())) return null;
        DeclarativeSession session = new DeclarativeSession(viewer, config, bridge);
        return session.start() ? session : null;
    }

    private Config buildConfig(boolean resolveHubDefaults) {
        String resolvedId = Services.resolveViewId(template, menuId, catalog, "menu");
        String layout = (initialLayout != null && template.hasLayout(initialLayout))
                ? initialLayout : template.defaultLayoutId();
        Services svc = Services.resolve(
                catalog, placeholders, items, scheduler, navHub, refreshBus, permissionChecker, onBack, resolveHubDefaults
        );
        return new Config(template, resolvedId, layout, Map.copyOf(args), Map.copyOf(initialVars),
                Collections.unmodifiableMap(new LinkedHashMap<>(sources)), Set.copyOf(refreshTopics), svc);
    }
}
