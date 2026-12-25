package com.aether.compat.craftengine;

import com.aether.engine.item.CustomBlockProvider;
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
 * Classloader-isolated CraftEngine custom block bridge
 * (never loaded unless CraftEngine is enabled).
 */
final class CraftEngineBlockBridge {

    private CraftEngineBlockBridge() {}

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

    static boolean place(
            Location location, Key blockId, Map<String, String> properties,
            CustomBlockProvider.PlaceOptions options
    ) {
        ImmutableBlockState state = resolveState(blockId, properties);
        return state != null && CraftEngineBlocks.place(
                location, state, options.updateFlags(), options.playSound(), options.checkCanSurvive()
        );
    }

    static boolean remove(Block block, @Nullable Player player, CustomBlockProvider.RemoveOptions options) {
        return CraftEngineBlocks.remove(
                block, player, options.movedByPiston(), options.dropLoot(), options.sendLevelEvent()
        );
    }

    static Set<String> loadedBlockIds() {
        Map<net.momirealms.craftengine.core.util.Key, BlockDefinition> loaded = CraftEngineBlocks.loadedBlocks();
        if (loaded.isEmpty()) return Set.of();
        Set<String> out = new HashSet<>(loaded.size());
        for (net.momirealms.craftengine.core.util.Key ceKey : loaded.keySet()) {
            out.add(ceKey.namespace() + ":" + ceKey.value());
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
            if (prop == null) {
                throw new IllegalArgumentException("Unknown block property '" + entry.getKey() + "' for " + blockId);
            }
            state = applyProperty(blockId, entry.getKey(), state, prop, entry.getValue());
        }
        return state;
    }

    private static <T extends Comparable<T>> ImmutableBlockState applyProperty(
            Key blockId, String propName, ImmutableBlockState state, Property<T> prop, String rawValue
    ) {
        Optional<T> parsed = prop.optional(rawValue);
        if (parsed.isEmpty()) {
            throw new IllegalArgumentException(
                    "Invalid value '" + rawValue + "' for property '" + propName + "' on " + blockId
            );
        }
        return state.with(prop, parsed.get());
    }

    private static @Nullable Key extractKey(@Nullable ImmutableBlockState state) {
        if (state == null || state.isEmpty()) return null;
        net.momirealms.craftengine.core.util.Key ceId = state.owner().value().id();
        return Key.key(ceId.namespace(), ceId.value());
    }
}
