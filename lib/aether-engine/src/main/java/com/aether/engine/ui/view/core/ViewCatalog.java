package com.aether.engine.ui.view.core;

import org.slf4j.LoggerFactory;
import org.slf4j.Logger;
import com.aether.engine.text.TextParams;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.registry.AetherRegistry;
import com.aether.core.registry.AssetKey;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.text.PlaceholderService;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Plugin-scoped private view directory backed by {@link AetherRegistry}. Enforces strict plugin
 * isolation for {@code open:} actions while hosting any {@link ViewTemplate} implementation
 * polymorphically with short IDs, aliases, priority overrides, and cross-view target validation.
 */
@ThreadSafe
public final class ViewCatalog {
    private static final Logger LOGGER = LoggerFactory.getLogger(ViewCatalog.class);

    /** Parameters delivered to a registered {@link ViewOpener} on {@code open:} or command entry. */
    public record OpenRequest(
            Player viewer,
            String shortId,
            String qualifiedId,
            @Nullable String layoutId,
            Map<String, String> args,
            ViewCatalog catalog,
            @Nullable Predicate<String> permissionChecker,
            @Nullable ViewTemplate template,
            TextParams params
    ) {
        public OpenRequest {
            Objects.requireNonNull(viewer, "viewer");
            Objects.requireNonNull(shortId, "shortId");
            Objects.requireNonNull(qualifiedId, "qualifiedId");
            args = Map.copyOf(Objects.requireNonNull(args, "args"));
            Objects.requireNonNull(catalog, "catalog");
        }

        /** Adds render-only values without changing navigation arguments or the permission checker. */
        public OpenRequest withParams(TextParams values) {
            return new OpenRequest(viewer, shortId, qualifiedId, layoutId, args, catalog, permissionChecker, template,
                    TextParams.layered(values, params));
        }
    }

    /** Callback opening a container menu, Paper Dialog, or custom view for {@link OpenRequest}. */
    @FunctionalInterface
    public interface ViewOpener {
        boolean open(OpenRequest request);
    }

    /** Catalog entry binding an optional {@link ViewTemplate} to its {@link ViewOpener}. */
    private record Entry(Function<@Nullable Player, @Nullable ViewTemplate> template, ViewOpener opener) {}

    private final String namespace;
    private final AetherRegistry<Entry> registry = AetherRegistry.create("view_catalog");

    public ViewCatalog(String namespace) {
        String norm = Objects.requireNonNull(namespace, "namespace").strip().toLowerCase(Locale.ROOT);
        if (norm.isEmpty()) throw new IllegalArgumentException("ViewCatalog namespace cannot be blank");
        this.namespace = norm;
    }

    public String namespace() { return namespace; }
    public String qualify(String shortId) { return namespace + ":" + AssetKey.parse(shortId).shortKey(); }
    public long epoch() { return registry.epoch(); }
    public Set<String> registeredIds() { return registry.primaryKeyPaths(); }
    public boolean contains(String shortId) { return registry.contains(Objects.requireNonNull(shortId, "shortId")); }
    public int unregisterOwner(String owner) { return registry.unregisterOwner(Objects.requireNonNull(owner, "owner")); }
    public void clear() { registry.clear(); }

    public @Nullable ViewTemplate viewTemplate(String shortId, @Nullable Player viewer) {
        Entry entry = registry.find(Objects.requireNonNull(shortId, "shortId"));
        return entry != null ? entry.template().apply(viewer) : null;
    }

    public <T extends ViewTemplate> @Nullable T templateAs(String shortId, @Nullable Player viewer, Class<T> type) {
        ViewTemplate tpl = viewTemplate(shortId, viewer);
        return Objects.requireNonNull(type, "type").isInstance(tpl) ? type.cast(tpl) : null;
    }

    public Registration register(String shortId, @Nullable ViewTemplate template, ViewOpener opener) {
        return register(shortId, ignored -> template, opener, namespace, AetherRegistry.DEFAULT_PRIORITY, List.of());
    }

    public Registration register(
            String shortId, Function<@Nullable Player, @Nullable ViewTemplate> template, ViewOpener opener,
            String owner, int priority, Collection<String> aliases
    ) {
        Objects.requireNonNull(opener, "opener");
        return registry.register(shortId, new Entry(Objects.requireNonNull(template, "template"), opener), owner, priority, aliases);
    }

    /** Registers a standalone static YAML {@link ViewTemplate} directly openable via {@code open: <shortId>}. */
    public Registration registerStatic(
            String shortId, ViewTemplate template, @Nullable AetherScheduler scheduler,
            @Nullable PlaceholderService placeholders, @Nullable ItemRegistry items, @Nullable ViewNavHub navHub
    ) {
        Objects.requireNonNull(template, "template");
        return registerStatic(shortId, template, namespace, scheduler, placeholders, items, navHub);
    }

    /** Atomically replaces all static YAML views belonging to {@code owner} and validates {@code open:} targets. */
    public List<String> syncStaticDirectory(
            String owner,
            Map<String, ? extends ViewTemplate> templates,
            @Nullable AetherScheduler scheduler,
            @Nullable PlaceholderService placeholders,
            @Nullable ItemRegistry items,
            @Nullable ViewNavHub navHub
    ) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(templates, "templates");
        unregisterOwner(owner);
        for (var entry : templates.entrySet()) {
            ViewTemplate tpl = entry.getValue();
            String id = tpl.id().isEmpty() ? entry.getKey() : tpl.id();
            registerStatic(id, tpl, owner, scheduler, placeholders, items, navHub);
        }
        return validateOpenTargets();
    }

    private Registration registerStatic(
            String shortId, ViewTemplate template, String owner, @Nullable AetherScheduler scheduler,
            @Nullable PlaceholderService placeholders, @Nullable ItemRegistry items, @Nullable ViewNavHub navHub
    ) {
        return register(shortId, ignored -> template,
                req -> template.openStatic(req, scheduler, placeholders, items, navHub),
                owner, AetherRegistry.DEFAULT_PRIORITY, List.of());
    }

    /** Opens a view registered inside this plugin's catalog, checking template permission first. */
    public boolean open(Player viewer, String shortId, @Nullable String layoutId, Map<String, String> args) {
        return open(viewer, shortId, layoutId, args, TextParams.EMPTY, null);
    }

    /** Opens a view registered inside this plugin's catalog with an optional custom permission checker. */
    public boolean open(
            Player viewer, String shortId, @Nullable String layoutId,
            Map<String, String> args, TextParams params, @Nullable Predicate<String> permissionChecker
    ) {
        Objects.requireNonNull(viewer, "viewer");
        String normId = AssetKey.parse(shortId).shortKey();
        Entry entry = registry.find(normId);
        if (entry == null) return false;
        ViewTemplate tpl = entry.template().apply(viewer);
        if (tpl != null) {
            if (!tpl.isPermitted(viewer, permissionChecker)) return false;
            if (layoutId != null && !layoutId.isEmpty() && !tpl.hasLayout(layoutId)) {
                LOGGER.warn("Ignoring open for view '{}': unknown layout '{}'", qualify(normId), layoutId);
                return false;
            }
        }
        String canonical = registry.primaryKeyOf(normId);
        String resolvedId = canonical != null ? canonical : normId;
        return entry.opener().open(
                new OpenRequest(viewer, resolvedId, qualify(resolvedId), layoutId, args, this, permissionChecker, tpl, params)
        );
    }

    /** Cross-validates all static {@code open:} actions, {@code fallback-menu} targets, and template refs. */
    public List<String> validateOpenTargets() {
        List<String> warnings = new ArrayList<>();
        List<UiAction.OpenView> opens = new ArrayList<>();
        for (String id : registry.primaryKeyPaths()) {
            ViewTemplate template = viewTemplate(id, null);
            if (template != null) validateTemplateTargets(id, template, opens, warnings);
        }
        return List.copyOf(warnings);
    }

    private void validateTemplateTargets(
            String id, ViewTemplate tpl, List<UiAction.OpenView> opens, List<String> warnings
    ) {
        if (!tpl.fallbackMenuId().isEmpty() && registry.find(tpl.fallbackMenuId()) == null) {
            warnings.add("View '" + id + "' references unknown fallback-menu '" + tpl.fallbackMenuId() + "' in catalog '" + namespace + "'");
        }
        opens.clear();
        tpl.collectOpenActions(opens);
        for (UiAction.OpenView open : opens) validateOpenAction(id, open, warnings);
        tpl.validateCatalogRefs(id, this, warnings);
    }

    private void validateOpenAction(String id, UiAction.OpenView open, List<String> warnings) {
        if (!open.targetId().isStatic()) return;
        String target = open.targetId().raw();
        Entry found = registry.find(target);
        ViewTemplate template = found == null ? null : found.template().apply(null);
        if (found == null) {
            warnings.add("View '" + id + "' opens unknown target '" + target + "' in catalog '" + namespace + "'");
        } else if (open.layoutId() != null && open.layoutId().isStatic()
                && template != null && !template.hasLayout(open.layoutId().raw())) {
            warnings.add("View '" + id + "' opens unknown layout '" + open.layoutId().raw() + "' on '" + target + "'");
        }
    }
}
