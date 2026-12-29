package com.aether.compat.craftengine;

import com.aether.engine.item.CustomBlockProvider;
import com.aether.engine.item.CustomBlockProvider.VirtualBlockSpec;
import com.aether.engine.virtualblock.VirtualBlockTypes;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import net.momirealms.craftengine.bukkit.api.BukkitAdaptor;
import net.momirealms.craftengine.bukkit.api.CraftEngineBlocks;
import net.momirealms.craftengine.bukkit.item.BukkitItemManager;
import net.momirealms.craftengine.bukkit.plugin.user.BukkitServerPlayer;
import net.momirealms.craftengine.bukkit.util.BlockStateUtils;
import net.momirealms.craftengine.bukkit.world.BukkitWorld;
import net.momirealms.craftengine.core.block.BlockDefinition;
import net.momirealms.craftengine.core.block.ImmutableBlockState;
import net.momirealms.craftengine.core.block.property.Property;
import net.momirealms.craftengine.core.block.setting.BlockSettings;
import net.momirealms.craftengine.core.item.Item;
import net.momirealms.craftengine.core.plugin.context.ContextHolder;
import net.momirealms.craftengine.core.plugin.context.parameter.DirectContextParameters;
import net.momirealms.craftengine.core.sound.SoundData;
import net.momirealms.craftengine.core.world.WorldPosition;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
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

    static @Nullable VirtualBlockSpec resolveVirtualBlock(Key blockId, Map<String, String> properties) {
        ImmutableBlockState state = resolveState(blockId, properties);
        if (state == null || state.isEmpty()) return null;
        BlockData visual = BlockStateUtils.fromBlockData(state.visualBlockState().minecraftState());
        BlockData server = CraftEngineBlocks.getBukkitBlockData(state);
        boolean fullCube = !state.hasConstantBlockEntityRenderer()
                && VirtualBlockTypes.isFullCubeSolid(visual)
                && VirtualBlockTypes.isFullCubeSolid(server);
        BlockSettings settings = state.settings();
        Sound breakSound = toAdventureSound(settings.sounds().breakSound());
        return new VirtualBlockSpec(
                visual, server, fullCube, settings.hardness(),
                settings.requireCorrectTool(), settings.incorrectToolSpeed(), breakSound
        );
    }

    static boolean isCorrectTool(Key blockId, Map<String, String> properties, ItemStack tool) {
        ImmutableBlockState state = resolveState(blockId, properties);
        if (state == null || state.isEmpty()) return false;
        Item wrapped = BukkitItemManager.instance().wrap(tool);
        return BlockStateUtils.isCorrectTool(state, wrapped);
    }

    static List<ItemStack> resolveDrops(
            Key blockId, Map<String, String> properties,
            World world, int x, int y, int z, Player player, ItemStack tool
    ) {
        ImmutableBlockState state = resolveState(blockId, properties);
        if (state == null || state.isEmpty()) return List.of();
        BukkitWorld ceWorld = BukkitAdaptor.adapt(world);
        BukkitServerPlayer cePlayer = BukkitAdaptor.adapt(player);
        WorldPosition pos = new WorldPosition(ceWorld, x + 0.5D, y + 0.5D, z + 0.5D);
        Item wrappedTool = BukkitItemManager.instance().wrap(tool);
        ContextHolder ctx = ContextHolder.builder()
                .withParameter(DirectContextParameters.CUSTOM_BLOCK_STATE, state)
                .withParameter(DirectContextParameters.PLAYER, cePlayer)
                .withParameter(DirectContextParameters.POSITION, pos)
                .withParameter(DirectContextParameters.WORLD, ceWorld)
                .withParameter(DirectContextParameters.ITEM_IN_HAND, wrappedTool)
                .withParameter(DirectContextParameters.MAIN_HAND_ITEM, wrappedTool)
                .build();
        List<Item> ceDrops = state.getDrops(ctx, ceWorld, cePlayer);
        if (ceDrops.isEmpty()) return List.of();
        List<ItemStack> out = new ArrayList<>(ceDrops.size());
        for (int i = 0, n = ceDrops.size(); i < n; i++) {
            Item drop = ceDrops.get(i);
            if (drop != null && !drop.isEmpty() && drop.platformItem() instanceof ItemStack stack && !stack.isEmpty()) {
                out.add(stack.clone());
            }
        }
        return out;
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

    private static @Nullable Sound toAdventureSound(@Nullable SoundData data) {
        if (data == null || data == SoundData.EMPTY || data.id() == null) return null;
        String raw = data.id().namespace() + ":" + data.id().value();
        if (!Key.parseable(raw)) return null;
        return Sound.sound(Key.key(raw), Sound.Source.BLOCK, data.volume().get(), data.pitch().get());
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
