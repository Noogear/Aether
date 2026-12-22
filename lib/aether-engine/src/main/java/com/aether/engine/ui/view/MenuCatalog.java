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

    /** Catalog entry binding an optional {@link ViewTemplate} (Chest or Dialog) to its {@link MenuOpener}. */
    public record Entry(@Nullable ViewTemplate template, MenuOpener opener) {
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

    public @Nullable ViewTemplate viewTemplate(@Nullable String shortId) {
        Entry entry = registry.find(shortId);
        return entry != null ? entry.template() : null;
    }

    public @Nullable MenuTemplate template(@Nullable String shortId) {
        ViewTemplate tpl = viewTemplate(shortId);
        return tpl instanceof MenuTemplate menu ? menu : null;
    }

    public @Nullable DialogTemplate dialogTemplate(@Nullable String shortId) {
        ViewTemplate tpl = viewTemplate(shortId);
        return tpl instanceof DialogTemplate dialog ? dialog : null;
    }

    public Registration register(String shortId, @Nullable ViewTemplate template, MenuOpener opener) {
        return register(shortId, template, opener, namespace, TypeRegistry.DEFAULT_PRIORITY, List.of());
    }

    public Registration register(
            String shortId, @Nullable ViewTemplate template, MenuOpener opener,
            String owner, int priority, Collection<String> aliases
    ) {
        Objects.requireNonNull(opener, "opener");
        return registry.register(shortId, new Entry(template, opener), owner, priority, aliases);
    }

    /** Registers a standalone static YAML Chest or Dialog template directly openable via {@code open: <shortId>}. */
    public Registration registerStatic(
            String shortId, ViewTemplate template, @Nullable AetherScheduler scheduler,
            @Nullable PlaceholderService placeholders, @Nullable ItemRegistry items, @Nullable MenuNavHub navHub
    ) {
        return registerStatic(shortId, template, namespace, scheduler, placeholders, items, navHub);
    }

    /** Atomically replaces all static YAML views belonging to {@code owner} and validates {@code open:} targets. */
    public List<String> syncStaticDirectory(
            String owner,
            Map<String, ? extends ViewTemplate> templates,
            @Nullable AetherScheduler scheduler,
            @Nullable PlaceholderService placeholders,
            @Nullable ItemRegistry items,
            @Nullable MenuNavHub navHub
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
            @Nullable PlaceholderService placeholders, @Nullable ItemRegistry items, @Nullable MenuNavHub navHub
    ) {
        Objects.requireNonNull(template, "template");
        return register(shortId, template, req -> openStaticTemplate(template, req, scheduler, placeholders, items, navHub),
                owner, TypeRegistry.DEFAULT_PRIORITY, List.of());
    }

    private boolean openStaticTemplate(
            ViewTemplate template, OpenRequest req, @Nullable AetherScheduler scheduler,
            @Nullable PlaceholderService placeholders, @Nullable ItemRegistry items, @Nullable MenuNavHub navHub
    ) {
        if (template instanceof MenuTemplate menu) {
            return openStaticMenu(menu, req, scheduler, placeholders, items, navHub);
        }
        return openStaticDialog((DialogTemplate) template, req, scheduler, placeholders, items, navHub);
    }

    private boolean openStaticMenu(
            MenuTemplate menu, OpenRequest req, @Nullable AetherScheduler scheduler,
            @Nullable PlaceholderService placeholders, @Nullable ItemRegistry items, @Nullable MenuNavHub navHub
    ) {
        DeclarativeMenu b = DeclarativeMenu.of(menu).catalog(this).menuId(req.qualifiedId()).args(req.args())
                .scheduler(scheduler).placeholders(placeholders).items(items).navHub(navHub);
        if (req.layoutId() != null && !req.layoutId().isEmpty()) b.initialLayout(req.layoutId());
        return b.open(req.viewer()) != null;
    }

    private boolean openStaticDialog(
            DialogTemplate dialog, OpenRequest req, @Nullable AetherScheduler scheduler,
            @Nullable PlaceholderService placeholders, @Nullable ItemRegistry items, @Nullable MenuNavHub navHub
    ) {
        DeclarativeDialog b = DeclarativeDialog.of(dialog).catalog(this).menuId(req.qualifiedId()).args(req.args())
                .scheduler(scheduler).placeholders(placeholders).items(items).navHub(navHub);
        if (req.layoutId() != null && !req.layoutId().isEmpty()) b.initialLayout(req.layoutId());
        return b.open(req.viewer()) != null;
    }

    /** Opens a view registered inside this plugin's catalog, checking template permission first. */
    public boolean open(Player viewer, String shortId, @Nullable String layoutId, Map<String, String> args) {
        return open(viewer, shortId, layoutId, args, null);
    }

    /** Opens a view registered inside this plugin's catalog with an optional custom permission checker. */
    public boolean open(
            Player viewer, String shortId, @Nullable String layoutId,
            Map<String, String> args, @Nullable Predicate<String> permissionChecker
    ) {
        Objects.requireNonNull(viewer, "viewer");
        String normId = TypeRegistry.normalizeKey(shortId);
        Entry entry = registry.find(normId);
        if (entry == null) return false;
        ViewTemplate tpl = entry.template();
        if (tpl != null) {
            String perm = tpl.permission();
            if (!perm.isEmpty()) {
                boolean allowed = permissionChecker != null ? permissionChecker.test(perm) : viewer.hasPermission(perm);
                if (!allowed) return false;
            }
        }
        String canonical = registry.primaryKeyOf(normId);
        String resolvedId = canonical != null ? canonical : normId;
        return entry.opener().open(new OpenRequest(viewer, resolvedId, qualify(resolvedId), layoutId, args, this));
    }

    /** Cross-validates all static {@code open:} actions and {@code fallback-menu} targets inside registered templates. */
    public List<String> validateOpenTargets() {
        List<String> warnings = new ArrayList<>();
        List<MenuAction.OpenMenu> opens = new ArrayList<>();
        for (String id : registry.primaryKeys()) {
            Entry entry = registry.find(id);
            if (entry != null && entry.template() != null) {
                validateTemplateTargets(id, entry.template(), opens, warnings);
            }
        }
        return List.copyOf(warnings);
    }

    private void validateTemplateTargets(
            String id, ViewTemplate tpl, List<MenuAction.OpenMenu> opens, List<String> warnings
    ) {
        if (!tpl.fallbackMenuId().isEmpty() && registry.find(tpl.fallbackMenuId()) == null) {
            warnings.add("View '" + id + "' references unknown fallback-menu '" + tpl.fallbackMenuId() + "' in catalog '" + namespace + "'");
        }
        opens.clear();
        tpl.collectOpenActions(opens);
        for (MenuAction.OpenMenu open : opens) validateOpenAction(id, open, warnings);
        validateDialogRefs(id, tpl, warnings);
    }

    private void validateDialogRefs(String id, ViewTemplate tpl, List<String> warnings) {
        List<DialogElements.DialogRef> refs = new ArrayList<>();
        tpl.collectDialogRefs(refs);
        for (DialogElements.DialogRef ref : refs) {
            if (ref.kind() == DialogElements.RefKind.DIALOG && dialogTemplate(ref.id()) == null) {
                warnings.add("Dialog '" + id + "' references unknown dialog '" + ref.id() + "' in catalog '" + namespace + "'");
            }
        }
    }

    private void validateOpenAction(String id, MenuAction.OpenMenu open, List<String> warnings) {
        if (!open.targetId().isStatic()) return;
        String target = open.targetId().raw();
        Entry found = registry.find(target);
        if (found == null) {
            warnings.add("Menu '" + id + "' opens unknown target '" + target + "' in catalog '" + namespace + "'");
        } else if (open.layoutId() != null && open.layoutId().isStatic()
                && found.template() != null && !found.template().hasLayout(open.layoutId().raw())) {
            warnings.add("Menu '" + id + "' opens unknown layout '" + open.layoutId().raw() + "' on '" + target + "'");
        }
    }
}
