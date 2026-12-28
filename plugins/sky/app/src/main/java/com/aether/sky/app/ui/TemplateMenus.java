package com.aether.sky.app.ui;

import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.core.ViewDataSource;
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
        ui.menus.liveSlicedList(p, title, (view, offset, limit) -> {
            var current = sky.repository().cached(islandId);
            if (current == null || ctx.policy() != sky.flags.currentState() || !current.members().containsKey(p.getUniqueId())
                    || !sky.flags.allowedIsland(current, p.getUniqueId(), permission)) return ViewDataSource.PageResult.EMPTY;
            return ViewDataSource.mapPage(content.apply(current), offset, limit, Supplier::get);
        }, islandId);
    }

    void dimensions(Player p, EditContext ctx, String key) {
        String title = sky.text(p, "menus.template-dimensions", sky.labels.templateName(p, ctx.data(), key));
        list(p, ctx, title, "permissions", data -> {
            if (!data.templates().containsKey(key)) return List.of();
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
        String title = sky.text(p, "menus.template-world", ctx.data().view().displayName(), ctx.worldLabel());
        list(p, ctx, title, "permissions", d -> {
            var entries = new ArrayList<Supplier<Entry>>();
            if (d.priority(p.getUniqueId()) > 1) {
                entries.add(() -> Entry.extension(IslandMenus.icon(Material.WRITABLE_BOOK, sky.text(p, "access.new-template"),
                        sky.text(p, "access.name-limit")), c -> ui.commands.run(p, "newtemplate", "")));
            }
            for (String key : d.templates().keySet().stream()
                    .sorted(Comparator.<String>comparingInt(k -> d.templates().get(k).priority()).reversed()
                            .thenComparing(Comparator.naturalOrder()))
                    .toList()) {
                boolean editable = PermissionCommands.editable(d, p.getUniqueId(), key, null);
                entries.add(() -> Entry.extension(IslandMenus.icon(Material.BOOK, sky.labels.templateName(p, d, key),
                        sky.text(p, editable ? "access.template-tools" : "access.view-template",
                                ctx.worldLabel(), d.templates().get(key).priority())), c -> {
                    if (editable && c.isShiftClick() && !PermissionTemplate.PRESETS.contains(key)) ui.commands.run(p, "deltemplate", key);
                    else if (editable && c.action() == MenuClick.Action.RIGHT) ui.commands.run(p, "templateedit", key);
                    else ui.commands.run(p, "expert", key);
                }));
            }
            return entries;
        });
    }

}
