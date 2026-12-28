package com.aether.sky.api;

import com.aether.engine.text.TextParams;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.item.ItemFactory;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.view.core.ViewDataSource;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Shared Sky navigation entry points for extension buttons, paginated lists and YAML dialogs. */
@ThreadSafe
public interface SkyViews {
    default Registration extension(Plugin owner, String id, Material material, String title, String branch) {
        return extension(owner, "hub", id, material, title, branch, 10, player -> true);
    }

    Registration extension(
            Plugin owner, String menu, String id, Material material, String title, String branch,
            int priority, Predicate<Player> visible
    );

    void register(Plugin owner, ResourceScope scope, String... names);
    /** Refresh open lists for this island after extension data changes. */
    void refresh(UUID islandId);

    Registration submission(String id, BiConsumer<Player, Map<String, String>> handler);
    default void open(Player viewer, String name, Map<String, String> arguments) {
        open(viewer, name, arguments, TextParams.EMPTY);
    }
    void open(Player viewer, String name, Map<String, String> arguments, TextParams params);

    default ViewDataSource.Entry button(Material material, Component title, List<Component> lore, Consumer<MenuClick> action) {
        var item = ItemFactory.of(material).name(title);
        if (!lore.isEmpty()) item.lore(lore);
        return ViewDataSource.Entry.extension(item.build(), action);
    }

    default ViewDataSource.Entry button(Material material, String title, String lore, Runnable action) {
        List<Component> lines = lore.isEmpty() ? List.of() : List.of(Component.text(lore));
        return button(material, Component.text(title), lines, click -> action.run());
    }

    /** Opens a paginated list backed by a custom synchronous or asynchronous {@link ViewDataSource}. */
    void list(Player viewer, String title, ViewDataSource source, @Nullable UUID islandId);

    default void list(Player viewer, String title, Supplier<List<ViewDataSource.Entry>> entries, @Nullable UUID islandId) {
        list(viewer, title, ViewDataSource.sync(ctx -> entries.get()), islandId);
    }

    default void list(Player viewer, String title, List<ViewDataSource.Entry> entries) {
        List<ViewDataSource.Entry> frozen = List.copyOf(entries);
        list(viewer, title, () -> frozen, null);
    }
}
