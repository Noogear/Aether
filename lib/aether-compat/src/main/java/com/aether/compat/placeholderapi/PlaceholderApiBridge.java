package com.aether.compat.placeholderapi;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.text.CompiledNamespace;
import com.aether.engine.text.PlaceholderBackend;
import com.aether.engine.text.PlaceholderService;
import me.clip.placeholderapi.PlaceholderAPI;
import me.clip.placeholderapi.PlaceholderAPIPlugin;
import me.clip.placeholderapi.events.ExpansionRegisterEvent;
import me.clip.placeholderapi.events.ExpansionUnregisterEvent;
import me.clip.placeholderapi.events.ExpansionsLoadedEvent;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import me.clip.placeholderapi.expansion.Relational;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Package-private bidirectional PlaceholderAPI bridge.
 * Pre-seeds loaded expansions, mirrors lifecycle events in a {@link ConcurrentHashMap},
 * and exports each {@link CompiledNamespace} as a persistent {@link PlaceholderExpansion}.
 */
@ThreadSafe
final class PlaceholderApiBridge implements PlaceholderBackend, Listener, AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(PlaceholderApiBridge.class);

    private final PlaceholderService service;
    private final ConcurrentHashMap<String, PlaceholderExpansion> inboundMirror = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ExportedExpansion> exported = new ConcurrentHashMap<>();
    private final AtomicLong generation = new AtomicLong(1L);
    private volatile boolean closed;

    private PlaceholderApiBridge(PlaceholderService service) {
        this.service = Objects.requireNonNull(service, "service");
    }

    static ResourceScope.Registration attach(Plugin owner, PlaceholderService service) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(service, "service");
        PlaceholderApiBridge bridge = new PlaceholderApiBridge(service);
        Bukkit.getPluginManager().registerEvents(bridge, owner);
        bridge.seedAll();
        service.setBackend(bridge);
        return bridge::close;
    }

    @Override public long generation() { return generation.get(); }

    @Override
    public @Nullable Object lookupHandle(String namespace, boolean relational) {
        if (closed || exported.containsKey(namespace)) return null;
        PlaceholderExpansion exp = inboundMirror.get(namespace);
        if (exp == null) return null;
        return (!relational || exp instanceof Relational) ? exp : null;
    }

    @Override
    public @Nullable String resolveWithHandle(Object handle, @Nullable OfflinePlayer player, String params) {
        if (closed) return null;
        PlaceholderExpansion expansion = (PlaceholderExpansion) handle;
        try {
            return expansion.onRequest(player, params);
        } catch (Exception ex) {
            LOGGER.warn("External PlaceholderAPI expansion threw during onRequest('{}')", params, ex);
            return null;
        }
    }

    @Override
    public @Nullable String resolveRelationalWithHandle(Object handle, Player first, Player second, String params) {
        if (closed) return null;
        Relational rel = (Relational) handle;
        try {
            return rel.onPlaceholderRequest(first, second, params);
        } catch (Exception ex) {
            LOGGER.warn("External PlaceholderAPI expansion threw during relational request('{}')", params, ex);
            return null;
        }
    }

    @Override
    public @Nullable String resolve(@Nullable OfflinePlayer player, String namespace, String params) {
        if (closed || exported.containsKey(namespace)) return null;
        PlaceholderExpansion exp = inboundMirror.get(namespace);
        if (exp != null) return resolveWithHandle(exp, player, params);
        String token = "%" + namespace + "_" + params + "%";
        String resolved = PlaceholderAPI.setPlaceholders(player, token);
        return token.equals(resolved) ? null : resolved;
    }

    @Override
    public @Nullable String resolveRelational(Player first, Player second, String namespace, String params) {
        if (closed || exported.containsKey(namespace)) return null;
        PlaceholderExpansion exp = inboundMirror.get(namespace);
        if (exp instanceof Relational) return resolveRelationalWithHandle(exp, first, second, params);
        String token = "%rel_" + namespace + "_" + params + "%";
        String resolved = PlaceholderAPI.setRelationalPlaceholders(first, second, token);
        return token.equals(resolved) ? null : resolved;
    }

    @Override
    public void onNamespaceRegistered(CompiledNamespace namespace) {
        if (closed) return;
        String id = namespace.namespace();
        ExportedExpansion next = new ExportedExpansion(namespace);
        ExportedExpansion prev = exported.put(id, next);
        if (prev != null && prev.isRegistered()) prev.unregister();
        inboundMirror.remove(id);
        generation.incrementAndGet();
        if (!next.register()) {
            LOGGER.warn("Failed registering PlaceholderAPI expansion for namespace '{}'", id);
        }
    }

    @Override
    public void onNamespaceUnregistered(String namespace) {
        ExportedExpansion removed = exported.remove(namespace);
        if (removed != null && removed.isRegistered()) removed.unregister();
        generation.incrementAndGet();
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onExpansionRegister(ExpansionRegisterEvent event) {
        mirrorExpansion(event.getExpansion());
        generation.incrementAndGet();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onExpansionUnregister(ExpansionUnregisterEvent event) {
        PlaceholderExpansion exp = event.getExpansion();
        if (exp == null || exp instanceof ExportedExpansion) return;
        String id = exp.getIdentifier();
        if (id != null && !id.isBlank()) {
            inboundMirror.remove(id.toLowerCase(Locale.ROOT), exp);
            generation.incrementAndGet();
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onExpansionsLoaded(ExpansionsLoadedEvent event) {
        if (closed) return;
        inboundMirror.clear();
        for (PlaceholderExpansion exp : event.getExpansions()) mirrorExpansion(exp);
        for (ExportedExpansion exp : exported.values()) {
            if (!exp.isRegistered()) exp.register();
        }
        generation.incrementAndGet();
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        HandlerList.unregisterAll(this);
        service.setBackend(null);
        for (ExportedExpansion exp : exported.values()) {
            if (exp.isRegistered()) exp.unregister();
        }
        exported.clear();
        inboundMirror.clear();
        generation.incrementAndGet();
    }

    private void seedAll() {
        PlaceholderAPIPlugin papi = PlaceholderAPIPlugin.getInstance();
        if (papi == null) return;
        Collection<PlaceholderExpansion> all = papi.getLocalExpansionManager().getExpansions();
        inboundMirror.clear();
        for (PlaceholderExpansion exp : all) mirrorExpansion(exp);
        generation.incrementAndGet();
    }

    private void mirrorExpansion(@Nullable PlaceholderExpansion exp) {
        if (exp == null || exp instanceof ExportedExpansion) return;
        String id = exp.getIdentifier();
        if (id != null && !id.isBlank()) {
            inboundMirror.put(id.toLowerCase(Locale.ROOT), exp);
        }
    }

    private static final class ExportedExpansion extends PlaceholderExpansion implements Relational {
        private final CompiledNamespace namespace;

        ExportedExpansion(CompiledNamespace namespace) {
            this.namespace = namespace;
        }

        @Override public String getIdentifier() { return namespace.namespace(); }
        @Override public String getAuthor() { return namespace.author(); }
        @Override public String getVersion() { return namespace.version(); }
        @Override public List<String> getPlaceholders() { return namespace.documentedPlaceholders(); }
        @Override public boolean persist() { return true; }
        @Override public boolean canRegister() { return true; }

        @Override
        public @Nullable String onRequest(@Nullable OfflinePlayer player, String params) {
            return namespace.resolve(player, params);
        }

        @Override
        public @Nullable String onPlaceholderRequest(Player first, Player second, String params) {
            return namespace.resolveRelational(first, second, params);
        }
    }
}
