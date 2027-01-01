package com.aether.engine.item;

import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Set;

/**
 * Service Provider Interface for external or plugin-owned custom item namespaces
 * (e.g. {@code craftengine}, {@code pets}, {@code minions}) registered in {@link ItemRegistry}.
 */
public interface CustomItemProvider {

    /** Canonical lowercase namespace prefix (e.g. {@code "craftengine"}, {@code "pets"}). */
    String namespace();

    /** Optional short aliases routing to this provider (e.g. {@code "ce"}). */
    default List<String> aliases() { return List.of(); }

    /** Whether the backing plugin or module is currently enabled and ready. */
    default boolean isAvailable() { return true; }

    /**
     * Whether {@link #buildItem(String, Player)} produces identical stacks regardless of {@code viewer},
     * allowing {@link ItemSpec} to cache an epoch-invalidated NMS prototype copy.
     */
    default boolean isViewerIndependent() { return false; }

    /** Item-granular override of {@link #isViewerIndependent()} for providers mixing static and dynamic specs. */
    default boolean isViewerIndependent(String localId) { return isViewerIndependent(); }

    /**
     * Whether this provider may match plain vanilla items carrying no component overrides.
     * Returning {@code false} allows skipping NMS empty-patch items in constant time.
     */
    default boolean matchesPlainItems() { return false; }

    /** Builds a fresh stack for provider-local {@code localId} (without namespace prefix), or {@code null}. */
    @Nullable ItemStack buildItem(String localId, @Nullable Player viewer);

    /** Extracts the provider-local custom item ID from {@code stack}, or {@code null} if not owned. */
    @Nullable String identifyItem(ItemStack stack);

    /** Checks whether {@code stack} matches provider-local {@code localId}. */
    default boolean matchesItem(ItemStack stack, String localId) {
        String actual = identifyItem(stack);
        return actual != null && actual.equalsIgnoreCase(localId);
    }

    /**
     * Resolves an inline MC 26.3 icon {@link Component} (native {@code <sprite>}, player head,
     * or custom font glyph) for provider-local {@code localId}, or {@code null} to fall back.
     */
    default @Nullable Component resolveSprite(String localId, @Nullable ItemStack stack) { return null; }

    /** A count and canonical item ID observed from a provider's default crafting remainder. */
    record CraftingRemainder(String item, int count) {
        public CraftingRemainder {
            if (item.isBlank() || count < 1) throw new IllegalArgumentException("Invalid crafting remainder");
        }
    }

    /** Dynamic or recipe-dependent behavior requires an explicit recipe rule. */
    default @Nullable CraftingRemainder craftingRemainder(String localId) { return null; }

    /** Optional enumeration of provider-local IDs (without prefix) for tab completion and diagnostics. */
    default Set<String> knownItemIds() { return Set.of(); }
}
