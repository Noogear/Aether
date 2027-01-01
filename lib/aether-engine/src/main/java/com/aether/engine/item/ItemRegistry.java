package com.aether.engine.item;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.registry.AetherRegistry;
import com.aether.core.registry.AssetKey;
import com.aether.core.registry.Holder;
import com.aether.core.registry.RegistryHub;
import com.aether.core.registry.RegistryKey;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.text.SpriteRef;
import com.aether.engine.text.TextParams;
import com.aether.engine.text.VanillaSpriteTable;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Pure, plugin-agnostic central registry for {@link CustomItemProvider}s and shared named
 * {@link ItemSpec}s backed by {@link AetherRegistry}. Short-circuits plain vanilla stacks
 * via NMS empty component patches and exposes rebindable {@link Holder} handles
 * for named specs.
 */
@ThreadSafe
public final class ItemRegistry implements AutoCloseable {

    public static final String SPEC_NAMESPACE = "spec";
    public static final RegistryKey<CustomItemProvider> PROVIDER_KEY =
            RegistryKey.of("aether:item_provider", CustomItemProvider.class);
    public static final RegistryKey<ItemSpec> SPEC_KEY =
            RegistryKey.of("aether:item_spec", ItemSpec.class);
    private static final Logger LOG = LoggerFactory.getLogger(ItemRegistry.class);
    private static final int MAX_SPEC_CHAIN_DEPTH = 8;

    private record PlainScanFlag(long epoch, boolean anyPlainMatcher) {}

    private final AetherRegistry<CustomItemProvider> providers;
    private final AetherRegistry<ItemSpec> specs;
    private final AtomicLong externalEpoch = new AtomicLong();
    private volatile @Nullable PlainScanFlag plainFlag;
    private final Set<Runnable> watchers = ConcurrentHashMap.newKeySet();

    public ItemRegistry() {
        this.providers = AetherRegistry.create("item_provider");
        this.specs = AetherRegistry.create("item_spec");
        registerProvider(new SpecProvider(), "aether", -100);
    }

    public ItemRegistry(RegistryHub hub) {
        Objects.requireNonNull(hub, "hub");
        this.providers = hub.getOrCreate(PROVIDER_KEY);
        this.specs = hub.getOrCreate(SPEC_KEY);
        registerProvider(new SpecProvider(), "aether", -100);
    }

    /** Called after an item provider or its content changes. */
    public Registration onContentChange(Runnable listener) {
        watchers.add(Objects.requireNonNull(listener));
        return () -> watchers.remove(listener);
    }

    /** Attaches plugin-disable owner cleanup for this item registry. */
    public Registration attachOwnerCleanup(Plugin hostPlugin) {
        ContentOwnerWatcher watcher = new ContentOwnerWatcher(Objects.requireNonNull(hostPlugin, "hostPlugin"), this::unregisterOwner);
        watcher.install();
        return watcher::close;
    }

    public Registration registerProvider(CustomItemProvider provider, String owner, int priority) {
        Objects.requireNonNull(provider, "provider");
        Registration reg = providers.register(provider.namespace(), provider, owner, priority, provider.aliases());
        return watch(reg);
    }

    public Registration registerProvider(CustomItemProvider provider, String owner) {
        return registerProvider(provider, owner, AetherRegistry.DEFAULT_PRIORITY);
    }

    /** Registers a reusable named {@link ItemSpec} (resolvable via {@link #findSpec} or {@code "spec:<id>"}). */
    public Registration registerSpec(String id, ItemSpec spec, String owner) {
        return watch(specs.register(id, Objects.requireNonNull(spec, "spec"), owner, AetherRegistry.DEFAULT_PRIORITY, List.of()));
    }

    public @Nullable ItemSpec findSpec(String id) {
        return specs.find(Objects.requireNonNull(id, "id"));
    }

    /** Returns or allocates a stable rebindable {@link Holder} for {@code id}. */
    public Holder<ItemSpec> specHolder(String id) { return specs.holder(id); }

    public int unregisterOwner(String owner) {
        int removed = providers.unregisterOwner(owner) + specs.unregisterOwner(owner);
        if (removed > 0) changed();
        return removed;
    }

    /** Monotonic invalidation revision across external providers only (excludes named specs). */
    public long providerEpoch() { return providers.epoch() + externalEpoch.get(); }

    /** Monotonic invalidation revision across providers, shared specs, and external reloads. */
    public long epoch() { return providers.epoch() + specs.epoch() + externalEpoch.get(); }

    public long bumpEpoch() {
        long revision = providers.epoch() + specs.epoch() + externalEpoch.incrementAndGet();
        changed();
        return revision;
    }

    public String normalizeId(String rawId) {
        return BlockRegistry.normalizeId(providers, rawId);
    }

    public boolean hasProviderPrefix(String customId) {
        Objects.requireNonNull(customId, "customId");
        int sep = BlockRegistry.separator(customId);
        return sep >= 0 && providers.contains(customId.substring(0, sep));
    }

    public boolean isViewerIndependent(String customId) {
        int sep = BlockRegistry.separator(customId);
        if (sep < 0) return false;
        CustomItemProvider provider = findProvider(customId, sep);
        if (provider == null || !provider.isAvailable()) return false;
        String localId = customId.substring(sep + 1).strip();
        if (provider instanceof SpecProvider specProvider) {
            return specProvider.isViewerIndependent(localId, 0);
        }
        return provider.isViewerIndependent(localId);
    }

    boolean isViewerIndependentCanonical(String customId) {
        return isViewerIndependentCanonical(customId, 0);
    }

    private boolean isViewerIndependentCanonical(String customId, int depth) {
        if (depth >= MAX_SPEC_CHAIN_DEPTH) return false;
        int sep = BlockRegistry.separator(customId);
        if (sep < 0) return false;
        CustomItemProvider provider = findProvider(customId, sep);
        if (provider == null || !provider.isAvailable()) return false;
        String localId = customId.substring(sep + 1);
        if (provider instanceof SpecProvider specProvider) {
            return specProvider.isViewerIndependent(localId, depth);
        }
        return provider.isViewerIndependent(localId);
    }

    /** Builds a custom item stack from {@code "<namespace>:<localId>"}, returning {@code null} if unknown. */
    public @Nullable ItemStack build(String customId, @Nullable Player viewer) {
        int sep = BlockRegistry.separator(customId);
        if (sep < 0) return null;
        CustomItemProvider provider = findProvider(customId, sep);
        if (provider == null || !provider.isAvailable()) return null;
        return provider.buildItem(customId.substring(sep + 1).strip(), viewer);
    }

    public CustomItemProvider.@Nullable CraftingRemainder craftingRemainder(String customId) {
        int sep = BlockRegistry.separator(customId);
        if (sep < 0) return null;
        var provider = findProvider(customId, sep);
        return provider == null || !provider.isAvailable() ? null : provider.craftingRemainder(customId.substring(sep + 1));
    }

    /** Resolves an inline icon {@link Component} from the provider owning {@code customId}, or {@code null}. */
    public @Nullable Component resolveSprite(String customId, @Nullable ItemStack stack) {
        return resolveSpriteDepth(customId, stack, 0);
    }

    private @Nullable Component resolveSpriteDepth(String customId, @Nullable ItemStack stack, int depth) {
        if (depth >= MAX_SPEC_CHAIN_DEPTH) return null;
        int sep = BlockRegistry.separator(customId);
        if (sep < 0) return null;
        CustomItemProvider provider = findProvider(customId, sep);
        if (provider == null || !provider.isAvailable()) return null;
        String localId = customId.substring(sep + 1).strip();
        if (provider instanceof SpecProvider specProvider) {
            return specProvider.resolveSpriteDepth(localId, stack, depth);
        }
        return provider.resolveSprite(localId, stack);
    }

    /**
     * Identifies an {@link ItemStack} across active providers, returning {@code "<namespace>:<localId>"}
     * or {@code null}. Plain vanilla items short-circuit directly.
     */
    @HotPath
    public @Nullable String identify(@Nullable ItemStack stack) {
        if (stack == null || stack.isEmpty()) return null;
        CustomItemProvider[] arr = providers.valuesArray(CustomItemProvider[]::new);
        if (arr.length == 0) return null;
        if (!hasPlainMatcher(arr) && NativeItemComponents.isPlainVanillaItem(stack)) return null;
        for (int i = 0, n = arr.length; i < n; i++) {
            CustomItemProvider provider = arr[i];
            if (!provider.isAvailable()) continue;
            String localId = provider.identifyItem(stack);
            if (localId != null && !localId.isBlank()) {
                return AssetKey.parse(provider.namespace()).shortKey() + ":" + localId.strip().toLowerCase(Locale.ROOT);
            }
        }
        return null;
    }

    @HotPath
    public boolean matches(@Nullable ItemStack stack, String customId) {
        if (stack == null || stack.isEmpty()) return false;
        int sep = BlockRegistry.separator(customId);
        if (sep < 0) return false;
        CustomItemProvider provider = findProvider(customId, sep);
        if (provider == null || !provider.isAvailable()) return false;
        if (!provider.matchesPlainItems() && NativeItemComponents.isPlainVanillaItem(stack)) return false;
        return provider.matchesItem(stack, customId.substring(sep + 1).strip());
    }

    public Map<String, Set<String>> knownItemIds() {
        Map<String, Set<String>> out = new LinkedHashMap<>();
        for (CustomItemProvider provider : providers.valuesArray(CustomItemProvider[]::new)) {
            if (!provider.isAvailable()) continue;
            Set<String> ids = provider.knownItemIds();
            if (!ids.isEmpty()) out.put(AssetKey.parse(provider.namespace()).shortKey(), Collections.unmodifiableSet(ids));
        }
        return Collections.unmodifiableMap(out);
    }

    @Override
    public void close() {
        watchers.clear();
        providers.clear();
        specs.clear();
        plainFlag = null;
    }

    private Registration watch(Registration reg) {
        changed();
        return () -> {
            reg.close();
            changed();
        };
    }

    private void changed() {
        plainFlag = null;
        for (Runnable watcher : watchers) {
            try {
                watcher.run();
            } catch (RuntimeException ex) {
                LOG.warn("Item refresh failed", ex);
            }
        }
    }

    private @Nullable CustomItemProvider findProvider(String namespacedId, int sep) {
        return providers.find(namespacedId.substring(0, sep));
    }

    private boolean hasPlainMatcher(CustomItemProvider[] arr) {
        long rev = providers.epoch();
        PlainScanFlag cached = plainFlag;
        if (cached != null && cached.epoch() == rev) return cached.anyPlainMatcher();
        boolean plain = false;
        for (int i = 0, n = arr.length; i < n; i++) {
            if (arr[i].matchesPlainItems()) {
                plain = true;
                break;
            }
        }
        plainFlag = new PlainScanFlag(rev, plain);
        return plain;
    }

    private final class SpecProvider implements CustomItemProvider {
        @Override public String namespace() { return SPEC_NAMESPACE; }

        @Override
        public boolean isViewerIndependent(String localId) {
            return isViewerIndependent(localId, 0);
        }

        private boolean isViewerIndependent(String localId, int depth) {
            ItemSpec spec = specs.find(localId);
            if (spec == null || spec.text().isDynamic()) return false;
            String nestedCustomId = spec.customItemId();
            return nestedCustomId == null || ItemRegistry.this.isViewerIndependentCanonical(nestedCustomId, depth + 1);
        }

        @Override
        public @Nullable ItemStack buildItem(String localId, @Nullable Player viewer) {
            Holder<ItemSpec> ref = specs.findHolder(localId);
            return ref != null ? ItemSpec.build(ref, ItemRegistry.this, null, viewer, null) : null;
        }

        @Override
        public @Nullable Component resolveSprite(String localId, @Nullable ItemStack stack) {
            return resolveSpriteDepth(localId, stack, 0);
        }

        private @Nullable Component resolveSpriteDepth(String localId, @Nullable ItemStack stack, int depth) {
            ItemSpec spec = specs.find(localId);
            if (spec == null) return null;
            String nestedId = spec.customItemId();
            if (nestedId != null) {
                Component nested = ItemRegistry.this.resolveSpriteDepth(nestedId, stack, depth + 1);
                if (nested != null) return nested;
            }
            return VanillaSpriteTable.resolveComponent(spec.material());
        }

        @Override public @Nullable String identifyItem(ItemStack stack) { return null; }
        @Override public Set<String> knownItemIds() { return specs.primaryKeyPaths(); }
    }
}
