package com.aether.core.registry;

import org.jspecify.annotations.Nullable;

import java.util.Locale;
import java.util.Objects;

/**
 * Canonical namespaced identifier ({@code namespace:path}).
 * Defaults to {@link #DEFAULT_NAMESPACE} when no colon separator is supplied.
 */
public final class AssetKey implements Comparable<AssetKey> {

    public static final String DEFAULT_NAMESPACE = "aether";

    private final String namespace;
    private final String path;
    private final String canonical;

    private AssetKey(String namespace, String path) {
        this.namespace = namespace;
        this.path = path;
        this.canonical = namespace + ":" + path;
    }

    public static AssetKey of(String namespace, String path) {
        String ns = normalize(Objects.requireNonNull(namespace, "namespace"));
        String p = normalize(Objects.requireNonNull(path, "path"));
        if (!isValid(ns, false) || !isValid(p, true)) {
            throw new IllegalArgumentException("Invalid AssetKey: '" + namespace + ":" + path + "'");
        }
        return new AssetKey(ns, p);
    }

    public static AssetKey aether(String path) {
        return of(DEFAULT_NAMESPACE, path);
    }

    /** Parses {@code namespace:path} or bare {@code path} (defaulting to {@link #DEFAULT_NAMESPACE}). */
    public static AssetKey parse(String raw) {
        AssetKey key = tryParseNonNull(Objects.requireNonNull(raw, "raw"), DEFAULT_NAMESPACE);
        if (key == null) {
            throw new IllegalArgumentException("Invalid AssetKey: '" + raw + "'");
        }
        return key;
    }

    /** Parses {@code raw} without throwing, returning {@code null} when null, blank, or malformed. */
    public static @Nullable AssetKey tryParse(@Nullable String raw) {
        return raw == null ? null : tryParseNonNull(raw, DEFAULT_NAMESPACE);
    }

    /**
     * Parses {@code raw} without throwing, defaulting bare paths to {@code defaultNamespace}.
     * Returns {@code null} when {@code raw} is null, blank, or malformed.
     */
    public static @Nullable AssetKey tryParse(@Nullable String raw, String defaultNamespace) {
        String defNs = normalize(Objects.requireNonNull(defaultNamespace, "defaultNamespace"));
        if (!isValid(defNs, false)) {
            throw new IllegalArgumentException("Invalid default namespace: '" + defaultNamespace + "'");
        }
        return raw == null ? null : tryParseNonNull(raw, defNs);
    }

    private static @Nullable AssetKey tryParseNonNull(String raw, String defaultNamespace) {
        String norm = normalize(raw);
        if (norm.isEmpty()) return null;
        int colon = norm.indexOf(':');
        if (colon >= 0 && norm.indexOf(':', colon + 1) >= 0) return null;
        String ns = colon < 0 ? defaultNamespace : norm.substring(0, colon);
        String p = colon < 0 ? norm : norm.substring(colon + 1);
        return (isValid(ns, false) && isValid(p, true)) ? new AssetKey(ns, p) : null;
    }

    public String namespace() { return namespace; }
    public String path() { return path; }
    public String asString() { return canonical; }

    /** Returns {@link #path()} when under {@link #DEFAULT_NAMESPACE}, otherwise {@link #asString()}. */
    public String shortKey() {
        return DEFAULT_NAMESPACE.equals(namespace) ? path : canonical;
    }

    @Override
    public int compareTo(AssetKey other) { return canonical.compareTo(other.canonical); }

    @Override
    public boolean equals(@Nullable Object other) {
        return this == other || (other instanceof AssetKey key && canonical.equals(key.canonical));
    }

    @Override
    public int hashCode() { return canonical.hashCode(); }

    @Override
    public String toString() { return canonical; }

    private static String normalize(String raw) {
        return raw.strip().toLowerCase(Locale.ROOT);
    }

    private static boolean isValid(String value, boolean allowSlash) {
        if (value.isEmpty()) return false;
        for (int i = 0, n = value.length(); i < n; i++) {
            char c = value.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '-' || c == '.' || (allowSlash && c == '/');
            if (!ok) return false;
        }
        return true;
    }
}
