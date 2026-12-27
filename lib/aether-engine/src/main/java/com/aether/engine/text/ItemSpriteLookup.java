package com.aether.engine.text;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import net.kyori.adventure.text.Component;
import org.jspecify.annotations.Nullable;

/**
 * Service Provider Interface resolving an item or material identifier (such as {@code "diamond"},
 * {@code "minecraft:grass_block"}, or {@code "ce:mythic_core"}) into a native Adventure icon
 * {@link Component} (sprite object, player head, or custom font glyph).
 */
@ThreadSafe
@FunctionalInterface
public interface ItemSpriteLookup {

    /** Resolves {@code id} into a native icon {@link Component}, or {@code null} when unknown. */
    @Nullable Component resolveItemSprite(String id);
}
