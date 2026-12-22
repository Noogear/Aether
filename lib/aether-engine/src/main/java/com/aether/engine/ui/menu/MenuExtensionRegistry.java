package com.aether.engine.ui.menu;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import net.kyori.adventure.key.Key;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Cross-plugin / addon menu extension registry allowing modular plugins to inject buttons into
 * host menus. Supports pinned extension IDs, priority-sorted flow slots, per-viewer visibility
 * filters, and owner-scoped unload cleanup.
 */
@ThreadSafe
public final class MenuExtensionRegistry {

    private static final Comparator<ExtensionItem> ORDER = Comparator
            .comparingInt(ExtensionItem::priority).reversed()
            .thenComparing(item -> item.id().asString());

    /** Descriptor for an externally contributed menu extension slot item. */
    public record ExtensionItem(
            Key id,
            String ownerId,
            Key targetMenu,
            int priority,
            Predicate<Player> visibility,
            Function<Player, ItemStack> iconFactory,
            Consumer<MenuClick> onClick
    ) {
        public ExtensionItem {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(ownerId, "ownerId");
            Objects.requireNonNull(targetMenu, "targetMenu");
            Objects.requireNonNull(visibility, "visibility");
            Objects.requireNonNull(iconFactory, "iconFactory");
            Objects.requireNonNull(onClick, "onClick");
        }
    }

    private final ConcurrentHashMap<Key, ConcurrentHashMap<Key, ExtensionItem>> byMenu = new ConcurrentHashMap<>();

    /** Registers an extension item and returns an {@link AutoCloseable} handle removing it cleanly. */
    public Registration register(ExtensionItem item) {
        Objects.requireNonNull(item, "item");
        byMenu.computeIfAbsent(item.targetMenu(), ignored -> new ConcurrentHashMap<>()).put(item.id(), item);
        return () -> unregister(item.targetMenu(), item.id());
    }

    public boolean unregister(Key targetMenu, Key extensionId) {
        var menuMap = byMenu.get(Objects.requireNonNull(targetMenu, "targetMenu"));
        if (menuMap == null) return false;
        boolean removed = menuMap.remove(Objects.requireNonNull(extensionId, "extensionId")) != null;
        if (menuMap.isEmpty()) byMenu.remove(targetMenu, menuMap);
        return removed;
    }

    /** Removes every extension owned by {@code ownerId} (call when an addon unloads/reloads). */
    public int unregisterByOwner(String ownerId) {
        Objects.requireNonNull(ownerId, "ownerId");
        int removed = 0;
        for (var entry : byMenu.entrySet()) {
            var menuMap = entry.getValue();
            var it = menuMap.values().iterator();
            while (it.hasNext()) {
                if (ownerId.equals(it.next().ownerId())) {
                    it.remove();
                    removed++;
                }
            }
            if (menuMap.isEmpty()) byMenu.remove(entry.getKey(), menuMap);
        }
        return removed;
    }

    /** Resolves a specific pinned extension if registered and visible to {@code viewer}. */
    public @Nullable ExtensionItem findPinned(Key targetMenu, Key extensionId, @Nullable Player viewer) {
        var menuMap = byMenu.get(Objects.requireNonNull(targetMenu, "targetMenu"));
        if (menuMap == null) return null;
        ExtensionItem item = menuMap.get(Objects.requireNonNull(extensionId, "extensionId"));
        if (item == null) return null;
        return (viewer == null || item.visibility().test(viewer)) ? item : null;
    }

    /** Resolves all remaining visible extensions for {@code targetMenu} sorted by priority desc then ID asc. */
    public List<ExtensionItem> resolveFlow(Key targetMenu, Set<Key> excludedPinnedIds, @Nullable Player viewer) {
        var menuMap = byMenu.get(Objects.requireNonNull(targetMenu, "targetMenu"));
        if (menuMap == null || menuMap.isEmpty()) return List.of();
        List<ExtensionItem> result = new ArrayList<>(menuMap.size());
        for (ExtensionItem item : menuMap.values()) {
            if (excludedPinnedIds.contains(item.id())) continue;
            if (viewer == null || item.visibility().test(viewer)) {
                result.add(item);
            }
        }
        result.sort(ORDER);
        return result;
    }

    public int countForMenu(Key targetMenu) {
        var menuMap = byMenu.get(Objects.requireNonNull(targetMenu, "targetMenu"));
        return menuMap == null ? 0 : menuMap.size();
    }
}
