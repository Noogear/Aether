package com.aether.sky.app;

import com.aether.engine.item.ItemFactory;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.view.container.ContainerSession;
import com.aether.engine.ui.view.core.QueryFilterState;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.PermissionActions.Scope;
import com.aether.sky.domain.TriStateBitSet;
import com.aether.sky.domain.TriStateBitSet.Value;
import io.papermc.paper.datacomponent.DataComponentTypes;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Stateful permission editor with inlined draft staging, binary rule toggling, and persistent conflict focus. */
final class PermissionEditor {

    static final class Draft {
        private final Int2ObjectOpenHashMap<Value> changes = new Int2ObjectOpenHashMap<>();

        int size() { return changes.size(); }
        boolean changed(int id) { return changes.containsKey(id); }
        void clear() { changes.clear(); }

        void cycle(TriStateBitSet baseline, int id, boolean binary) {
            Value current = changes.getOrDefault(id, baseline.value(id));
            Value next = binary
                    ? (current == Value.ALLOW ? Value.INHERIT : Value.ALLOW)
                    : switch (current) {
                        case INHERIT -> Value.ALLOW;
                        case ALLOW -> Value.DENY;
                        case DENY -> Value.INHERIT;
                    };
            if (next == baseline.value(id)) changes.remove(id);
            else changes.put(id, next);
        }

        TriStateBitSet preview(TriStateBitSet baseline) {
            TriStateBitSet result = baseline;
            for (var entry : changes.int2ObjectEntrySet()) result = result.with(entry.getIntKey(), entry.getValue());
            return result;
        }
    }

    private final SkyRuntime sky;
    private final PermissionActions actions;
    private final Player p;
    private final UUID island;
    private final String target;
    private final String stashKey;
    private final Draft draft;
    private @Nullable ContainerSession session;
    private String focus = "";
    private String returnFocus = "";

    PermissionEditor(SkyRuntime sky, PermissionActions actions, Player p, UUID island, String target) {
        this.sky = sky;
        this.actions = actions;
        this.p = p;
        this.island = island;
        this.target = target;
        stashKey = p.getUniqueId() + "|" + island + "|" + target;
        Draft stashed = actions.stash.getIfPresent(stashKey);
        draft = stashed != null ? stashed : new Draft();
    }

    void open(Scope scope) {
        if (draft.size() > 0) p.sendMessage(sky.text(p, "access.draft-restored", draft.size()));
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
            if (!sky.flags.editable(target, key) && !("rule".equals(target) && "environment".equals(key))) continue;
            var icon = SkyMenus.icon(Material.BOOK, Scope.label(sky, p, key), sky.text(p, "access.category"));
            items.add(Entry.of(icon, Map.of("permission.group", key)));
        }
        return items;
    }

    private List<Entry> entries(QueryFilterState filter) {
        var data = current();
        if (data == null) return List.of();
        Scope base = Scope.of(sky.flags, data, target);
        Scope scope = base.with(draft.preview(base.local()));
        List<Entry> entries = new ArrayList<>();
        boolean owner = data.owner.equals(p.getUniqueId());
        for (String key : sky.flags.keys()) {
            if (!sky.flags.editable(target, key)) continue;
            if (!focus.isEmpty() && !key.equals(focus)) continue;
            String label = Scope.label(sky, p, key);
            Scope.Result result = scope.explain(key);
            int id = sky.flags.id(key);
            Value local = scope.local().value(id);
            if (focus.isEmpty() && !matches(filter, key, label, result, local, id)) continue;
            var item = item(scope, label, result, id, local, owner, sky.flags.parent(key).isEmpty());
            entries.add(Entry.extension(item, c -> click(c, key, result)));
        }
        return entries;
    }

    private boolean matches(QueryFilterState filter, String key, String label, Scope.Result result, Value local, int id) {
        String group = sky.flags.parent(key);
        if (filter.hasCategory() && !filter.category().equals(group.isEmpty() ? key : group)) return false;
        if (!filter.matchesText(label) && !filter.matchesText(key)) return false;
        if ("changed".equals(filter.tag("mode"))) return local != Value.INHERIT || draft.changed(id);
        return !"conflict".equals(filter.tag("mode")) || !result.conflict().isEmpty();
    }

    private ItemStack item(Scope scope, String label, Scope.Result result, int id, Value value, boolean owner, boolean parent) {
        String prefix = parent ? "access.group" : "access.key";
        String stateText = "rule".equals(target)
                ? sky.text(p, value == Value.ALLOW ? "yes" : "no")
                : sky.text(p, "permissions." + value.name());
        String name = sky.text(p, prefix, label, stateText);
        String actual = sky.text(p, "access.effective", sky.text(p, result.allowed() ? "yes" : "no"), scope.origin(sky, p, result));
        String conflict = result.conflict();
        String hint = sky.text(p, owner ? "access.cycle" : "access.readonly");
        if (owner && !conflict.isEmpty()) hint = sky.text(p, "access.blocked", Scope.label(sky, p, conflict));
        if (draft.changed(id)) name = sky.text(p, "access.draft", name);
        var material = !conflict.isEmpty() ? Material.YELLOW_DYE : result.allowed() ? Material.LIME_DYE : Material.RED_DYE;
        return ItemFactory.of(material).name(Component.text(name))
                .lore(Component.text(actual), Component.text(hint))
                .set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, draft.changed(id)).build();
    }

    private void click(MenuClick click, String key, Scope.Result result) {
        var d = current();
        if (d == null || !d.owner.equals(p.getUniqueId())) return;
        if (click.action() == MenuClick.Action.RIGHT && !result.conflict().isEmpty()) {
            reveal(key, result.conflict());
            return;
        }
        if (click.action() == MenuClick.Action.LEFT) {
            Scope base = Scope.of(sky.flags, d, target);
            draft.cycle(base.local(), sky.flags.id(key), "rule".equals(target));
            if (draft.size() > 0) actions.stash.put(stashKey, draft);
            else actions.stash.invalidate(stashKey);
            if (focus.equals(key)) {
                focus = returnFocus;
                returnFocus = "";
            }
        }
        refresh();
    }

    private void reveal(String originKey, String conflict) {
        if ("lock".equals(conflict)) {
            p.sendMessage(sky.commands.link(p, sky.text(p, "access.lock-hint"), "perms", ""));
            return;
        }
        p.sendMessage(sky.text(p, "access.parent-hint", Scope.label(sky, p, conflict)));
        returnFocus = originKey;
        focus = conflict;
        refresh();
    }

    private List<Entry> tools() {
        var d = current();
        if (d == null || !d.owner.equals(p.getUniqueId())) return List.of();
        boolean dirty = draft.size() > 0;
        Material saveMat = dirty ? Material.LIME_CONCRETE : Material.GRAY_CONCRETE;
        String label = sky.text(p, "access.save-count", draft.size());
        String hint = sky.text(p, dirty ? "access.preview" : "errors.no-changes");
        List<Entry> list = new ArrayList<>();
        list.add(Entry.extension(SkyMenus.icon(saveMat, label, hint), c -> {
            if (dirty) save();
        }));
        if (!focus.isEmpty()) {
            list.add(Entry.extension(SkyMenus.icon(Material.COMPASS, sky.text(p, "access.category"), ""), c -> {
                focus = returnFocus;
                returnFocus = "";
                refresh();
            }));
        }
        list.add(Entry.extension(SkyMenus.icon(Material.BARRIER, sky.text(p, "access.discard"), sky.text(p, "access.discard-hint")), c -> {
            draft.clear();
            actions.stash.invalidate(stashKey);
            focus = "";
            returnFocus = "";
            refresh();
        }));
        return list;
    }

    private void refresh() {
        if (session != null) session.refresh();
    }

    private void save() {
        try {
            var data = actions.owner(p, "permissions");
            if (!island.equals(data.id)) throw new SkyProblem("errors.stale");
            if (draft.size() == 0) return;
            Scope scope = Scope.of(sky.flags, data, target);
            actions.review(p, data, scope, scope.with(draft.preview(scope.local())), () -> {
                draft.clear();
                actions.stash.invalidate(stashKey);
                refresh();
            });
        } catch (RuntimeException ex) {
            sky.commands.failure(p, ex);
        }
    }
}
