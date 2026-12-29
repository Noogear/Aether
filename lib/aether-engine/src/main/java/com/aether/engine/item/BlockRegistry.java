package com.aether.engine.item;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.registry.AetherRegistry;
import com.aether.core.registry.AssetKey;
import com.aether.core.registry.RegistryHub;
import com.aether.core.registry.RegistryKey;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Pure, plugin-agnostic central registry for {@link CustomBlockProvider}s backed by
 * {@link AetherRegistry}. External integration bridges register providers cleanly.
 */
@ThreadSafe
public final class BlockRegistry implements AutoCloseable {

    public static final RegistryKey<CustomBlockProvider> PROVIDER_KEY =
            RegistryKey.of("aether:block_provider", CustomBlockProvider.class);

    private final AetherRegistry<CustomBlockProvider> providers;
    private final AtomicLong externalEpoch = new AtomicLong();

    public BlockRegistry() {
        this.providers = AetherRegistry.create("block_provider");
    }

    public BlockRegistry(RegistryHub hub) {
        Objects.requireNonNull(hub, "hub");
        this.providers = hub.getOrCreate(PROVIDER_KEY);
    }

    /** Attaches plugin-disable owner cleanup for this block registry. */
    public Registration attachOwnerCleanup(Plugin hostPlugin) {
        ContentOwnerWatcher watcher = new ContentOwnerWatcher(Objects.requireNonNull(hostPlugin, "hostPlugin"), this::unregisterOwner);
        watcher.install();
        return watcher::close;
    }

    public Registration registerProvider(CustomBlockProvider provider, String owner, int priority) {
        Objects.requireNonNull(provider, "provider");
        return providers.register(provider.namespace(), provider, owner, priority, provider.aliases());
    }

    public Registration registerProvider(CustomBlockProvider provider, String owner) {
        return registerProvider(provider, owner, AetherRegistry.DEFAULT_PRIORITY);
    }

    public int unregisterOwner(String owner) { return providers.unregisterOwner(owner); }
    public long epoch() { return providers.epoch() + externalEpoch.get(); }
    public long bumpEpoch() { return providers.epoch() + externalEpoch.incrementAndGet(); }

    public String normalizeId(String rawId) {
        return normalizeId(providers, rawId);
    }

    static String normalizeId(AetherRegistry<?> registry, String rawId) {
        String trimmed = Objects.requireNonNull(rawId, "rawId").strip();
        int sep = separator(trimmed);
        if (sep < 0) return trimmed.toLowerCase(Locale.ROOT);
        String prefix = trimmed.substring(0, sep).strip();
        String canonical = registry.primaryKeyOf(prefix);
        String local = trimmed.substring(sep + 1).strip().toLowerCase(Locale.ROOT);
        return (canonical != null ? canonical : prefix.toLowerCase(Locale.ROOT)) + ":" + local;
    }

    public boolean isCustomBlock(Block block) {
        return identify(Objects.requireNonNull(block, "block")) != null;
    }

    public @Nullable String identify(Block block) {
        Objects.requireNonNull(block, "block");
        CustomBlockProvider[] arr = providers.valuesArray(CustomBlockProvider[]::new);
        for (int i = 0, n = arr.length; i < n; i++) {
            CustomBlockProvider p = arr[i];
            if (!p.isAvailable()) continue;
            String localId = p.identifyBlock(block);
            if (localId != null && !localId.isBlank()) {
                return AssetKey.parse(p.namespace()).shortKey() + ":" + localId.strip().toLowerCase(Locale.ROOT);
            }
        }
        return null;
    }

    public @Nullable String identify(BlockData blockData) {
        Objects.requireNonNull(blockData, "blockData");
        CustomBlockProvider[] arr = providers.valuesArray(CustomBlockProvider[]::new);
        for (int i = 0, n = arr.length; i < n; i++) {
            CustomBlockProvider p = arr[i];
            if (!p.isAvailable()) continue;
            String localId = p.identifyBlockData(blockData);
            if (localId != null && !localId.isBlank()) {
                return AssetKey.parse(p.namespace()).shortKey() + ":" + localId.strip().toLowerCase(Locale.ROOT);
            }
        }
        return null;
    }

    public boolean matches(Block block, String customBlockId) {
        int sep = separator(customBlockId);
        if (sep < 0) return false;
        CustomBlockProvider p = findProvider(customBlockId, sep);
        if (p == null || !p.isAvailable()) return false;
        String actual = p.identifyBlock(block);
        return actual != null && actual.equalsIgnoreCase(customBlockId.substring(sep + 1).strip());
    }

    public @Nullable BlockData resolveBlockData(String customBlockId, Map<String, String> properties) {
        int sep = separator(customBlockId);
        if (sep < 0) return null;
        CustomBlockProvider p = findProvider(customBlockId, sep);
        if (p == null || !p.isAvailable()) return null;
        return p.resolveBlockData(customBlockId.substring(sep + 1).strip(), Objects.requireNonNull(properties, "properties"));
    }

    /** Resolves virtual custom block metadata (visual state, hardness, tool policy, break sound). */
    public CustomBlockProvider.@Nullable VirtualBlockSpec resolveVirtualBlock(
            String customBlockId, Map<String, String> properties
    ) {
        int sep = separator(customBlockId);
        if (sep < 0) return null;
        CustomBlockProvider p = findProvider(customBlockId, sep);
        if (p == null || !p.isAvailable()) return null;
        return p.resolveVirtualBlock(
                customBlockId.substring(sep + 1).strip(), Objects.requireNonNull(properties, "properties")
        );
    }

    /** Evaluates whether {@code tool} satisfies a registered custom block's tool requirements. */
    public boolean isCorrectTool(String customBlockId, Map<String, String> properties, ItemStack tool) {
        int sep = separator(customBlockId);
        if (sep < 0) return false;
        CustomBlockProvider p = findProvider(customBlockId, sep);
        if (p == null || !p.isAvailable()) return false;
        return p.isCorrectTool(
                customBlockId.substring(sep + 1).strip(),
                Objects.requireNonNull(properties, "properties"),
                Objects.requireNonNull(tool, "tool")
        );
    }

    /** Evaluates custom block drops inline without modifying world blocks. */
    public List<ItemStack> resolveDrops(
            String customBlockId, Map<String, String> properties,
            World world, int x, int y, int z, Player player, ItemStack tool
    ) {
        int sep = separator(customBlockId);
        if (sep < 0) return List.of();
        CustomBlockProvider p = findProvider(customBlockId, sep);
        if (p == null || !p.isAvailable()) return List.of();
        return p.resolveDrops(
                customBlockId.substring(sep + 1).strip(),
                Objects.requireNonNull(properties, "properties"),
                Objects.requireNonNull(world, "world"),
                x, y, z,
                Objects.requireNonNull(player, "player"),
                Objects.requireNonNull(tool, "tool")
        );
    }

    public boolean place(
            Location location, String customBlockId, Map<String, String> properties,
            CustomBlockProvider.PlaceOptions options
    ) {
        int sep = separator(customBlockId);
        if (sep < 0) return false;
        CustomBlockProvider p = findProvider(customBlockId, sep);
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
        CustomBlockProvider[] arr = providers.valuesArray(CustomBlockProvider[]::new);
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
        for (CustomBlockProvider p : providers.valuesArray(CustomBlockProvider[]::new)) {
            if (!p.isAvailable()) continue;
            Set<String> ids = p.knownBlockIds();
            if (!ids.isEmpty()) out.put(AssetKey.parse(p.namespace()).shortKey(), Collections.unmodifiableSet(ids));
        }
        return Collections.unmodifiableMap(out);
    }

    @Override
    public void close() { providers.clear(); }

    static int separator(String namespacedId) {
        if (namespacedId.isBlank()) return -1;
        int sep = namespacedId.indexOf(':');
        return (sep > 0 && sep < namespacedId.length() - 1) ? sep : -1;
    }

    private @Nullable CustomBlockProvider findProvider(String namespacedId, int sep) {
        return providers.find(namespacedId.substring(0, sep));
    }
}
