package com.aether.engine.item;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.registry.TypeRegistry;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Pure, plugin-agnostic central registry for {@link CustomBlockProvider}s hosted in
 * {@code AetherServiceHub}. External integration bridges register providers cleanly.
 */
@ThreadSafe
public final class BlockRegistry implements AutoCloseable {

    private final NamespacedRouter<CustomBlockProvider> router = new NamespacedRouter<>(CustomBlockProvider[]::new);

    /** Attaches plugin-disable owner cleanup for this block registry. */
    public Registration attachOwnerCleanup(Plugin hostPlugin) {
        ContentOwnerWatcher watcher = new ContentOwnerWatcher(hostPlugin, this::unregisterOwner);
        watcher.install();
        return watcher::close;
    }

    public Registration registerProvider(CustomBlockProvider provider, String owner, int priority) {
        Objects.requireNonNull(provider, "provider");
        return router.register(provider.namespace(), provider.aliases(), provider, owner, priority);
    }

    public Registration registerProvider(CustomBlockProvider provider, String owner) {
        return registerProvider(provider, owner, TypeRegistry.DEFAULT_PRIORITY);
    }

    public int unregisterOwner(String owner) { return router.unregisterOwner(owner); }
    public long epoch() { return router.epoch(); }
    public long bumpEpoch() { return router.bumpEpoch(); }
    public String normalizeId(String rawId) { return router.normalizeId(rawId); }

    public boolean isCustomBlock(Block block) {
        return identify(Objects.requireNonNull(block, "block")) != null;
    }

    public @Nullable String identify(Block block) {
        Objects.requireNonNull(block, "block");
        CustomBlockProvider[] arr = router.activeProviders();
        for (int i = 0, n = arr.length; i < n; i++) {
            CustomBlockProvider p = arr[i];
            if (!p.isAvailable()) continue;
            String localId = p.identifyBlock(block);
            if (localId != null && !localId.isBlank()) {
                return TypeRegistry.normalizeKey(p.namespace()) + ":" + localId.strip().toLowerCase(Locale.ROOT);
            }
        }
        return null;
    }

    public @Nullable String identify(BlockData blockData) {
        Objects.requireNonNull(blockData, "blockData");
        CustomBlockProvider[] arr = router.activeProviders();
        for (int i = 0, n = arr.length; i < n; i++) {
            CustomBlockProvider p = arr[i];
            if (!p.isAvailable()) continue;
            String localId = p.identifyBlockData(blockData);
            if (localId != null && !localId.isBlank()) {
                return TypeRegistry.normalizeKey(p.namespace()) + ":" + localId.strip().toLowerCase(Locale.ROOT);
            }
        }
        return null;
    }

    public boolean matches(Block block, String customBlockId) {
        int sep = NamespacedRouter.separator(customBlockId);
        if (sep < 0) return false;
        CustomBlockProvider p = router.findProvider(customBlockId, sep);
        if (p == null || !p.isAvailable()) return false;
        String actual = p.identifyBlock(block);
        return actual != null && actual.equalsIgnoreCase(customBlockId.substring(sep + 1).strip());
    }

    public @Nullable BlockData resolveBlockData(String customBlockId, Map<String, String> properties) {
        int sep = NamespacedRouter.separator(customBlockId);
        if (sep < 0) return null;
        CustomBlockProvider p = router.findProvider(customBlockId, sep);
        if (p == null || !p.isAvailable()) return null;
        return p.resolveBlockData(customBlockId.substring(sep + 1).strip(), Objects.requireNonNull(properties, "properties"));
    }

    public boolean place(
            Location location, String customBlockId, Map<String, String> properties,
            CustomBlockProvider.PlaceOptions options
    ) {
        int sep = NamespacedRouter.separator(customBlockId);
        if (sep < 0) return false;
        CustomBlockProvider p = router.findProvider(customBlockId, sep);
        if (p == null || !p.isAvailable()) return false;
        return p.place(
                Objects.requireNonNull(location, "location"),
                customBlockId.substring(sep + 1).strip(),
                Objects.requireNonNull(properties, "properties"),
                Objects.requireNonNull(options, "options")
        );
    }

    public boolean remove(Block block, @Nullable Player player, CustomBlockProvider.RemoveOptions options) {
        Objects.requireNonNull(block, "block");
        Objects.requireNonNull(options, "options");
        CustomBlockProvider[] arr = router.activeProviders();
        for (int i = 0, n = arr.length; i < n; i++) {
            CustomBlockProvider p = arr[i];
            if (p.isAvailable() && p.identifyBlock(block) != null) {
                return p.remove(block, player, options);
            }
        }
        return false;
    }

    public Map<String, Set<String>> knownBlockIds() {
        Map<String, Set<String>> out = new LinkedHashMap<>();
        for (CustomBlockProvider p : router.activeProviders()) {
            if (!p.isAvailable()) continue;
            Set<String> ids = p.knownBlockIds();
            if (!ids.isEmpty()) out.put(TypeRegistry.normalizeKey(p.namespace()), Collections.unmodifiableSet(ids));
        }
        return Collections.unmodifiableMap(out);
    }

    @Override
    public void close() { router.clear(); }
}
