package com.aether.sky.app.ui;

import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.sky.api.Island;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.island.PermissionTemplate;
import com.aether.sky.app.runtime.SkyRuntime;
import com.aether.sky.app.ui.PermissionCommands.EditContext;
import org.bukkit.Material;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

final class TemplateMenus {
    private final SkyUi ui;
    private final SkyRuntime sky;

    TemplateMenus(SkyUi ui) {
        this.ui = ui;
        sky = ui.runtime;
    }

    private void list(Player p, EditContext ctx, String title, String permission, Function<IslandData, List<Supplier<Entry>>> content) {
        UUID islandId = ctx.data().id();
        String worldKey = ctx.worldKey();
        ui.menus.liveSlicedList(p, title, (view, offset, limit) -> {
            var current = sky.repository().cached(islandId);
            if (current == null || !current.members().containsKey(p.getUniqueId())
                    || !sky.flags.allowed(current, worldKey, p.getUniqueId(), permission)) return ViewDataSource.PageResult.EMPTY;
            if (!worldKey.equals(sky.worldDirectory.canonicalKey(p.getWorld()))) return ViewDataSource.PageResult.EMPTY;
            Island standing = sky.at(p.getLocation());
            if (standing == null || !standing.id().equals(islandId)) return ViewDataSource.PageResult.EMPTY;
            return ViewDataSource.mapPage(content.apply(current), offset, limit, Supplier::get);
        }, islandId);
    }

    void dimensions(Player p, EditContext ctx, String key) {
        String title = sky.text(p, "menus.template-dimensions", sky.labels.templateName(p, ctx.data(), key));
        list(p, ctx, title, "permissions", data -> {
            List<Supplier<Entry>> entries = new ArrayList<>();
            for (String world : ctx.policy().dimensions()) {
                entries.add(() -> Entry.extension(IslandMenus.icon(Material.GRASS_BLOCK,
                        sky.labels.worldLabel(p, world), sky.labels.templateName(p, data, key)),
                        c -> ui.commands.run(p, "expert", key + " " + world)));
            }
            return entries;
        });
    }

    void templates(Player p, EditContext ctx) {
        String title = sky.text(p, "menus.template-world", ctx.data().name(), ctx.worldLabel());
        list(p, ctx, title, "permissions", d -> {
            var entries = new ArrayList<Supplier<Entry>>();
            boolean owner = d.owner().equals(p.getUniqueId());
            if (owner) {
                entries.add(() -> Entry.extension(IslandMenus.icon(Material.WRITABLE_BOOK, sky.text(p, "access.new-template"),
                        sky.text(p, "access.name-limit")), c -> ui.commands.run(p, "newtemplate", "")));
            }
            for (String key : d.templates().keySet().stream()
                    .sorted(Comparator.<String>comparingInt(k -> d.templates().get(k).priority()).reversed()
                            .thenComparing(Comparator.naturalOrder()))
                    .toList()) {
                entries.add(() -> Entry.extension(IslandMenus.icon(Material.BOOK, sky.labels.templateName(p, d, key),
                        sky.text(p, owner ? "access.template-tools" : "access.view-template",
                                ctx.worldLabel(), d.templates().get(key).priority())), c -> {
                    if (owner && c.isShiftClick() && !PermissionTemplate.PRESETS.contains(key)) ui.commands.run(p, "deltemplate", key);
                    else if (owner && c.action() == MenuClick.Action.RIGHT) ui.commands.run(p, "templateedit", key);
                    else ui.commands.run(p, "expert", key);
                }));
            }
            return entries;
        });
    }

}
