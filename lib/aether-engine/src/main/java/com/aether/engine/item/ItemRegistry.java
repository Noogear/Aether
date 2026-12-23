package com.aether.engine.item;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.registry.TypeRegistry;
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

/**
 * Pure, plugin-agnostic central registry for {@link CustomItemProvider}s and shared named
 * {@link ItemSpec}s. Hosted in {@code AetherServiceHub}; short-circuits plain vanilla stacks in
 * O(1) via NMS empty component patches and tracks a monotonic {@link #epoch()} for prototype caching.
 */
@ThreadSafe
public final class ItemRegistry implements AutoCloseable {

    public static final String SPEC_NAMESPACE = "spec";

    private record PlainScanFlag(long epoch, boolean anyPlainMatcher) {}

    private final NamespacedRouter<CustomItemProvider> router = new NamespacedRouter<>(CustomItemProvider[]::new);
    private final TypeRegistry<ItemSpec> specs = new TypeRegistry<>();
    private volatile @Nullable PlainScanFlag plainFlag;

    private final java.util.Set<Runnable> watchers = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Called after an item provider or its content changes. */
    public Registration onContentChange(Runnable listener) {
        watchers.add(Objects.requireNonNull(listener));
        return () -> watchers.remove(listener);
    }

    private void changed() {
        plainFlag = null;
        for (Runnable watcher : watchers) {
            try {
                watcher.run();
            } catch (RuntimeException ex) {
                System.getLogger(ItemRegistry.class.getName()).log(System.Logger.Level.WARNING, "Item refresh failed", ex);
            }
        }
    }

    public ItemRegistry() {
        registerProvider(new SpecProvider(), "aether", -100);
    }

    /** Attaches plugin-disable owner cleanup for this item registry. */
    public Registration attachOwnerCleanup(Plugin hostPlugin) {
        ContentOwnerWatcher watcher = new ContentOwnerWatcher(hostPlugin, this::unregisterOwner);
        watcher.install();
        return watcher::close;
    }

    public Registration registerProvider(CustomItemProvider provider, String owner, int priority) {
        Objects.requireNonNull(provider, "provider");
        Registration reg = router.register(provider.namespace(), provider.aliases(), provider, owner, priority);
        return watch(reg);
    }

    private Registration watch(Registration reg) {
        changed();
        return () -> {
            reg.close();
            changed();
        };
    }

    public Registration registerProvider(CustomItemProvider provider, String owner) {
        return registerProvider(provider, owner, TypeRegistry.DEFAULT_PRIORITY);
    }

    /** Registers a reusable named {@link ItemSpec} (resolvable via {@link #findSpec} or {@code "spec:<id>"}). */
    public Registration registerSpec(String id, ItemSpec spec, String owner) {
        return watch(specs.register(id, Objects.requireNonNull(spec, "spec"), owner, TypeRegistry.DEFAULT_PRIORITY, List.of()));
    }

    public @Nullable ItemSpec findSpec(@Nullable String id) { return specs.find(id); }

    public int unregisterOwner(String owner) {
        int removed = router.unregisterOwner(owner) + specs.unregisterOwner(owner);
        if (removed > 0) changed();
        return removed;
    }

    /** Monotonic invalidation revision across providers, shared specs, and external reloads. */
    public long epoch() { return router.epoch() + specs.epoch(); }

    public long bumpEpoch() {
        long revision = router.bumpEpoch() + specs.epoch();
        changed();
        return revision;
    }

    public String normalizeId(String rawId) { return router.normalizeId(rawId); }
    public boolean hasProviderPrefix(@Nullable String customId) { return router.hasPrefix(customId); }

    private static final int MAX_SPEC_CHAIN_DEPTH = 8;

    public boolean isViewerIndependent(String customId) {
        return isViewerIndependent(customId, 0);
    }

    private boolean isViewerIndependent(String customId, int depth) {
        if (depth >= MAX_SPEC_CHAIN_DEPTH) return false;
        int sep = NamespacedRouter.separator(customId);
        if (sep < 0) return false;
        CustomItemProvider provider = router.findProvider(customId, sep);
        if (provider == null || !provider.isAvailable()) return false;
        String localId = customId.substring(sep + 1).strip();
        if (provider instanceof SpecProvider specProvider) {
            return specProvider.isViewerIndependent(localId, depth);
        }
        return provider.isViewerIndependent(localId);
    }

    /** Builds a custom item stack from {@code "<namespace>:<localId>"}, returning {@code null} if unknown. */
    public @Nullable ItemStack build(String customId, @Nullable Player viewer) {
        int sep = NamespacedRouter.separator(customId);
        if (sep < 0) return null;
        CustomItemProvider provider = router.findProvider(customId, sep);
        if (provider == null || !provider.isAvailable()) return null;
        return provider.buildItem(customId.substring(sep + 1).strip(), viewer);
    }

    /**
     * Identifies an {@link ItemStack} across active providers, returning {@code "<namespace>:<localId>"}
     * or {@code null}. Plain vanilla items short-circuit in O(1) with zero allocation.
     */
    @HotPath
    public @Nullable String identify(@Nullable ItemStack stack) {
        if (stack == null || stack.isEmpty()) return null;
        CustomItemProvider[] arr = router.activeProviders();
        if (arr.length == 0) return null;
        if (!hasPlainMatcher(arr) && NativeItemComponents.isPlainVanillaItem(stack)) return null;
        for (int i = 0, n = arr.length; i < n; i++) {
            CustomItemProvider provider = arr[i];
            if (!provider.isAvailable()) continue;
            String localId = provider.identifyItem(stack);
            if (localId != null && !localId.isBlank()) {
                return TypeRegistry.normalizeKey(provider.namespace()) + ":" + localId.strip().toLowerCase(Locale.ROOT);
            }
        }
        return null;
    }

    @HotPath
    public boolean matches(@Nullable ItemStack stack, String customId) {
        if (stack == null || stack.isEmpty()) return false;
        int sep = NamespacedRouter.separator(customId);
        if (sep < 0) return false;
        CustomItemProvider provider = router.findProvider(customId, sep);
        if (provider == null || !provider.isAvailable()) return false;
        if (!provider.matchesPlainItems() && NativeItemComponents.isPlainVanillaItem(stack)) return false;
        return provider.matchesItem(stack, customId.substring(sep + 1).strip());
    }

    public Map<String, Set<String>> knownItemIds() {
        Map<String, Set<String>> out = new LinkedHashMap<>();
        for (CustomItemProvider provider : router.activeProviders()) {
            if (!provider.isAvailable()) continue;
            Set<String> ids = provider.knownItemIds();
            if (!ids.isEmpty()) out.put(TypeRegistry.normalizeKey(provider.namespace()), Collections.unmodifiableSet(ids));
        }
        return Collections.unmodifiableMap(out);
    }

    @Override
    public void close() {
        watchers.clear();
        router.clear();
        specs.clear();
        plainFlag = null;
    }

    private boolean hasPlainMatcher(CustomItemProvider[] arr) {
        long rev = router.epoch();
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
            return nestedCustomId == null || ItemRegistry.this.isViewerIndependent(nestedCustomId, depth + 1);
        }

        @Override
        public @Nullable ItemStack buildItem(String localId, @Nullable Player viewer) {
            ItemSpec spec = specs.find(localId);
            return spec != null ? spec.build(ItemRegistry.this, null, viewer, null) : null;
        }

        @Override public @Nullable String identifyItem(ItemStack stack) { return null; }
        @Override public Set<String> knownItemIds() { return specs.primaryKeys(); }
    }
}
