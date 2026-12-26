package com.aether.sky.app;

import com.aether.engine.item.ItemFactory;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.view.container.ContainerSession;
import com.aether.engine.ui.view.core.QueryFilterState;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.PermissionActions.EditContext;
import com.aether.sky.app.policy.PermissionPolicyConfig.FlagDomain;
import com.aether.sky.app.policy.PermissionPolicyConfig.TargetScope;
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

/** Stateful world-scoped permission editor with draft staging, exposure locks, and conflict focus. */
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

        PermissionScope applyTo(IslandPermissions flags, PermissionScope base) {
            TriStateBitSet wLocal = base.localFor(FlagDomain.WORLD);
            TriStateBitSet iLocal = base.localFor(FlagDomain.ISLAND);
            for (var entry : changes.int2ObjectEntrySet()) {
                int id = entry.getIntKey();
                Value value = entry.getValue();
                if (flags.flagById(id).domain() == FlagDomain.ISLAND) iLocal = iLocal.with(id, value);
                else wLocal = wLocal.with(id, value);
            }
            return base.withLocal(wLocal, iLocal);
        }
    }

    private final SkyRuntime sky;
    private final PermissionActions actions;
    private final Player p;
    private final UUID island;
    private final String worldKey;
    private final String target;
    private final TargetScope kind;
    private final String stashKey;
    private final Draft draft;
    private @Nullable ContainerSession session;
    private String focus = "";
    private String returnFocus = "";

    PermissionEditor(
            SkyRuntime sky, PermissionActions actions, Player p, UUID island,
            String worldKey, String target, TargetScope kind
    ) {
        this.sky = sky;
        this.actions = actions;
        this.p = p;
        this.island = island;
        this.worldKey = worldKey;
        this.target = target;
        this.kind = kind;
        stashKey = p.getUniqueId() + "|" + island + "|" + worldKey + "|" + target;
        Draft stashed = actions.stash.getIfPresent(stashKey);
        draft = stashed != null ? stashed : new Draft();
    }

    void open(PermissionScope scope, String islandName, String worldLabel) {
        if (draft.size() > 0) p.sendMessage(sky.message(p, "access.draft-restored", draft.size()));
        String title = sky.text(p, "menus.flags-world", scope.title(sky, p), islandName, worldLabel);
        session = sky.menus.editor(p, title)
                .source("groups", ViewDataSource.sync(ctx -> groups()))
                .source("flags", ViewDataSource.sync(ctx -> entries(ctx.filter())))
                .source("tools", ViewDataSource.sync(ctx -> tools()))
                .open(p);
    }

    private @Nullable IslandData current() {
        var d = sky.repo.cached(island);
        if (d == null || !d.members.containsKey(p.getUniqueId()) || !sky.flags.allowed(d, worldKey, p.getUniqueId(), "permissions")) {
            return null;
        }
        if (!worldKey.equals(sky.skyWorlds.canonicalKey(p.getWorld()))) return null;
        Island standing = sky.at(p.getLocation());
        if (standing == null || !standing.id().equals(island)) return null;
        if (kind == TargetScope.MEMBER && (!d.members.containsKey(UUID.fromString(target)) || d.owner.toString().equals(target))) {
            return null;
        }
        return d;
    }

    private List<Entry> groups() {
        List<Entry> items = new ArrayList<>();
        for (String key : sky.flags.keys()) {
            if (!sky.flags.parent(key).isEmpty()) continue;
            if (!hasVisibleInGroup(key)) continue;
            var icon = SkyMenus.icon(Material.BOOK, sky.flagLabel(p, key), sky.text(p, "access.category"));
            items.add(Entry.of(icon, Map.of("permission.group", key)));
        }
        return items;
    }

    private boolean hasVisibleInGroup(String groupKey) {
        if (sky.flags.visible(worldKey, kind, groupKey)) return true;
        for (String key : sky.flags.keys()) {
            if (groupKey.equals(sky.flags.parent(key)) && sky.flags.visible(worldKey, kind, key)) return true;
        }
        return false;
    }

    private List<Entry> entries(QueryFilterState filter) {
        var data = current();
        if (data == null) return List.of();
        PermissionScope base = PermissionScope.of(sky.flags, data, worldKey, target);
        PermissionScope scope = draft.applyTo(sky.flags, base);
        List<Entry> entries = new ArrayList<>();
        boolean owner = data.owner.equals(p.getUniqueId());
        String worldLabel = sky.skyWorlds.label(p, worldKey);
        for (String key : sky.flags.keys()) {
            if (!sky.flags.visible(worldKey, kind, key)) continue;
            if (!focus.isEmpty() && !key.equals(focus)) continue;
            String label = sky.flagLabel(p, key);
            PermissionScope.Result result = scope.explain(key);
            int id = sky.flags.id(key);
            Value local = scope.localValue(key);
            if (focus.isEmpty() && !matches(filter, key, label, result, local, id)) continue;
            var item = item(scope, label, result, id, local, owner, sky.flags.parent(key).isEmpty(), worldLabel);
            entries.add(Entry.extension(item, c -> click(c, key, result)));
        }
        return entries;
    }

    private boolean matches(QueryFilterState filter, String key, String label, PermissionScope.Result result, Value local, int id) {
        String group = sky.flags.parent(key);
        if (filter.hasCategory() && !filter.category().equals(group.isEmpty() ? key : group)) return false;
        if (!filter.matchesText(label) && !filter.matchesText(key)) return false;
        if ("changed".equals(filter.tag("mode"))) return local != Value.INHERIT || draft.changed(id);
        return !"conflict".equals(filter.tag("mode")) || !result.conflict().isEmpty();
    }

    private ItemStack item(
            PermissionScope scope, String label, PermissionScope.Result result,
            int id, Value value, boolean owner, boolean parent, String worldLabel
    ) {
        String prefix = parent ? "access.group" : "access.key";
        String stateText = kind == TargetScope.RULE
                ? sky.text(p, value == Value.ALLOW ? "yes" : "no")
                : sky.text(p, "permissions." + value.name());
        String name = sky.text(p, prefix, label, stateText);
        String actual = sky.text(p, "access.effective", sky.text(p, result.allowed() ? "yes" : "no"), scope.origin(sky, p, result));
        String domainLine = result.domain() == FlagDomain.ISLAND
                ? sky.text(p, "access.scope-island")
                : sky.text(p, "access.scope-world", worldLabel);
        String hint = hintText(owner, result);
        if (draft.changed(id)) name = sky.text(p, "access.draft", name);
        Material material = iconMaterial(result);
        return ItemFactory.of(material).name(Component.text(name))
                .lore(Component.text(domainLine), Component.text(actual), Component.text(hint))
                .set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, draft.changed(id)).build();
    }

    private String hintText(boolean owner, PermissionScope.Result result) {
        if (result.readOnly()) return sky.text(p, "access.server-locked");
        if (!owner) return sky.text(p, "access.readonly");
        String conflict = result.conflict();
        if (!conflict.isEmpty() && !"server".equals(conflict)) {
            return sky.text(p, "access.blocked", sky.flagLabel(p, conflict));
        }
        return sky.text(p, "access.cycle");
    }

    private static Material iconMaterial(PermissionScope.Result result) {
        if (result.readOnly()) return result.allowed() ? Material.LIGHT_BLUE_DYE : Material.GRAY_DYE;
        if (!result.conflict().isEmpty()) return Material.YELLOW_DYE;
        return result.allowed() ? Material.LIME_DYE : Material.RED_DYE;
    }

    private void click(MenuClick click, String key, PermissionScope.Result result) {
        var d = current();
        if (d == null || !d.owner.equals(p.getUniqueId())) return;
        if (click.action() == MenuClick.Action.RIGHT && !result.conflict().isEmpty() && !"server".equals(result.conflict())) {
            reveal(key, result.conflict());
            return;
        }
        if (result.readOnly() || !sky.flags.editable(worldKey, kind, key)) return;
        if (click.action() == MenuClick.Action.LEFT) {
            PermissionScope base = PermissionScope.of(sky.flags, d, worldKey, target);
            var flag = sky.flags.requireFlag(key);
            draft.cycle(base.localFor(flag.domain()), flag.id(), kind == TargetScope.RULE);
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
        p.sendMessage(sky.text(p, "access.parent-hint", sky.flagLabel(p, conflict)));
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
            list.add(Entry.extension(SkyMenus.icon(Material.COMPASS, sky.text(p, "access.exit-focus"), ""), c -> {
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
            EditContext ctx = actions.ownerContext(p, "permissions");
            if (!island.equals(ctx.data().id) || !worldKey.equals(ctx.worldKey())) throw new SkyProblem("errors.stale");
            if (draft.size() == 0) return;
            PermissionScope scope = PermissionScope.of(sky.flags, ctx.data(), worldKey, target);
            actions.review(p, ctx, scope, draft.applyTo(sky.flags, scope), () -> {
                draft.clear();
                actions.stash.invalidate(stashKey);
                refresh();
            });
        } catch (RuntimeException ex) {
            sky.commands.failure(p, ex);
        }
    }
}
