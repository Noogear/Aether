package com.aether.engine.ui.view;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.registry.TypeRegistry;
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
import java.util.function.Predicate;

/**
 * Plugin-scoped private menu directory backed by {@link TypeRegistry}. Enforces strict plugin
 * isolation for {@code open:} actions while supporting short IDs, aliases, priority overrides,
 * owner-scoped cleanup, and static YAML sub-menus.
 */
@ThreadSafe
public final class MenuCatalog {

    /** Parameters delivered to a registered {@link MenuOpener} on {@code open:} or command entry. */
    public record OpenRequest(
            Player viewer,
            String shortId,
            String qualifiedId,
            @Nullable String layoutId,
            Map<String, String> args,
            MenuCatalog catalog
    ) {
        public OpenRequest {
            Objects.requireNonNull(viewer, "viewer");
            Objects.requireNonNull(shortId, "shortId");
            Objects.requireNonNull(qualifiedId, "qualifiedId");
            args = args == null || args.isEmpty() ? Map.of() : Map.copyOf(args);
            Objects.requireNonNull(catalog, "catalog");
        }
    }

    /** Callback opening a Chest menu, Paper Dialog, or custom view for {@link OpenRequest}. */
    @FunctionalInterface
    public interface MenuOpener {
        boolean open(OpenRequest request);
    }

    /** Catalog entry binding an optional {@link MenuTemplate} to its {@link MenuOpener}. */
    public record Entry(@Nullable MenuTemplate template, MenuOpener opener) {
        public Entry { Objects.requireNonNull(opener, "opener"); }
    }

    private final String namespace;
    private final TypeRegistry<Entry> registry = new TypeRegistry<>();

    public MenuCatalog(String namespace) {
        String norm = Objects.requireNonNull(namespace, "namespace").strip().toLowerCase(Locale.ROOT);
        if (norm.isEmpty()) throw new IllegalArgumentException("MenuCatalog namespace cannot be blank");
        this.namespace = norm;
    }

    public String namespace() { return namespace; }
    public String qualify(String shortId) { return namespace + ":" + TypeRegistry.normalizeKey(shortId); }
    public long epoch() { return registry.epoch(); }
    public Set<String> registeredIds() { return registry.primaryKeys(); }
    public boolean contains(@Nullable String shortId) { return registry.contains(shortId); }
    public int unregisterOwner(@Nullable String owner) { return registry.unregisterOwner(owner); }
    public void clear() { registry.clear(); }

    public @Nullable MenuTemplate template(@Nullable String shortId) {
        Entry entry = registry.find(shortId);
        return entry != null ? entry.template() : null;
    }

    public Registration register(String shortId, @Nullable MenuTemplate template, MenuOpener opener) {
        return register(shortId, template, opener, namespace, TypeRegistry.DEFAULT_PRIORITY, List.of());
    }

    public Registration register(
            String shortId, @Nullable MenuTemplate template, MenuOpener opener,
            String owner, int priority, Collection<String> aliases
    ) {
        Objects.requireNonNull(opener, "opener");
        return registry.register(shortId, new Entry(template, opener), owner, priority, aliases);
    }

    /** Registers a standalone static YAML template directly openable via {@code open: <shortId>}. */
    public Registration registerStatic(
            String shortId, MenuTemplate template, @Nullable AetherScheduler scheduler,
            @Nullable PlaceholderService placeholders, @Nullable ItemRegistry items, @Nullable MenuNavHub navHub
    ) {
        return registerStatic(shortId, template, namespace, scheduler, placeholders, items, navHub);
    }

    /** Atomically replaces all static YAML templates belonging to {@code owner} and validates {@code open:} targets. */
    public List<String> syncStaticDirectory(
            String owner,
            Map<String, MenuTemplate> templates,
            @Nullable AetherScheduler scheduler,
            @Nullable PlaceholderService placeholders,
            @Nullable ItemRegistry items,
            @Nullable MenuNavHub navHub
    ) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(templates, "templates");
        unregisterOwner(owner);
        for (var entry : templates.entrySet()) {
            MenuTemplate tpl = entry.getValue();
            String id = tpl.id().isEmpty() ? entry.getKey() : tpl.id();
            registerStatic(id, tpl, owner, scheduler, placeholders, items, navHub);
        }
        return validateOpenTargets();
    }

    private Registration registerStatic(
            String shortId, MenuTemplate template, String owner, @Nullable AetherScheduler scheduler,
            @Nullable PlaceholderService placeholders, @Nullable ItemRegistry items, @Nullable MenuNavHub navHub
    ) {
        Objects.requireNonNull(template, "template");
        return register(shortId, template, req -> {
            DeclarativeMenu builder = DeclarativeMenu.of(template)
                    .catalog(this)
                    .menuId(req.qualifiedId())
                    .args(req.args());
            if (req.layoutId() != null && !req.layoutId().isEmpty()) builder.initialLayout(req.layoutId());
            if (scheduler != null) builder.scheduler(scheduler);
            if (placeholders != null) builder.placeholders(placeholders);
            if (items != null) builder.items(items);
            if (navHub != null) builder.navHub(navHub);
            return builder.open(req.viewer()) != null;
        }, owner, TypeRegistry.DEFAULT_PRIORITY, List.of());
    }

    /** Opens a menu registered inside this plugin's catalog, checking template permission first. */
    public boolean open(Player viewer, String shortId, @Nullable String layoutId, Map<String, String> args) {
        return open(viewer, shortId, layoutId, args, null);
    }

    /** Opens a menu registered inside this plugin's catalog with an optional custom permission checker. */
    public boolean open(
            Player viewer, String shortId, @Nullable String layoutId,
            Map<String, String> args, @Nullable Predicate<String> permissionChecker
    ) {
        Objects.requireNonNull(viewer, "viewer");
        String normId = TypeRegistry.normalizeKey(shortId);
        Entry entry = registry.find(normId);
        if (entry == null) return false;
        MenuTemplate tpl = entry.template();
        if (tpl != null) {
            String perm = tpl.options().permission();
            if (!perm.isEmpty()) {
                boolean allowed = permissionChecker != null ? permissionChecker.test(perm) : viewer.hasPermission(perm);
                if (!allowed) return false;
            }
        }
        String canonical = registry.primaryKeyOf(normId);
        String resolvedId = canonical != null ? canonical : normId;
        return entry.opener().open(new OpenRequest(viewer, resolvedId, qualify(resolvedId), layoutId, args, this));
    }

    /** Cross-validates all static {@code open:} actions inside registered templates against this catalog. */
    public List<String> validateOpenTargets() {
        List<String> warnings = new ArrayList<>();
        for (String id : registry.primaryKeys()) {
            Entry entry = registry.find(id);
            if (entry == null || entry.template() == null) continue;
            validateTemplateOpens(id, entry.template(), warnings);
        }
        return List.copyOf(warnings);
    }

    private void validateTemplateOpens(String sourceMenuId, MenuTemplate template, List<String> warnings) {
        checkActionList(sourceMenuId, template.events().open(), warnings);
        checkActionList(sourceMenuId, template.events().close(), warnings);
        for (MenuTemplate.SlotRule rule : collectRules(template)) {
            checkActionList(sourceMenuId, rule.fallbackActions().flattenAllActions(), warnings);
            for (MenuTemplate.IconBranch b : rule.branches()) {
                checkActionList(sourceMenuId, b.actions().flattenAllActions(), warnings);
            }
        }
    }

    private static List<MenuTemplate.SlotRule> collectRules(MenuTemplate template) {
        List<MenuTemplate.SlotRule> out = new ArrayList<>();
        for (var layout : template.layouts().values()) {
            for (char sym : layout.symbols()) {
                MenuTemplate.SlotRule rule = template.slotRule(sym);
                if (rule != null && !out.contains(rule)) out.add(rule);
            }
        }
        return out;
    }

    private void checkActionList(String sourceMenuId, List<MenuAction> actions, List<String> warnings) {
        for (int i = 0, n = actions.size(); i < n; i++) {
            MenuAction act = actions.get(i);
            if (act instanceof MenuAction.OpenMenu open && open.targetId().isStatic()) {
                String target = open.targetId().raw();
                Entry found = registry.find(target);
                if (found == null) {
                    warnings.add("Menu '" + sourceMenuId + "' opens unknown target '" + target + "' in catalog '" + namespace + "'");
                } else if (open.layoutId() != null && open.layoutId().isStatic() && found.template() != null
                        && found.template().layout(open.layoutId().raw()) == null) {
                    warnings.add("Menu '" + sourceMenuId + "' opens unknown layout '" + open.layoutId().raw() + "' on '" + target + "'");
                }
            } else if (act instanceof MenuAction.Branch b) {
                checkActionList(sourceMenuId, b.actions(), warnings);
                checkActionList(sourceMenuId, b.deny(), warnings);
            }
        }
    }
}
