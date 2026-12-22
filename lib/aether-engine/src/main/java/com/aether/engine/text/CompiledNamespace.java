package com.aether.engine.text;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;

/**
 * Compiled, immutable-routing placeholder namespace for an Aether plugin with O(1) exact routes,
 * longest-prefix routes, relational routes, fallback resolver, and directly pinnable {@link Route}
 * handles. Evaluates live domain memory directly with zero redundant cache layer (zero staleness).
 */
@ThreadSafe
public final class CompiledNamespace {

    /** Resolver for an exact placeholder route taking an optional player subject. */
    @FunctionalInterface public interface ValueResolver { @Nullable String resolve(@Nullable OfflinePlayer player); }

    /** Resolver for a prefix-matched placeholder route receiving the unmatched suffix parameter. */
    @FunctionalInterface public interface ParamValueResolver { @Nullable String resolve(@Nullable OfflinePlayer player, String suffix); }

    /** Resolver for a relational placeholder route comparing two online players. */
    @FunctionalInterface public interface RelationalValueResolver { @Nullable String resolve(Player first, Player second); }

    /** Direct-invoke compiled route handle pinned inside {@link CompiledPlaceholderTemplate.CompiledToken}. */
    interface Route {
        @Nullable String invoke(@Nullable OfflinePlayer player, @Nullable Player viewer, String rawParams);
    }

    private record PrefixRoute(String prefix, ParamValueResolver resolver) {}

    private final String namespace;
    private final String author;
    private final String version;
    private final Map<String, Route> exactRoutes;
    private final Map<String, Route> relationalRoutes;
    private final PrefixRoute[] prefixRoutes;
    private final @Nullable BiFunction<@Nullable OfflinePlayer, String, @Nullable String> fallbackResolver;
    private final List<String> documentedPlaceholders;

    private CompiledNamespace(Builder b) {
        this.namespace = b.namespace;
        this.author = b.author;
        this.version = b.version;
        this.fallbackResolver = b.fallbackResolver;
        Set<String> docs = new LinkedHashSet<>();

        Map<String, Route> exactMap = new HashMap<>(b.exactDefs.size());
        for (var entry : b.exactDefs.entrySet()) {
            ValueResolver r = entry.getValue();
            exactMap.put(entry.getKey(), (player, viewer, ignored) -> r.resolve(player));
            docs.add("%" + namespace + "_" + entry.getKey() + "%");
        }
        Map<String, Route> relMap = new HashMap<>(b.relDefs.size());
        for (var entry : b.relDefs.entrySet()) {
            RelationalValueResolver r = entry.getValue();
            relMap.put(entry.getKey(), (player, viewer, ignored) ->
                    (player instanceof Player p && viewer != null) ? r.resolve(p, viewer) : null);
            docs.add("%rel_" + namespace + "_" + entry.getKey() + "%");
        }
        List<PrefixRoute> sorted = new ArrayList<>(b.prefixDefs);
        sorted.sort(Comparator.comparingInt((PrefixRoute p) -> p.prefix().length()).reversed()
                .thenComparing(PrefixRoute::prefix));
        for (PrefixRoute p : sorted) docs.add("%" + namespace + "_" + p.prefix() + "<arg>%");

        this.exactRoutes = Map.copyOf(exactMap);
        this.relationalRoutes = Map.copyOf(relMap);
        this.prefixRoutes = sorted.toArray(PrefixRoute[]::new);
        this.documentedPlaceholders = List.copyOf(docs);
    }

    public static Builder builder(String namespace) { return new Builder(namespace); }

    public String namespace() { return namespace; }
    public String author() { return author; }
    public String version() { return version; }
    public List<String> documentedPlaceholders() { return documentedPlaceholders; }

    /** Resolves {@code %<namespace>_<params>%} via O(1) exact route, longest-prefix route, or fallback. */
    @HotPath
    public @Nullable String resolve(@Nullable OfflinePlayer player, String params) {
        String norm = fastLower(params);
        Route exact = exactRoutes.get(norm);
        if (exact != null) return exact.invoke(player, null, norm);
        for (int i = 0; i < prefixRoutes.length; i++) {
            PrefixRoute p = prefixRoutes[i];
            if (norm.startsWith(p.prefix())) return p.resolver().resolve(player, norm.substring(p.prefix().length()));
        }
        return fallbackResolver != null ? fallbackResolver.apply(player, params) : null;
    }

    /** Resolves {@code %rel_<namespace>_<params>%} via O(1) relational route. */
    @HotPath
    public @Nullable String resolveRelational(Player first, Player second, String params) {
        Route slot = relationalRoutes.get(fastLower(params));
        return slot != null ? slot.invoke(first, second, params) : null;
    }

    /** Looks up a direct pinnable {@link Route} for static params (zero map lookup on subsequent hot calls). */
    @Nullable Route lookupStaticRoute(String params, boolean relational) {
        String norm = fastLower(params);
        if (relational) return relationalRoutes.get(norm);
        Route exact = exactRoutes.get(norm);
        if (exact != null) return exact;
        for (int i = 0; i < prefixRoutes.length; i++) {
            PrefixRoute p = prefixRoutes[i];
            if (norm.startsWith(p.prefix())) {
                String suffix = norm.substring(p.prefix().length());
                return (player, viewer, ignored) -> p.resolver().resolve(player, suffix);
            }
        }
        return null;
    }

    static String fastLower(String input) {
        for (int i = 0, n = input.length(); i < n; i++) {
            char c = input.charAt(i);
            if ((c >= 'A' && c <= 'Z') || c > 127) return input.toLowerCase(Locale.ROOT);
        }
        return input;
    }

    /** Fluent builder for registering exact, prefix, relational, and fallback placeholder routes. */
    public static final class Builder {
        private final String namespace;
        private String author = "Aether";
        private String version = "3.0";
        private final Map<String, ValueResolver> exactDefs = new HashMap<>();
        private final Map<String, RelationalValueResolver> relDefs = new HashMap<>();
        private final List<PrefixRoute> prefixDefs = new ArrayList<>();
        private @Nullable BiFunction<@Nullable OfflinePlayer, String, @Nullable String> fallbackResolver;

        private Builder(String namespace) {
            String norm = Objects.requireNonNull(namespace, "namespace").strip().toLowerCase(Locale.ROOT);
            if (norm.isEmpty()) throw new IllegalArgumentException("Namespace cannot be blank");
            this.namespace = norm;
        }

        public Builder author(String author) { this.author = Objects.requireNonNull(author, "author"); return this; }
        public Builder version(String version) { this.version = Objects.requireNonNull(version, "version"); return this; }

        public Builder exact(String key, ValueResolver resolver) {
            exactDefs.put(normalizeKey(key), Objects.requireNonNull(resolver, "resolver"));
            return this;
        }

        public Builder prefix(String prefix, ParamValueResolver resolver) {
            prefixDefs.add(new PrefixRoute(normalizeKey(prefix), Objects.requireNonNull(resolver, "resolver")));
            return this;
        }

        public Builder relational(String key, RelationalValueResolver resolver) {
            relDefs.put(normalizeKey(key), Objects.requireNonNull(resolver, "resolver"));
            return this;
        }

        public Builder fallback(BiFunction<@Nullable OfflinePlayer, String, @Nullable String> resolver) {
            this.fallbackResolver = Objects.requireNonNull(resolver, "resolver");
            return this;
        }

        public CompiledNamespace build() { return new CompiledNamespace(this); }

        private static String normalizeKey(String key) {
            String norm = Objects.requireNonNull(key, "key").strip().toLowerCase(Locale.ROOT);
            if (norm.isEmpty()) throw new IllegalArgumentException("Placeholder route key cannot be blank");
            return norm;
        }
    }
}
