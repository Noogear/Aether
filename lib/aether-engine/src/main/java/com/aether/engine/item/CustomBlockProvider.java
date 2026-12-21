package com.aether.engine.item;

import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Service Provider Interface for external or plugin-owned custom block namespaces
 * (e.g. {@code craftengine}) registered in {@link BlockRegistry}.
 */
public interface CustomBlockProvider {

    /** Canonical lowercase namespace prefix (e.g. {@code "craftengine"}). */
    String namespace();

    /** Optional short aliases routing to this provider (e.g. {@code "ce"}). */
    default List<String> aliases() { return List.of(); }

    /** Whether the backing plugin or module is currently enabled and ready. */
    default boolean isAvailable() { return true; }

    /** Extracts the provider-local block ID of a placed {@code block}, or {@code null} if vanilla/foreign. */
    @Nullable String identifyBlock(Block block);

    /** Extracts the provider-local block ID from {@code blockData}, or {@code null} if vanilla/foreign. */
    default @Nullable String identifyBlockData(BlockData blockData) { return null; }

    /** Resolves Bukkit {@link BlockData} for provider-local {@code localId} and block properties. */
    default @Nullable BlockData resolveBlockData(String localId, Map<String, String> properties) { return null; }

    /** Places the custom block at {@code location} with optional block state properties. */
    boolean place(Location location, String localId, Map<String, String> properties, boolean playSound);

    /** Removes a custom block owned by this provider. */
    boolean remove(Block block, @Nullable Player player, boolean isBreak, boolean dropLoot, boolean playSound);

    /** Optional enumeration of provider-local block IDs (without prefix). */
    default Set<String> knownBlockIds() { return Set.of(); }
}
