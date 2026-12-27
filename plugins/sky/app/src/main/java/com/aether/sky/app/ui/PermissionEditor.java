package com.aether.sky.app.ui;

import com.aether.engine.item.ItemFactory;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.view.container.ContainerSession;
import com.aether.engine.ui.view.core.QueryFilterState;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.permission.IslandPermissions.Flag;
import com.aether.sky.app.permission.IslandPermissions;
import com.aether.sky.app.permission.PermissionScope;
import com.aether.sky.app.policy.PermissionPolicyConfig.FlagDomain;
import com.aether.sky.app.policy.PermissionPolicyConfig.TargetScope;
import com.aether.sky.app.runtime.SkyRuntime;
import com.aether.sky.app.ui.PermissionCommands.EditContext;
import com.aether.sky.domain.TriStateBitSet.Value;
import com.aether.sky.domain.TriStateBitSet;
import io.papermc.paper.datacomponent.DataComponentTypes;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Stateful world-scoped permission editor with draft staging, exposure locks, and conflict focus. */
final class PermissionEditor {

    static final class Draft {
        private final Int2ObjectOpenHashMap<Value> changes = new Int2ObjectOpenHashMap<>();

        private final IslandPermissions.LiveState policy;
        private long version;

        Draft(IslandPermissions flags) { policy = flags.currentState(); }

        int size() { return changes.size(); }
        boolean changed(int id) { return changes.containsKey(id); }
        void clear() { changes.clear(); }

        boolean current(IslandPermissions flags, long revision) {
            return policy == flags.currentState() && (changes.isEmpty() || version == revision);
        }

        void cycle(long revision, TriStateBitSet baseline, int id) {
            if (changes.isEmpty()) version = revision;
            if (version != revision) throw new SkyProblem("errors.stale");
            Value next = changes.getOrDefault(id, baseline.value(id)).next();
            if (next == baseline.value(id)) changes.remove(id);
            else changes.put(id, next);
        }

        PermissionScope applyTo(IslandPermissions flags, long revision, PermissionScope base) {
            if (!current(flags, revision)) throw new SkyProblem("errors.stale");
            if (changes.isEmpty()) return base;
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

    private final SkyUi ui;
    private final SkyRuntime sky;
    private final PermissionCommands actions;
    private final Player p;
    private final UUID island;
    private final String standingWorld;
    private final String worldKey;
    private final String target;
    private final TargetScope kind;
    private final @Nullable UUID member;
    private final String stashKey;
    private final Draft draft;
    private @Nullable ContainerSession session;
    private String focus = "";
    private String returnFocus = "";

    PermissionEditor(SkyUi ui, PermissionCommands actions, Player p, EditContext ctx, PermissionScope scope) {
        this.ui = ui;
        sky = ui.runtime;
        this.actions = actions;
        this.p = p;
        island = ctx.data().id();
        standingWorld = ctx.worldKey();
        worldKey = scope.worldKey();
        target = scope.target();
        kind = scope.kind();
        member = scope.member();
        stashKey = p.getUniqueId() + "|" + island + "|" + worldKey + "|" + target;
        Draft stashed = actions.stash.getIfPresent(stashKey);
        draft = stashed != null && stashed.current(sky.flags, ctx.data().version()) ? stashed : new Draft(sky.flags);
    }

    void open(PermissionScope scope, String islandName, String worldLabel) {
        if (draft.size() > 0) p.sendMessage(sky.message("access.draft-restored", draft.size()));
        String title = sky.text(p, "menus.flags-world", ui.team.subject(p, scope), islandName, worldLabel);
        session = ui.menus.editor(p, title)
                .source("groups", ViewDataSource.syncSliced((ctx, offset, limit) -> groups(offset, limit)))
                .source("flags", ViewDataSource.syncSliced((ctx, offset, limit) -> entries(ctx.filter(), offset, limit)))
                .source("tools", ViewDataSource.sync(ctx -> tools()))
                .open(p);
    }

    private @Nullable IslandData current() {
        var d = sky.repository().cached(island);
        if (d == null || !draft.current(sky.flags, d.version()) || !d.members().containsKey(p.getUniqueId())
                || !sky.flags.allowedIsland(d, p.getUniqueId(), "permissions")) {
            return null;
        }
        if (!standingWorld.equals(sky.worldDirectory.canonicalKey(p.getWorld()))) return null;
        Island standing = sky.at(p.getLocation());
        if (standing == null || !standing.id().equals(island)) return null;
        if (member != null && (!d.members().containsKey(member) || d.owner().equals(member))) {
            return null;
        }
        return d;
    }

    private ViewDataSource.PageResult groups(int offset, int limit) {
        List<String> keys = sky.flags.policy(worldKey).visible(kind).groups();
        return ViewDataSource.mapPage(keys, offset, limit, key -> {
            var icon = IslandMenus.icon(Material.BOOK, sky.labels.flagLabel(p, key), sky.text(p, "access.category"));
            return Entry.of(icon, Map.of("permission.group", key));
        });
    }

    private ViewDataSource.PageResult entries(QueryFilterState filter, int offset, int limit) {
        var data = current();
        if (data == null) return ViewDataSource.PageResult.EMPTY;
        PermissionScope base = PermissionScope.of(sky.flags, data, worldKey, target);
        PermissionScope scope = draft.applyTo(sky.flags, data.version(), base);
        boolean owner = data.owner().equals(p.getUniqueId());
        String worldLabel = sky.labels.worldLabel(p, worldKey);
        var visible = scope.visible().flags();
        if (focus.isEmpty() && "conflict".equals(filter.tag("mode"))) {
            var conflicts = new ArrayList<PermissionScope.Result>();
            for (var flag : visible) {
                if (!matches(filter, flag, scope)) continue;
                var result = scope.explain(flag);
                if (!result.conflict().isEmpty()) conflicts.add(result);
            }
            return ViewDataSource.mapPage(conflicts, offset, limit, result -> entry(scope, result, owner, worldLabel));
        }
        var filtered = visible.stream().filter(flag -> focus.isEmpty()
                ? matches(filter, flag, scope) : flag.key().equals(focus)).toList();
        return ViewDataSource.mapPage(filtered, offset, limit, flag -> entry(scope, scope.explain(flag), owner, worldLabel));
    }

    private boolean matches(QueryFilterState filter, Flag flag, PermissionScope scope) {
        String key = flag.key();
        if (filter.hasCategory() && !filter.category().equals(flag.groupKey())) return false;
        if (filter.hasQuery() && !filter.matchesText(key) && !filter.matchesText(sky.labels.flagLabel(p, key))) return false;
        return !"changed".equals(filter.tag("mode")) || scope.localValue(flag) != Value.INHERIT || draft.changed(flag.id());
    }

    private Entry entry(PermissionScope scope, PermissionScope.Result result, boolean owner, String worldLabel) {
        Flag flag = result.flag();
        String label = sky.labels.flagLabel(p, flag.key());
        String prefix = flag.parentKey().isEmpty() ? "access.group" : "access.key";
        Value value = scope.localValue(flag);
        String stateText = sky.text(p, "permissions." + value.name());
        String name = sky.text(p, prefix, label, stateText);
        String actual = sky.text(p, "access.effective", sky.text(p, result.allowed() ? "yes" : "no"), sky.labels.origin(p, scope, result));
        String domainLine = flag.domain() == FlagDomain.ISLAND
                ? sky.text(p, "access.scope-island")
                : sky.text(p, "access.scope-world", worldLabel);
        String hint = hintText(owner, result);
        boolean changed = draft.changed(flag.id());
        if (changed) name = sky.text(p, "access.draft", name);
        Material material = iconMaterial(result);
        var item = ItemFactory.of(material).name(Component.text(name))
                .lore(Component.text(domainLine), Component.text(actual), Component.text(hint))
                .set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, changed).build();
        return Entry.extension(item, c -> click(c, result));
    }

    private String hintText(boolean owner, PermissionScope.Result result) {
        if (result.readOnly()) return sky.text(p, "access.server-locked");
        if (!owner) return sky.text(p, "access.readonly");
        String conflict = result.conflict();
        if (!conflict.isEmpty() && !"server".equals(conflict)) {
            return sky.text(p, "access.blocked", sky.labels.flagLabel(p, conflict));
        }
        return sky.text(p, "access.cycle");
    }

    private static Material iconMaterial(PermissionScope.Result result) {
        if (result.readOnly()) return result.allowed() ? Material.LIGHT_BLUE_DYE : Material.GRAY_DYE;
        if (!result.conflict().isEmpty()) return Material.YELLOW_DYE;
        return result.allowed() ? Material.LIME_DYE : Material.RED_DYE;
    }

    private void click(MenuClick click, PermissionScope.Result result) {
        var flag = result.flag();
        String key = flag.key();
        var d = current();
        if (d == null || !d.owner().equals(p.getUniqueId())) return;
        if (click.action() == MenuClick.Action.RIGHT && !result.conflict().isEmpty() && !"server".equals(result.conflict())) {
            reveal(key, result.conflict());
            return;
        }
        if (result.readOnly()) return;
        if (click.action() == MenuClick.Action.LEFT) {
            PermissionScope base = PermissionScope.of(sky.flags, d, worldKey, target);
            draft.cycle(d.version(), base.localFor(flag.domain()), flag.id());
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
            p.sendMessage(sky.feedback.link(sky.message("access.lock-hint"), "perms", ""));
            return;
        }
        p.sendMessage(sky.message("access.parent-hint", sky.labels.flagLabel(p, conflict)));
        returnFocus = originKey;
        focus = conflict;
        refresh();
    }

    private List<Entry> tools() {
        var d = current();
        if (d == null || !d.owner().equals(p.getUniqueId())) return List.of();
        boolean dirty = draft.size() > 0;
        Material saveMat = dirty ? Material.LIME_CONCRETE : Material.GRAY_CONCRETE;
        String label = sky.text(p, "access.save-count", draft.size());
        String hint = sky.text(p, dirty ? "access.preview" : "errors.no-changes");
        List<Entry> list = new ArrayList<>();
        list.add(Entry.extension(IslandMenus.icon(saveMat, label, hint), c -> {
            if (dirty) save();
        }));
        if (!focus.isEmpty()) {
            list.add(Entry.extension(IslandMenus.icon(Material.COMPASS, sky.text(p, "access.exit-focus"), ""), c -> {
                focus = returnFocus;
                returnFocus = "";
                refresh();
            }));
        }
        list.add(Entry.extension(IslandMenus.icon(Material.BARRIER, sky.text(p, "access.discard"), sky.text(p, "access.discard-hint")), c -> {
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
            if (!island.equals(ctx.data().id()) || !standingWorld.equals(ctx.worldKey())) throw new SkyProblem("errors.stale");
            if (draft.size() == 0) return;
            PermissionScope scope = PermissionScope.of(sky.flags, ctx.data(), worldKey, target);
            actions.review(p, ctx, scope, draft.applyTo(sky.flags, ctx.data().version(), scope), () -> {
                draft.clear();
                actions.stash.invalidate(stashKey);
                refresh();
            });
        } catch (RuntimeException ex) {
            sky.feedback.failure(p, ex);
        }
    }
}
