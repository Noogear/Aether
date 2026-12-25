package com.aether.engine.ui.view.core;

import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable search, category, sort, and tag filter state feeding declarative {@link ViewDataSource}
 * queries across container menus and Paper dialogs.
 */
public record QueryFilterState(
        String query,
        @Nullable String category,
        @Nullable String sortKey,
        boolean ascending,
        Map<String, String> tags
) {
    public static final QueryFilterState EMPTY = new QueryFilterState("", null, null, true, Map.of());

    public QueryFilterState {
        query = Objects.requireNonNull(query, "query").trim();
        category = (category == null || category.isBlank()) ? null : category.trim();
        sortKey = (sortKey == null || sortKey.isBlank()) ? null : sortKey.trim();
        tags = Map.copyOf(Objects.requireNonNull(tags, "tags"));
    }

    public boolean hasQuery() { return !query.isEmpty(); }
    public boolean hasCategory() { return category != null; }
    public boolean isEmpty() { return query.isEmpty() && category == null && sortKey == null && ascending && tags.isEmpty(); }

    public QueryFilterState withQuery(@Nullable String nextQuery) {
        return new QueryFilterState(nextQuery == null ? "" : nextQuery, category, sortKey, ascending, tags);
    }

    public QueryFilterState withCategory(@Nullable String nextCategory) {
        return new QueryFilterState(query, nextCategory, sortKey, ascending, tags);
    }

    public QueryFilterState withSort(@Nullable String nextSortKey, boolean nextAscending) {
        return new QueryFilterState(query, category, nextSortKey, nextAscending, tags);
    }

    public QueryFilterState toggleDirection() {
        return new QueryFilterState(query, category, sortKey, !ascending, tags);
    }

    public QueryFilterState withTag(String key, String value) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(value, "value");
        Map<String, String> next = new LinkedHashMap<>(tags);
        next.put(key, value);
        return new QueryFilterState(query, category, sortKey, ascending, next);
    }

    public QueryFilterState withoutTag(String key) {
        Objects.requireNonNull(key, "key");
        if (!tags.containsKey(key)) return this;
        Map<String, String> next = new LinkedHashMap<>(tags);
        next.remove(key);
        return new QueryFilterState(query, category, sortKey, ascending, next);
    }

    public @Nullable String tag(String key) {
        return tags.get(Objects.requireNonNull(key, "key"));
    }

    /** Fast case-insensitive substring check against {@code candidate} (always true when query is blank). */
    public boolean matchesText(@Nullable String candidate) {
        if (query.isEmpty()) return true;
        if (candidate == null || candidate.isEmpty()) return false;
        return candidate.toLowerCase(Locale.ROOT).contains(query.toLowerCase(Locale.ROOT));
    }

    /** Substring check against an already lowercased candidate, avoiding redundant lowercasing. */
    public boolean matchesLower(@Nullable String lowerCandidate) {
        if (query.isEmpty()) return true;
        if (lowerCandidate == null || lowerCandidate.isEmpty()) return false;
        return lowerCandidate.contains(hasUpper(query) ? query.toLowerCase(Locale.ROOT) : query);
    }

    private static boolean hasUpper(String text) {
        for (int i = 0, n = text.length(); i < n; i++) {
            if (Character.isUpperCase(text.charAt(i))) return true;
        }
        return false;
    }
}
