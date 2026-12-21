package com.aether.engine.item;

import com.aether.core.contract.ThreadContracts.RegionThreadOnly;
import com.aether.engine.runtime.ExternalHooks;
import net.kyori.adventure.key.Key;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Classloader-safe public facade for CraftEngine 26.10 custom blocks (zero CraftEngine types on public API).
 * Gracefully degrades to no-op / {@code null} when CraftEngine is not installed.
 */
@RegionThreadOnly
public final class CustomBlocks {

    private CustomBlocks() {}

    public static boolean isAvailable() {
        return ExternalHooks.CRAFT_ENGINE.isEnabled();
    }

    public static boolean isCustomBlock(Block block) {
        Objects.requireNonNull(block, "block");
        return isAvailable() && CraftEngineBlockBridge.isCustomBlock(block);
    }

    public static @Nullable Key customBlockId(Block block) {
        Objects.requireNonNull(block, "block");
        return isAvailable() ? CraftEngineBlockBridge.customBlockId(block) : null;
    }

    public static @Nullable Key customBlockId(BlockData blockData) {
        Objects.requireNonNull(blockData, "blockData");
        return isAvailable() ? CraftEngineBlockBridge.customBlockId(blockData) : null;
    }

    public static @Nullable BlockData resolveBlockData(Key blockId, Map<String, String> properties) {
        Objects.requireNonNull(blockId, "blockId");
        Objects.requireNonNull(properties, "properties");
        return isAvailable() ? CraftEngineBlockBridge.resolveBlockData(blockId, properties) : null;
    }

    public static boolean place(Location location, Key blockId, Map<String, String> properties, boolean playSound) {
        Objects.requireNonNull(location, "location");
        Objects.requireNonNull(blockId, "blockId");
        Objects.requireNonNull(properties, "properties");
        return isAvailable() && CraftEngineBlockBridge.place(location, blockId, properties, playSound);
    }

    public static boolean remove(
            Block block, @Nullable Player player, boolean isBreak, boolean dropLoot, boolean playSound
    ) {
        Objects.requireNonNull(block, "block");
        return isAvailable() && CraftEngineBlockBridge.remove(block, player, isBreak, dropLoot, playSound);
    }

    public static Set<Key> loadedBlockIds() {
        return isAvailable() ? CraftEngineBlockBridge.loadedBlockIds() : Set.of();
    }
}
