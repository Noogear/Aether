package com.aether.gameplay.integration;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.item.BlockRegistry;
import com.aether.engine.item.CustomBlockProvider;
import com.aether.engine.item.CustomItemProvider;
import com.aether.engine.item.ItemRegistry;
import net.kyori.adventure.key.Key;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Classloader-isolated soft integration binding CraftEngine 26.10 items, blocks, and reload
 * events into {@link ItemRegistry} and {@link BlockRegistry}.
 */
@ThreadSafe
public final class CraftEngineHook {

    public static final String NAMESPACE = "craftengine";

    private CraftEngineHook() {}

    /** Actions submitted by CraftEngine to registered land protection providers. */
    public enum Action { CUSTOM_PLACE, CUSTOM_BREAK, CUSTOM_USE, FURNITURE_PLACE, FURNITURE_BREAK, FURNITURE_USE }

    /** Region-local authorization for custom blocks and furniture. */
    @FunctionalInterface
    public interface Guard {
        boolean allow(Player actor, Location target, Action action);
    }

    public static Registration protect(Plugin owner, Guard guard) {
        return SoftPluginBinder.bind(owner, SoftPluginBinder.CRAFT_ENGINE, () -> {
            Listener listener = new CraftEngineGuardBridge(guard);
            owner.getServer().getPluginManager().registerEvents(listener, owner);
            return () -> HandlerList.unregisterAll(listener);
        }, null);
    }

    /** Registers CraftEngine item/block providers and reload invalidation bound to {@code scope}. */
    public static Registration install(
            Plugin hostPlugin, ItemRegistry items, BlockRegistry blocks, ResourceScope scope
    ) {
        Objects.requireNonNull(hostPlugin, "hostPlugin");
        Objects.requireNonNull(items, "items");
        Objects.requireNonNull(blocks, "blocks");
        Objects.requireNonNull(scope, "scope");

        Registration itemReg = items.registerProvider(new ItemProvider(), "aether");
        Registration blockReg = blocks.registerProvider(new BlockProvider(), "aether");
        Runnable bumpAll = () -> {
            items.bumpEpoch();
            blocks.bumpEpoch();
        };
        Registration lifecycleReg = SoftPluginBinder.bind(
                hostPlugin,
                SoftPluginBinder.CRAFT_ENGINE,
                () -> attachReloadListener(hostPlugin, bumpAll),
                bumpAll
        );

        return scope.register(() -> {
            lifecycleReg.close();
            blockReg.close();
            itemReg.close();
        });
    }

    private static Registration attachReloadListener(Plugin hostPlugin, Runnable onReload) {
        Listener reloadListener = new CraftEngineReloadBridge(onReload);
        hostPlugin.getServer().getPluginManager().registerEvents(reloadListener, hostPlugin);
        return () -> HandlerList.unregisterAll(reloadListener);
    }

    private static final class ItemProvider implements CustomItemProvider {
        @Override public String namespace() { return NAMESPACE; }
        @Override public List<String> aliases() { return List.of("ce"); }
        @Override public boolean isAvailable() { return SoftPluginBinder.isEnabled(SoftPluginBinder.CRAFT_ENGINE); }

        @Override
        public @Nullable ItemStack buildItem(String localId, @Nullable Player viewer) {
            return isAvailable() ? CraftEngineItemBridge.buildItem(localId, viewer) : null;
        }

        @Override
        public @Nullable String identifyItem(ItemStack stack) {
            if (!isAvailable()) return null;
            Key key = CraftEngineItemBridge.customItemKey(stack);
            return key != null ? key.asString() : null;
        }

        @Override
        public Set<String> knownItemIds() {
            return isAvailable() ? CraftEngineItemBridge.loadedItemIds() : Set.of();
        }
    }

    private static final class BlockProvider implements CustomBlockProvider {
        @Override public String namespace() { return NAMESPACE; }
        @Override public List<String> aliases() { return List.of("ce"); }
        @Override public boolean isAvailable() { return SoftPluginBinder.isEnabled(SoftPluginBinder.CRAFT_ENGINE); }

        @Override
        public @Nullable String identifyBlock(Block block) {
            if (!isAvailable()) return null;
            Key key = CraftEngineBlockBridge.customBlockId(block);
            return key != null ? key.asString() : null;
        }

        @Override
        public @Nullable String identifyBlockData(BlockData blockData) {
            if (!isAvailable()) return null;
            Key key = CraftEngineBlockBridge.customBlockId(blockData);
            return key != null ? key.asString() : null;
        }

        @Override
        public @Nullable BlockData resolveBlockData(String localId, Map<String, String> properties) {
            if (!isAvailable() || !Key.parseable(localId)) return null;
            return CraftEngineBlockBridge.resolveBlockData(Key.key(localId), properties);
        }

        @Override
        public boolean place(Location location, String localId, Map<String, String> properties, boolean playSound) {
            return isAvailable() && Key.parseable(localId)
                    && CraftEngineBlockBridge.place(location, Key.key(localId), properties, playSound);
        }

        @Override
        public boolean remove(Block block, @Nullable Player player, boolean isBreak, boolean dropLoot, boolean playSound) {
            return isAvailable() && CraftEngineBlockBridge.remove(block, player, isBreak, dropLoot, playSound);
        }

        @Override
        public Set<String> knownBlockIds() {
            return isAvailable() ? CraftEngineBlockBridge.loadedBlockIds() : Set.of();
        }
    }
}
