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

    /** Placement options controlling block update flags, placement sound, and survival checks. */
    record PlaceOptions(int updateFlags, boolean playSound, boolean checkCanSurvive) {
        /** Default placement options using standard neighbor/client update flag {@code 3} with sound. */
        public static final PlaceOptions DEFAULT = new PlaceOptions(3, true, false);
        /** Silent placement options using standard update flag {@code 3} without sound. */
        public static final PlaceOptions SILENT = new PlaceOptions(3, false, false);
    }

    /** Removal options separating piston motion, loot drops, and break particles/sounds. */
    record RemoveOptions(boolean movedByPiston, boolean dropLoot, boolean sendLevelEvent) {
        /** Standard player break removal: not piston-moved, drops loot, sends break level event. */
        public static final RemoveOptions PLAYER_BREAK = new RemoveOptions(false, true, true);
        /** Silent removal without piston semantics, loot drops, or break level event. */
        public static final RemoveOptions SILENT = new RemoveOptions(false, false, false);
        /** Piston-driven removal without loot drops or break level event. */
        public static final RemoveOptions PISTON = new RemoveOptions(true, false, false);
    }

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

    /** Places the custom block at {@code location} with optional block state properties and {@code options}. */
    boolean place(Location location, String localId, Map<String, String> properties, PlaceOptions options);

    /** Removes a custom block owned by this provider according to {@code options}. */
    boolean remove(Block block, @Nullable Player player, RemoveOptions options);

    /** Optional enumeration of provider-local block IDs (without prefix). */
    default Set<String> knownBlockIds() { return Set.of(); }
}
