package com.aether.engine.item;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.runtime.ExternalHooks;
import net.kyori.adventure.key.Key;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Classloader-isolated soft integration binding CraftEngine 26.10 items, blocks, and reload
 * events into {@link ItemRegistry} and {@link BlockRegistry} (mirrors {@code PlaceholderApiHook}).
 * Never loads any CraftEngine class unless {@link ExternalHooks#CRAFT_ENGINE} is enabled.
 */
@ThreadSafe
public final class CraftEngineHook {

    public static final String NAMESPACE = "craftengine";

    private CraftEngineHook() {}

    /** Registers CraftEngine item/block providers and zero-reflection reload invalidation bound to {@code scope}. */
    public static Registration install(
            Plugin hostPlugin, ItemRegistry items, BlockRegistry blocks, ResourceScope scope
    ) {
        Objects.requireNonNull(hostPlugin, "hostPlugin");
        Objects.requireNonNull(items, "items");
        Objects.requireNonNull(blocks, "blocks");
        Objects.requireNonNull(scope, "scope");

        Registration itemReg = items.registerProvider(new ItemProvider(), "aether");
        Registration blockReg = blocks.registerProvider(new BlockProvider(), "aether");
        ReloadLifecycle lifecycle = new ReloadLifecycle(hostPlugin, items, blocks);
        lifecycle.install();

        return scope.register(() -> {
            lifecycle.close();
            blockReg.close();
            itemReg.close();
        });
    }

    private static final class ReloadLifecycle implements Listener, AutoCloseable {
        private final Plugin hostPlugin;
        private final ItemRegistry items;
        private final BlockRegistry blocks;
        private final AtomicReference<@Nullable Listener> reloadBridge = new AtomicReference<>();
        private final AtomicBoolean closed = new AtomicBoolean();

        ReloadLifecycle(Plugin hostPlugin, ItemRegistry items, BlockRegistry blocks) {
            this.hostPlugin = hostPlugin;
            this.items = items;
            this.blocks = blocks;
        }

        void install() {
            hostPlugin.getServer().getPluginManager().registerEvents(this, hostPlugin);
            if (ExternalHooks.CRAFT_ENGINE.isEnabled()) attachBridge();
        }

        @EventHandler(priority = EventPriority.MONITOR)
        public void onPluginEnable(PluginEnableEvent event) {
            if (!closed.get() && ExternalHooks.CRAFT_ENGINE.pluginName().equals(event.getPlugin().getName())) {
                attachBridge();
                bumpAll();
            }
        }

        @EventHandler(priority = EventPriority.MONITOR)
        public void onPluginDisable(PluginDisableEvent event) {
            if (closed.get()) return;
            Plugin disabled = event.getPlugin();
            if (disabled == hostPlugin) close();
            else if (ExternalHooks.CRAFT_ENGINE.pluginName().equals(disabled.getName())) {
                detachBridge();
                bumpAll();
            }
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) return;
            HandlerList.unregisterAll(this);
            detachBridge();
        }

        private void attachBridge() {
            Listener created = new CraftEngineReloadBridge(this::bumpAll);
            if (reloadBridge.compareAndSet(null, created)) {
                hostPlugin.getServer().getPluginManager().registerEvents(created, hostPlugin);
            }
        }

        private void detachBridge() {
            Listener active = reloadBridge.getAndSet(null);
            if (active != null) HandlerList.unregisterAll(active);
        }

        private void bumpAll() {
            if (closed.get()) return;
            items.bumpEpoch();
            blocks.bumpEpoch();
        }
    }

    private static final class ItemProvider implements CustomItemProvider {
        @Override public String namespace() { return NAMESPACE; }
        @Override public List<String> aliases() { return List.of("ce"); }
        @Override public boolean isAvailable() { return ExternalHooks.CRAFT_ENGINE.isEnabled(); }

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
        @Override public boolean isAvailable() { return ExternalHooks.CRAFT_ENGINE.isEnabled(); }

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
            if (!isAvailable()) return Set.of();
            Set<Key> keys = CraftEngineBlockBridge.loadedBlockIds();
            if (keys.isEmpty()) return Set.of();
            Set<String> out = new HashSet<>(keys.size());
            for (Key k : keys) out.add(k.asString());
            return Collections.unmodifiableSet(out);
        }
    }
}
