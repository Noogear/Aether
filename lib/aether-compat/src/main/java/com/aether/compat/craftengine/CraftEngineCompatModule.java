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
import com.aether.engine.ui.view.canvas.CanvasService;
import com.aether.engine.ui.hud.HudArbitrator;
import com.aether.gameplay.managedblock.ManagedBlockService;
import com.aether.gameplay.protection.ProtectionService;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.World;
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
        HudArbitrator hud = ctx.service(HudArbitrator.class);
        Plugin hostPlugin = ctx.hostPlugin();
        ItemRegistry items = ctx.service(ItemRegistry.class);
        BlockRegistry blocks = ctx.service(BlockRegistry.class);
        ProtectionService protection = ctx.service(ProtectionService.class);
        ManagedBlockService managedBlocks = ctx.service(ManagedBlockService.class);
        CanvasService canvas = ctx.findService(CanvasService.class);
        CraftEnginePackScanner scanner = new CraftEnginePackScanner();

        Registration itemReg = items.registerProvider(new ItemProvider(scanner), "aether");
        Registration blockReg = blocks.registerProvider(new BlockProvider(), "aether");
        Runnable bumpAll = () -> {
            items.bumpEpoch();
            blocks.bumpEpoch();
        };
        Registration lifecycleReg = SoftPluginBinder.bind(
                hostPlugin,
                PLUGIN_NAME,
                () -> attachBridges(hostPlugin, protection, managedBlocks, hud, canvas, scanner, bumpAll),
                () -> {
                    scanner.clear();
                    bumpAll.run();
                }
        );
        return () -> {
            lifecycleReg.close();
            scanner.clear();
            blockReg.close();
            itemReg.close();
        };
    }

    private static Registration attachBridges(
            Plugin hostPlugin,
            ProtectionService protection,
            ManagedBlockService managedBlocks,
            HudArbitrator hud,
            @Nullable CanvasService canvas,
            CraftEnginePackScanner scanner,
            Runnable bumpAll
    ) {
        CraftEngineCanvasBridge canvasBridge = CraftEngineCanvasBridge.attach(hostPlugin, canvas, scanner);
        Registration canvasReg = canvasBridge.registerProviders();
        Key denied = Key.key("aether", "craftengine_denied");
        Listener guardListener = new CraftEngineGuardBridge(protection, CraftEngineGuardBridge.breakChecker(managedBlocks),
                (player, reason) -> hud.setActionBar(player, denied, 60, reason, 1500L), firstReload -> {
            LOGGER.debug("CraftEngine reload detected (firstReload={})", firstReload);
            scanner.invalidateDynamicCaches();
            canvasBridge.invalidateCaches();
            bumpAll.run();
        });
        hostPlugin.getServer().getPluginManager().registerEvents(guardListener, hostPlugin);
        Registration antiGriefReg = AetherAntiGriefAdapter.install(hostPlugin, protection, managedBlocks);
        return () -> {
            antiGriefReg.close();
            HandlerList.unregisterAll(guardListener);
            canvasReg.close();
        };
    }

    private static final class ItemProvider implements CustomItemProvider {
        private final CraftEnginePackScanner scanner;

        ItemProvider(CraftEnginePackScanner scanner) {
            this.scanner = scanner;
        }

        @Override public String namespace() { return NAMESPACE; }
        @Override public List<String> aliases() { return List.of("ce"); }
        @Override public boolean isAvailable() { return SoftPluginBinder.isEnabled(PLUGIN_NAME); }

        @Override
        public @Nullable ItemStack buildItem(String localId, @Nullable Player viewer) {
            return CraftEngineItemBridge.buildItem(localId, viewer);
        }

        @Override
        public @Nullable String identifyItem(ItemStack stack) {
            Key key = CraftEngineItemBridge.customItemKey(stack);
            return key != null ? key.asString() : null;
        }

        @Override
        public @Nullable Component resolveSprite(String localId, @Nullable ItemStack stack) {
            return CraftEngineItemBridge.resolveSprite(localId, scanner);
        }

        @Override
        public @Nullable CraftingRemainder craftingRemainder(String localId) {
            return CraftEngineItemBridge.craftingRemainder(localId);
        }

        @Override
        public Set<String> knownItemIds() {
            return CraftEngineItemBridge.loadedItemIds();
        }
    }

    private static final class BlockProvider implements CustomBlockProvider {
        @Override public String namespace() { return NAMESPACE; }
        @Override public List<String> aliases() { return List.of("ce"); }
        @Override public boolean isAvailable() { return SoftPluginBinder.isEnabled(PLUGIN_NAME); }

        @Override
        public @Nullable String identifyBlock(Block block) {
            Key key = CraftEngineBlockBridge.customBlockId(block);
            return key != null ? key.asString() : null;
        }

        @Override
        public @Nullable String identifyBlockData(BlockData blockData) {
            Key key = CraftEngineBlockBridge.customBlockId(blockData);
            return key != null ? key.asString() : null;
        }

        @Override
        public @Nullable BlockData resolveBlockData(String localId, Map<String, String> properties) {
            if (!Key.parseable(localId)) return null;
            return CraftEngineBlockBridge.resolveBlockData(Key.key(localId), properties);
        }

        @Override
        public @Nullable VirtualBlockSpec resolveVirtualBlock(String localId, Map<String, String> properties) {
            if (!Key.parseable(localId)) return null;
            return CraftEngineBlockBridge.resolveVirtualBlock(Key.key(localId), properties);
        }

        @Override
        public boolean isCorrectTool(String localId, Map<String, String> properties, ItemStack tool) {
            return Key.parseable(localId) && CraftEngineBlockBridge.isCorrectTool(Key.key(localId), properties, tool);
        }

        @Override
        public List<ItemStack> resolveDrops(
                String localId, Map<String, String> properties,
                World world, int x, int y, int z, Player player, ItemStack tool
        ) {
            if (!Key.parseable(localId)) return List.of();
            return CraftEngineBlockBridge.resolveDrops(Key.key(localId), properties, world, x, y, z, player, tool);
        }

        @Override
        public boolean place(
                Location location, String localId, Map<String, String> properties, PlaceOptions options
        ) {
            return Key.parseable(localId)
                    && CraftEngineBlockBridge.place(location, Key.key(localId), properties, options);
        }

        @Override
        public boolean remove(Block block, @Nullable Player player, RemoveOptions options) {
            return CraftEngineBlockBridge.remove(block, player, options);
        }

        @Override
        public Set<String> knownBlockIds() {
            return CraftEngineBlockBridge.loadedBlockIds();
        }
    }
}
