package com.aether.engine.item;

import net.kyori.adventure.key.Key;
import net.momirealms.craftengine.bukkit.api.CraftEngineBlocks;
import net.momirealms.craftengine.core.block.BlockDefinition;
import net.momirealms.craftengine.core.block.ImmutableBlockState;
import net.momirealms.craftengine.core.block.property.Property;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Classloader-isolated zero-reflection CraftEngine 26.10 custom block bridge
 * (never loaded unless {@code ExternalHooks.CRAFT_ENGINE.isEnabled()} is true).
 */
final class CraftEngineBlockBridge {

    private CraftEngineBlockBridge() {}

    static boolean isCustomBlock(Block block) {
        return CraftEngineBlocks.isCustomBlock(block);
    }

    static @Nullable Key customBlockId(Block block) {
        ImmutableBlockState state = CraftEngineBlocks.getCustomBlockState(block);
        return extractKey(state);
    }

    static @Nullable Key customBlockId(BlockData blockData) {
        ImmutableBlockState state = CraftEngineBlocks.getCustomBlockState(blockData);
        return extractKey(state);
    }

    static @Nullable BlockData resolveBlockData(Key blockId, Map<String, String> properties) {
        ImmutableBlockState state = resolveState(blockId, properties);
        return state != null ? CraftEngineBlocks.getBukkitBlockData(state) : null;
    }

    static boolean place(Location location, Key blockId, Map<String, String> properties, boolean playSound) {
        ImmutableBlockState state = resolveState(blockId, properties);
        return state != null && CraftEngineBlocks.place(location, state, playSound);
    }

    static boolean remove(
            Block block, @Nullable Player player, boolean isBreak, boolean dropLoot, boolean playSound
    ) {
        return CraftEngineBlocks.remove(block, player, isBreak, dropLoot, playSound);
    }

    static Set<Key> loadedBlockIds() {
        Map<net.momirealms.craftengine.core.util.Key, BlockDefinition> loaded = CraftEngineBlocks.loadedBlocks();
        if (loaded.isEmpty()) return Set.of();
        Set<Key> out = new HashSet<>(loaded.size());
        for (net.momirealms.craftengine.core.util.Key ceKey : loaded.keySet()) {
            out.add(Key.key(ceKey.namespace(), ceKey.value()));
        }
        return Set.copyOf(out);
    }

    private static @Nullable ImmutableBlockState resolveState(Key blockId, Map<String, String> properties) {
        net.momirealms.craftengine.core.util.Key ceKey =
                net.momirealms.craftengine.core.util.Key.of(blockId.namespace(), blockId.value());
        BlockDefinition def = CraftEngineBlocks.byId(ceKey);
        if (def == null) return null;
        ImmutableBlockState state = def.defaultState();
        if (properties.isEmpty()) return state;
        for (var entry : properties.entrySet()) {
            Property<?> prop = def.getProperty(entry.getKey());
            if (prop != null) {
                state = applyProperty(state, prop, entry.getValue());
            }
        }
        return state;
    }

    private static <T extends Comparable<T>> ImmutableBlockState applyProperty(
            ImmutableBlockState state, Property<T> prop, String rawValue
    ) {
        Optional<T> parsed = prop.optional(rawValue);
        return parsed.isPresent() ? state.with(prop, parsed.get()) : state;
    }

    private static @Nullable Key extractKey(@Nullable ImmutableBlockState state) {
        if (state == null || state.isEmpty()) return null;
        net.momirealms.craftengine.core.util.Key ceId = state.owner().value().id();
        return Key.key(ceId.namespace(), ceId.value());
    }
}
