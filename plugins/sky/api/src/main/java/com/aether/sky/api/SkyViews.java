package com.aether.sky.api;

import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.ui.view.core.ViewDataSource;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.List;
import java.util.Map;

/** Shared Sky navigation entry points for extension buttons, paginated lists and YAML dialogs. */
public interface SkyViews {
    Registration extension(Plugin owner, String id, Material material, String title, String branch);
    Registration register(Plugin owner, String name);
    Registration submission(String id, java.util.function.BiConsumer<Player, Map<String, String>> handler);
    void open(Player viewer, String name, Map<String, String> arguments);
    default ViewDataSource.Entry button(Material material, String title, String lore, Runnable action) {
        var item = com.aether.engine.item.ItemFactory.of(material).name(net.kyori.adventure.text.Component.text(title));
        if (!lore.isEmpty()) item.lore(net.kyori.adventure.text.Component.text(lore));
        return ViewDataSource.Entry.extension(item.build(), click -> action.run());
    }
    void list(Player viewer, String title, List<ViewDataSource.Entry> entries);
}
