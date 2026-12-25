package com.aether.compat.craftengine;

import com.aether.compat.binder.CompatContext;
import com.aether.compat.binder.CompatModule;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.item.BlockRegistry;
import com.aether.engine.item.CustomBlockProvider;
import com.aether.engine.item.CustomItemProvider;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.runtime.SoftPluginBinder;
import com.aether.gameplay.managedblock.ManagedBlockService;
import com.aether.gameplay.protection.ProtectionService;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Classloader-isolated soft integration binding CraftEngine items, blocks, reload notifications,
 * and bidirectional protection hooks into Aether registries and services.
 */
@ThreadSafe
public final class CraftEngineCompatModule implements CompatModule {

    /** Canonical Bukkit plugin name for CraftEngine. */
    public static final String PLUGIN_NAME = "CraftEngine";
    /** Canonical namespace prefix registered in item and block registries. */
    public static final String NAMESPACE = "craftengine";

    private static final Logger LOGGER = LoggerFactory.getLogger(CraftEngineCompatModule.class);

    /** Creates the CraftEngine compatibility module. */
    public CraftEngineCompatModule() {}

    @Override
    public String targetPluginName() {
        return PLUGIN_NAME;
    }

    @Override
    public Registration install(CompatContext ctx) {
        Plugin hostPlugin = ctx.hostPlugin();
        ItemRegistry items = ctx.service(ItemRegistry.class);
        BlockRegistry blocks = ctx.service(BlockRegistry.class);
        ProtectionService protection = ctx.service(ProtectionService.class);
        ManagedBlockService managedBlocks = ctx.service(ManagedBlockService.class);

        Registration itemReg = items.registerProvider(new ItemProvider(), "aether");
        Registration blockReg = blocks.registerProvider(new BlockProvider(), "aether");
        Runnable bumpAll = () -> {
            items.bumpEpoch();
            blocks.bumpEpoch();
        };
        Registration lifecycleReg = SoftPluginBinder.bind(
                hostPlugin,
                PLUGIN_NAME,
                () -> attachBridges(hostPlugin, protection, managedBlocks, bumpAll),
                bumpAll
        );
        return ctx.scope().register(() -> {
            lifecycleReg.close();
            blockReg.close();
            itemReg.close();
        });
    }

    private static Registration attachBridges(
            Plugin hostPlugin,
            ProtectionService protection,
            ManagedBlockService managedBlocks,
            Runnable bumpAll
    ) {
        Listener reloadListener = new CraftEngineReloadBridge(firstReload -> {
            LOGGER.debug("CraftEngine reload detected (firstReload={})", firstReload);
            bumpAll.run();
        });
        Listener guardListener = new CraftEngineGuardBridge(protection, managedBlocks);
        hostPlugin.getServer().getPluginManager().registerEvents(reloadListener, hostPlugin);
        hostPlugin.getServer().getPluginManager().registerEvents(guardListener, hostPlugin);
        Registration antiGriefReg = AetherAntiGriefAdapter.install(hostPlugin, protection, managedBlocks);
        return () -> {
            antiGriefReg.close();
            HandlerList.unregisterAll(guardListener);
            HandlerList.unregisterAll(reloadListener);
        };
    }

    private static final class ItemProvider implements CustomItemProvider {
        @Override public String namespace() { return NAMESPACE; }
        @Override public List<String> aliases() { return List.of("ce"); }
        @Override public boolean isAvailable() { return SoftPluginBinder.isEnabled(PLUGIN_NAME); }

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
        @Override public boolean isAvailable() { return SoftPluginBinder.isEnabled(PLUGIN_NAME); }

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
        public boolean place(
                Location location, String localId, Map<String, String> properties, PlaceOptions options
        ) {
            return isAvailable() && Key.parseable(localId)
                    && CraftEngineBlockBridge.place(location, Key.key(localId), properties, options);
        }

        @Override
        public boolean remove(Block block, @Nullable Player player, RemoveOptions options) {
            return isAvailable() && CraftEngineBlockBridge.remove(block, player, options);
        }

        @Override
        public Set<String> knownBlockIds() {
            return isAvailable() ? CraftEngineBlockBridge.loadedBlockIds() : Set.of();
        }
    }
}
