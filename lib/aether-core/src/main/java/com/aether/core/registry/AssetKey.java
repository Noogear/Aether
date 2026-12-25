package com.aether.core.registry;

import org.jspecify.annotations.Nullable;

import java.util.Locale;
import java.util.Objects;

/**
 * Canonical namespaced identifier ({@code namespace:path}) with precomputed hash and string form.
 * Defaults to {@link #DEFAULT_NAMESPACE} when no colon separator is supplied.
 */
public final class AssetKey implements Comparable<AssetKey> {

    public static final String DEFAULT_NAMESPACE = "aether";

    private final String namespace;
    private final String path;
    private final String canonical;
    private final int cachedHash;

    private AssetKey(String namespace, String path) {
        this.namespace = validateNamespace(namespace);
        this.path = validatePath(path);
        this.canonical = this.namespace + ":" + this.path;
        this.cachedHash = this.canonical.hashCode();
    }

    public static AssetKey of(String namespace, String path) {
        Objects.requireNonNull(namespace, "namespace");
        Objects.requireNonNull(path, "path");
        return new AssetKey(normalizeSegment(namespace), normalizeSegment(path));
    }

    public static AssetKey aether(String path) {
        Objects.requireNonNull(path, "path");
        return new AssetKey(DEFAULT_NAMESPACE, normalizeSegment(path));
    }

    /** Parses {@code namespace:path} or bare {@code path} (defaulting to {@link #DEFAULT_NAMESPACE}). */
    public static AssetKey parse(String raw) {
        Objects.requireNonNull(raw, "raw");
        String normalized = normalizeSegment(raw);
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("AssetKey must not be blank");
        }
        int colon = normalized.indexOf(':');
        if (colon < 0) {
            return new AssetKey(DEFAULT_NAMESPACE, normalized);
        }
        if (normalized.indexOf(':', colon + 1) >= 0) {
            throw new IllegalArgumentException("AssetKey must contain at most one ':': " + raw);
        }
        return new AssetKey(normalized.substring(0, colon), normalized.substring(colon + 1));
    }

    /** Parses {@code raw} without throwing, returning {@code null} when null, blank, or malformed. */
    public static @Nullable AssetKey tryParse(@Nullable String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = normalizeSegment(raw);
        if (normalized.isEmpty()) {
            return null;
        }
        int colon = normalized.indexOf(':');
        String ns = colon < 0 ? DEFAULT_NAMESPACE : normalized.substring(0, colon);
        String p = colon < 0 ? normalized : normalized.substring(colon + 1);
        if (colon >= 0 && normalized.indexOf(':', colon + 1) >= 0) {
            return null;
        }
        if (!isValidNamespace(ns) || !isValidPath(p)) {
            return null;
        }
        return new AssetKey(ns, p);
    }

    public String namespace() {
        return namespace;
    }

    public String path() {
        return path;
    }

    public String asString() {
        return canonical;
    }

    /** Returns {@link #path()} when under {@link #DEFAULT_NAMESPACE}, otherwise {@link #asString()}. */
    public String shortKey() {
        return DEFAULT_NAMESPACE.equals(namespace) ? path : canonical;
    }

    @Override
    public int compareTo(AssetKey other) {
        return canonical.compareTo(other.canonical);
    }

    @Override
    public boolean equals(@Nullable Object other) {
        if (this == other) {
            return true;
        }
        return other instanceof AssetKey key && cachedHash == key.cachedHash && canonical.equals(key.canonical);
    }

    @Override
    public int hashCode() {
        return cachedHash;
    }

    @Override
    public String toString() {
        return canonical;
    }

    private static String normalizeSegment(String raw) {
        return raw.strip().toLowerCase(Locale.ROOT);
    }

    private static String validateNamespace(String namespace) {
        if (!isValidNamespace(namespace)) {
            throw new IllegalArgumentException("Invalid AssetKey namespace: '" + namespace + "'");
        }
        return namespace;
    }

    private static String validatePath(String path) {
        if (!isValidPath(path)) {
            throw new IllegalArgumentException("Invalid AssetKey path: '" + path + "'");
        }
        return path;
    }

    private static boolean isValidNamespace(String value) {
        if (value.isEmpty()) {
            return false;
        }
        for (int i = 0, n = value.length(); i < n; i++) {
            char c = value.charAt(i);
            if (!isNamespaceChar(c)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidPath(String value) {
        if (value.isEmpty()) {
            return false;
        }
        for (int i = 0, n = value.length(); i < n; i++) {
            char c = value.charAt(i);
            if (!isNamespaceChar(c) && c != '/') {
                return false;
            }
        }
        return true;
    }

    private static boolean isNamespaceChar(char c) {
        return (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9')
                || c == '_'
                || c == '-'
                || c == '.';
    }
}
