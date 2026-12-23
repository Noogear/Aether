package com.aether.engine.text;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.Tag;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Shared placeholder hub across all Aether plugins: local {@link CompiledNamespace}
 * O(1) live routing, generation-stamped Handle Pinning, {@link PlaceholderEvalScope} per-frame
 * deduplication, and injection-safe Adventure {@link net.kyori.adventure.text.minimessage.MiniMessage} integration.
 */
@ThreadSafe
public final class PlaceholderService implements AutoCloseable {

    private record ExternalPin(PlaceholderBackend backend, Object rawHandle) {}
    private record DynamicBackendPin(PlaceholderBackend backend) {}

    private final ConcurrentHashMap<String, CompiledNamespace> localNamespaces = new ConcurrentHashMap<>();
    private final AtomicReference<@Nullable PlaceholderBackend> backendRef = new AtomicReference<>();
    private final Object backendSwitchLock = new Object();
    private final AtomicLong structureGeneration = new AtomicLong(1L);
    private final AtomicLong mutationEpoch = new AtomicLong(1L);
    private final Cache<String, CompiledPlaceholderTemplate> templateCache = Caffeine.newBuilder()
            .maximumSize(4_096)
            .build();
    private final Cache<String, CompiledRichText> richTextCache = Caffeine.newBuilder()
            .maximumSize(4_096)
            .build();

    /** Registers a {@link CompiledNamespace} and exports it automatically to any active external backend. */
    public ResourceScope.Registration registerNamespace(CompiledNamespace namespace) {
        return registerNamespace(namespace, true);
    }

    private final java.util.Set<String> privateNamespaces = ConcurrentHashMap.newKeySet();

    public ResourceScope.Registration registerNamespace(CompiledNamespace namespace, boolean export) {
        String ns = Objects.requireNonNull(namespace, "namespace").namespace();
        localNamespaces.put(ns, namespace);
        bumpStructure();
        PlaceholderBackend backend = backendRef.get();
        if (export) {
            privateNamespaces.remove(ns);
            if (backend != null) backend.onNamespaceRegistered(namespace);
        } else if (privateNamespaces.add(ns) && backend != null) {
            backend.onNamespaceUnregistered(ns);
        }
        return () -> unregisterNamespace(ns, namespace);
    }

    public void setExported(String ns, boolean export) {
        CompiledNamespace value = localNamespaces.get(ns);
        if (value == null) return;
        var backend = backendRef.get();
        if (privateNamespaces.contains(ns) != export) return;
        if (backend != null) {
            if (export) backend.onNamespaceRegistered(value);
            else backend.onNamespaceUnregistered(ns);
        }
        if (export) privateNamespaces.remove(ns);
        else privateNamespaces.add(ns);
    }

    public boolean unregisterNamespace(String namespace) {
        String ns = normalizeNamespace(namespace);
        if (localNamespaces.remove(ns) == null) return false;
        bumpStructure();
        PlaceholderBackend backend = backendRef.get();
        if (!privateNamespaces.remove(ns) && backend != null) backend.onNamespaceUnregistered(ns);
        return true;
    }

    private void unregisterNamespace(String ns, CompiledNamespace expected) {
        if (localNamespaces.remove(ns, expected)) {
            bumpStructure();
            PlaceholderBackend backend = backendRef.get();
            if (!privateNamespaces.remove(ns) && backend != null) backend.onNamespaceUnregistered(ns);
        }
    }

    /** Installs or clears the external {@link PlaceholderBackend}, syncing all registered local namespaces. */
    public void setBackend(@Nullable PlaceholderBackend backend) {
        PlaceholderBackend previous;
        synchronized (backendSwitchLock) {
            previous = backendRef.get();
            if (previous == backend) return;
            long prevGen = previous != null ? Math.max(0L, previous.generation()) : 0L;
            long delta = prevGen + 1L;
            structureGeneration.addAndGet(delta);
            mutationEpoch.addAndGet(delta);
            backendRef.set(backend);
        }
        if (previous != null) {
            for (String ns : localNamespaces.keySet()) previous.onNamespaceUnregistered(ns);
        }
        if (backend != null) {
            for (CompiledNamespace ns : localNamespaces.values()) {
                if (!privateNamespaces.contains(ns.namespace())) backend.onNamespaceRegistered(ns);
            }
        }
    }

    public boolean hasExternalBackend() { return backendRef.get() != null; }
    public boolean hasLocalNamespace(String namespace) { return localNamespaces.containsKey(normalizeNamespace(namespace)); }
    public Map<String, CompiledNamespace> localNamespacesSnapshot() { return Map.copyOf(localNamespaces); }

    /** Combined topology generation used to validate pinned token handles in O(1). */
    @HotPath
    public long generation() {
        PlaceholderBackend backend = backendRef.get();
        return structureGeneration.get() + (backend != null ? Math.max(0L, backend.generation()) : 0L);
    }

    /** Monotonic epoch ensuring active {@link PlaceholderEvalScope} frames bypass entries after mid-frame mutations. */
    @HotPath
    public long mutationEpoch() {
        PlaceholderBackend backend = backendRef.get();
        return mutationEpoch.get() + (backend != null ? Math.max(0L, backend.generation()) : 0L);
    }

    /** Advances {@link #mutationEpoch()} so any currently active {@link PlaceholderEvalScope} re-reads live state. */
    public void invalidateActiveFrame() { mutationEpoch.incrementAndGet(); }

    /** Resolves a single placeholder (frame-deduplicated when inside {@link PlaceholderEvalScope}). */
    @HotPath
    public @Nullable String resolve(@Nullable OfflinePlayer player, String namespace, String params) {
        String ns = CompiledNamespace.fastLower(Objects.requireNonNull(namespace, "namespace"));
        Objects.requireNonNull(params, "params");
        PlaceholderEvalScope scope = PlaceholderEvalScope.current();
        if (scope != null) {
            return scope.resolve(this, false, player, null, ns, params, () -> resolveDirect(player, ns, params));
        }
        return resolveDirect(player, ns, params);
    }

    /** Resolves a relational placeholder (frame-deduplicated when inside {@link PlaceholderEvalScope}). */
    @HotPath
    public @Nullable String resolveRelational(Player first, Player second, String namespace, String params) {
        Objects.requireNonNull(first, "first");
        Objects.requireNonNull(second, "second");
        String ns = CompiledNamespace.fastLower(Objects.requireNonNull(namespace, "namespace"));
        Objects.requireNonNull(params, "params");
        PlaceholderEvalScope scope = PlaceholderEvalScope.current();
        if (scope != null) {
            return scope.resolve(this, true, first, second, ns, params, () -> resolveRelationalDirect(first, second, ns, params));
        }
        return resolveRelationalDirect(first, second, ns, params);
    }

    @HotPath
    public CompiledPlaceholderTemplate compile(String template) {
        Objects.requireNonNull(template, "template");
        CompiledPlaceholderTemplate cached = templateCache.getIfPresent(template);
        if (cached != null) return cached;
        CompiledPlaceholderTemplate compiled = CompiledPlaceholderTemplate.compile(template);
        templateCache.put(template, compiled);
        return compiled;
    }

    @HotPath
    public CompiledRichText compileRichText(String miniMessageTemplate) {
        Objects.requireNonNull(miniMessageTemplate, "miniMessageTemplate");
        CompiledRichText cached = richTextCache.getIfPresent(miniMessageTemplate);
        if (cached != null) return cached;
        CompiledRichText compiled = CompiledRichText.compile(miniMessageTemplate);
        richTextCache.put(miniMessageTemplate, compiled);
        return compiled;
    }

    @HotPath
    public String format(String template, @Nullable OfflinePlayer primary, @Nullable Player viewer) {
        return compile(template).render(this, primary, viewer);
    }

    @HotPath
    public Component renderRich(String template, @Nullable OfflinePlayer primary, @Nullable Player viewer) {
        return compileRichText(template).render(this, primary, viewer);
    }

    /** Builds an injection-safe MiniMessage {@link TagResolver} supporting {@code <papi:ns_params>}. */
    public TagResolver tagResolver(@Nullable OfflinePlayer primary, @Nullable Player viewer) {
        return TagResolver.resolver("papi", (args, ctx) -> {
            if (!args.hasNext()) return Tag.inserting(Component.empty());
            StringBuilder body = new StringBuilder(args.pop().value());
            while (args.hasNext()) body.append(':').append(args.pop().value());
            String tokenBody = body.toString();
            CompiledPlaceholderTemplate.CompiledToken token =
                    CompiledPlaceholderTemplate.parseToken(tokenBody, "%" + tokenBody + "%");
            if (token == null) return Tag.inserting(Component.empty());
            String resolved = token.evaluate(this, primary, viewer);
            return Tag.inserting(LegacyTextConverter.toSafeComponent(resolved != null ? resolved : token.fallback()));
        });
    }

    @Nullable Object lookupPinHandle(String namespace, String params, boolean relational) {
        CompiledNamespace local = localNamespaces.get(namespace);
        if (local != null) {
            CompiledNamespace.Route route = local.lookupStaticRoute(params, relational);
            return route != null ? route : local;
        }
        PlaceholderBackend backend = backendRef.get();
        if (backend == null) return null;
        if (backend.generation() <= 0L) return new DynamicBackendPin(backend);
        Object raw = backend.lookupHandle(namespace, relational);
        return raw != null ? new ExternalPin(backend, raw) : null;
    }

    @Nullable String invokePinned(
            Object handle, boolean relational, @Nullable OfflinePlayer primary, @Nullable Player viewer,
            String namespace, String params
    ) {
        return switch (handle) {
            case CompiledNamespace.Route route -> route.invoke(primary, viewer, params);
            case CompiledNamespace ns -> invokeLocal(ns, relational, primary, viewer, params);
            case ExternalPin ext -> invokeExternal(ext, relational, primary, viewer, params);
            case DynamicBackendPin dyn -> invokeDynamic(dyn.backend(), relational, primary, viewer, namespace, params);
            default -> null;
        };
    }

    @Override
    public void close() {
        setBackend(null);
        privateNamespaces.clear();
        localNamespaces.clear();
        templateCache.invalidateAll();
        richTextCache.invalidateAll();
    }

    private static @Nullable String invokeLocal(
            CompiledNamespace ns, boolean relational, @Nullable OfflinePlayer primary, @Nullable Player viewer, String params
    ) {
        if (!relational) return ns.resolve(primary, params);
        return (primary instanceof Player p && viewer != null) ? ns.resolveRelational(p, viewer, params) : null;
    }

    private static @Nullable String invokeExternal(
            ExternalPin ext, boolean relational, @Nullable OfflinePlayer primary, @Nullable Player viewer, String params
    ) {
        if (!relational) return ext.backend().resolveWithHandle(ext.rawHandle(), primary, params);
        return (primary instanceof Player p && viewer != null)
                ? ext.backend().resolveRelationalWithHandle(ext.rawHandle(), p, viewer, params) : null;
    }

    private static @Nullable String invokeDynamic(
            PlaceholderBackend backend, boolean relational, @Nullable OfflinePlayer primary,
            @Nullable Player viewer, String ns, String params
    ) {
        if (!relational) return backend.resolve(primary, ns, params);
        return (primary instanceof Player p && viewer != null) ? backend.resolveRelational(p, viewer, ns, params) : null;
    }

    private @Nullable String resolveDirect(@Nullable OfflinePlayer player, String ns, String params) {
        CompiledNamespace local = localNamespaces.get(ns);
        if (local != null) return local.resolve(player, params);
        PlaceholderBackend backend = backendRef.get();
        return backend != null ? backend.resolve(player, ns, params) : null;
    }

    private @Nullable String resolveRelationalDirect(Player first, Player second, String ns, String params) {
        CompiledNamespace local = localNamespaces.get(ns);
        if (local != null) return local.resolveRelational(first, second, params);
        PlaceholderBackend backend = backendRef.get();
        return backend != null ? backend.resolveRelational(first, second, ns, params) : null;
    }

    private void bumpStructure() {
        structureGeneration.incrementAndGet();
        mutationEpoch.incrementAndGet();
    }

    private static String normalizeNamespace(String raw) {
        String norm = Objects.requireNonNull(raw, "namespace").strip().toLowerCase(Locale.ROOT);
        if (norm.isEmpty()) throw new IllegalArgumentException("Placeholder namespace cannot be blank");
        return norm;
    }
}
