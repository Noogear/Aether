package com.aether.sky.app;

import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.view.container.ContainerSession;
import com.aether.engine.ui.view.core.QueryFilterState;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.item.ItemFactory;
import com.aether.sky.api.SkyProblem;
import net.kyori.adventure.text.Component;
import com.aether.sky.app.permission.PermissionDraft;
import com.aether.sky.domain.TriStateBitSet.Value;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** A single open editor owns its draft. Session refreshes resolve the latest committed island. */
final class PermissionEditor {
    private final SkyRuntime sky;
    private final PermissionActions actions;
    private final Player p;
    private final UUID island;
    private final String target;
    private final PermissionDraft draft = new PermissionDraft();
    private @Nullable ContainerSession session;
    private String focus = "";

    PermissionEditor(SkyRuntime sky, PermissionActions actions, Player p, UUID island, String target) {
        this.sky = sky;
        this.actions = actions;
        this.p = p;
        this.island = island;
        this.target = target;
    }

    void open(PermissionScope scope) {
        session = sky.menus.editor(p, sky.text(p, "menus.flags", scope.title(sky, p)))
                .source("groups", ViewDataSource.sync(ctx -> groups()))
                .source("flags", ViewDataSource.sync(ctx -> entries(ctx.filter())))
                .source("tools", ViewDataSource.sync(ctx -> tools()))
                .open(p);
    }

    private @Nullable IslandData current() {
        var d = sky.repo.cached(island);
        if (d == null || !d.members.containsKey(p.getUniqueId()) || !sky.flags.allowed(d, p.getUniqueId(), "permissions")) return null;
        if (target.length() == 36 && (!d.members.containsKey(UUID.fromString(target)) || d.owner.toString().equals(target))) return null;
        return d;
    }

    private List<Entry> groups() {
        List<Entry> items = new ArrayList<>();
        for (String key : sky.flags.keys()) {
            if (!sky.flags.parent(key).isEmpty()) continue;
            if (!sky.flags.editable(target, key) && !(target.equals("rule") && key.equals("environment"))) continue;
            var icon = SkyMenus.icon(Material.BOOK, PermissionScope.label(sky, p, key), sky.text(p, "access.category"));
            items.add(Entry.of(icon, Map.of("permission.group", key)));
        }
        return items;
    }

    private List<Entry> entries(QueryFilterState filter) {
        var data = current();
        if (data == null) return List.of();
        var base = PermissionScope.of(sky.flags, data, target);
        var scope = base.with(draft.preview(base.local()));
        List<Entry> entries = new ArrayList<>();
        boolean owner = data.owner.equals(p.getUniqueId());
        for (String key : sky.flags.keys()) {
            if (!sky.flags.editable(target, key)) continue;
            if (!focus.isEmpty() && !key.equals(focus)) continue;
            String label = PermissionScope.label(sky, p, key);
            var result = scope.explain(key);
            int id = sky.flags.id(key);
            var local = scope.local().value(id);
            if (focus.isEmpty() && !matches(filter, key, label, result, local, id)) continue;
            var item = item(scope, label, result, id, local, owner, sky.flags.parent(key).isEmpty());
            entries.add(Entry.extension(item, c -> click(c, key, result, data.version)));
        }
        focus = "";
        return entries;
    }

    private boolean matches(QueryFilterState filter, String key, String label, PermissionScope.Result result, Value local, int id) {
        String group = sky.flags.parent(key);
        if (filter.hasCategory() && !filter.category().equals(group.isEmpty() ? key : group)) return false;
        if (!filter.matchesText(label) && !filter.matchesText(key)) return false;
        if ("changed".equals(filter.tag("mode"))) return local != Value.INHERIT || draft.changed(id);
        return !"conflict".equals(filter.tag("mode")) || !result.conflict().isEmpty();
    }

    private org.bukkit.inventory.ItemStack item(PermissionScope scope, String label, PermissionScope.Result result,
                                                int id, Value value, boolean owner, boolean parent) {
        String prefix = parent ? "access.group" : "access.key";
        String name = sky.text(p, prefix, label, sky.text(p, "permissions." + value.name()));
        String actual = sky.text(p, "access.effective", sky.text(p, result.allowed() ? "yes" : "no"), scope.origin(sky, p, result));
        String conflict = result.conflict();
        String hint = sky.text(p, owner ? "access.cycle" : "access.readonly");
        if (owner && !conflict.isEmpty()) hint = sky.text(p, "access.blocked", PermissionScope.label(sky, p, conflict));
        if (draft.changed(id)) name = sky.text(p, "access.draft", name);
        var material = !conflict.isEmpty() ? Material.YELLOW_DYE : result.allowed() ? Material.LIME_DYE : Material.RED_DYE;
        return ItemFactory.of(material).name(Component.text(name))
                .lore(Component.text(actual), Component.text(hint)).build();
    }

    private void click(MenuClick click, String key, PermissionScope.Result result, long version) {
        var d = current();
        if (d == null || !d.owner.equals(p.getUniqueId())) return;
        if (d.version != version || draft.stale(version)) {
            p.sendMessage(sky.text(p, "errors.stale"));
        } else if (click.action() == MenuClick.Action.RIGHT && !result.conflict().isEmpty()) {
            reveal(result.conflict());
            return;
        } else if (click.action() == MenuClick.Action.LEFT) {
            var base = PermissionScope.of(sky.flags, d, target);
            draft.cycle(base.local(), sky.flags.id(key), version);
        }
        refresh();
    }

    private void reveal(String conflict) {
        if (conflict.equals("lock")) {
            p.sendMessage(sky.commands.link(p, sky.text(p, "access.lock-hint"), "perms", ""));
            return;
        }
        p.sendMessage(sky.text(p, "access.parent-hint", PermissionScope.label(sky, p, conflict)));
        focus = conflict;
        refresh();
    }

    private List<Entry> tools() {
        var d = current();
        if (d == null || !d.owner.equals(p.getUniqueId())) return List.of();
        String label = sky.text(p, "access.save-count", draft.size());
        String hint = sky.text(p, draft.stale(d.version) ? "errors.stale" : "access.preview");
        return List.of(Entry.extension(SkyMenus.icon(Material.LIME_CONCRETE, label, hint), c -> save()),
                Entry.extension(SkyMenus.icon(Material.BARRIER, sky.text(p, "access.discard"), sky.text(p, "access.discard-hint")), c -> {
                    draft.clear();
                    refresh();
                }));
    }

    private void refresh() {
        if (session != null) session.refresh();
    }

    private void save() {
        try {
            var data = actions.owner(p, "permissions");
            if (!island.equals(data.id) || draft.stale(data.version)) throw new SkyProblem("errors.stale");
            if (draft.size() == 0) throw new SkyProblem("errors.no-changes");
            var scope = PermissionScope.of(sky.flags, data, target);
            actions.review(p, data, scope, scope.with(draft.preview(scope.local())), () -> {
                draft.clear();
                refresh();
            });
        } catch (RuntimeException ex) {
            sky.commands.failure(p, ex);
        }
    }
}
