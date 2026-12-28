package com.aether.sky.addon.warps;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/** Exact lookups are live. The directory and completion share a sorted snapshot, resolving each id against live authorization. */
final class WarpNames {
    private record Name(UUID id, String label) {}
    private static final Comparator<Name> ORDER =
            Comparator.comparing(Name::label, String.CASE_INSENSITIVE_ORDER).thenComparing(Name::id);
    private final Map<UUID, Warp> entries;
    private final Map<String, Set<UUID>> byLowerLabel = new ConcurrentHashMap<>();
    private volatile List<Name> sortedName = List.of();

    WarpNames(Map<UUID, Warp> entries) { this.entries = entries; }

    void clear() {
        byLowerLabel.clear();
        sortedName = List.of();
    }

    void refresh(List<Warp> base) {
        sortedName = base.stream().map(w -> new Name(w.id(), w.listing().label())).sorted(ORDER).toList();
    }

    WarpPages.Order sorted() { return WarpPages.Order.of(sortedName, Name::id); }

    static String key(String label) { return label.toLowerCase(Locale.ROOT); }

    void indexLabel(UUID id, String label) {
        byLowerLabel.compute(key(label), (k, set) -> {
            var ids = set == null ? ConcurrentHashMap.<UUID>newKeySet() : set;
            ids.add(id);
            return ids;
        });
    }

    void unindexLabel(UUID id, String label) {
        String key = key(label);
        byLowerLabel.computeIfPresent(key, (k, set) -> {
            set.remove(id);
            return set.isEmpty() ? null : set;
        });
    }

    List<String> suggest(String prefix, Predicate<Warp> visible) {
        var snapshot = sortedName;
        int start = 0, end = snapshot.size();
        while (start < end) {
            int mid = (start + end) >>> 1;
            if (snapshot.get(mid).label().compareToIgnoreCase(prefix) < 0) start = mid + 1;
            else end = mid;
        }
        List<String> result = new ArrayList<>();
        for (int i = start; i < snapshot.size() && result.size() < 30; i++) {
            var row = snapshot.get(i);
            var name = row.label();
            if (!name.regionMatches(true, 0, prefix, 0, prefix.length())) break;
            if (!result.isEmpty() && result.getLast().equalsIgnoreCase(name)) continue;
            var w = entries.get(row.id());
            if (w != null && name.equals(w.listing().label()) && visible.test(w)) result.add(name);
        }
        return result;
    }

    List<Warp> byLabel(String label) {
        String key = key(label);
        Set<UUID> ids = byLowerLabel.get(key);
        if (ids == null || ids.isEmpty()) return List.of();
        List<Warp> out = new ArrayList<>(ids.size());
        for (UUID id : ids) {
            Warp w = entries.get(id);
            if (w != null && key(w.listing().label()).equals(key)) out.add(w);
        }
        return out;
    }
}
