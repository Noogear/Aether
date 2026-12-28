package com.aether.sky.addon.warps;

import com.aether.engine.text.CompiledNamespace;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyPlaceholders;
import com.aether.sky.api.SkyService;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntMaps;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;

/** All sort keys are captured once so concurrent visits cannot change comparison order. */
record WarpRanking(List<Row> popular, List<Row> favorites, List<Row> publicPopular, List<Row> publicFavorites,
                   List<Row> publicVisits, Object2IntMap<UUID> publicCounts) {
    static final WarpRanking EMPTY = new WarpRanking(List.of(), List.of(), List.of(), List.of(), List.of(), Object2IntMaps.emptyMap());

    record Row(UUID id, long visits, int favorites, long score, boolean visible) {}

    record Weights(int favorite, int onlineBonus, Predicate<UUID> online) {
        long score(Warp warp, int favorites, SkyService sky) {
            long bonus = (long) favorites * favorite;
            if (onlineBonus > 0) {
                var island = sky.island(warp.island());
                if (island != null && online.test(island.owner())) bonus += onlineBonus;
            }
            return warp.visits() > Long.MAX_VALUE - bonus ? Long.MAX_VALUE : warp.visits() + bonus;
        }
    }

    static WarpRanking build(SkyService sky, WarpStore store, List<Warp> warps, Weights weights) {
        var rows = new ArrayList<Row>(warps.size());
        var counts = new Object2IntOpenHashMap<UUID>(store.ranking.publicCounts.size());
        long now = System.currentTimeMillis();
        for (var warp : warps) {
            int stars = store.favorites(warp.id());
            boolean visible = store.publiclyOpen(warp, now);
            if (visible) counts.addTo(warp.island(), 1);
            rows.add(new Row(warp.id(), warp.visits(), stars, weights.score(warp, stars, sky), visible));
        }
        var popular = sorted(rows, Row::score);
        var favorites = sorted(rows, Row::favorites);
        boolean restricted = rows.removeIf(row -> !row.visible());
        var publicPopular = restricted ? popular.stream().filter(Row::visible).toList() : popular;
        var publicFavorites = restricted ? favorites.stream().filter(Row::visible).toList() : favorites;
        return new WarpRanking(popular, favorites, publicPopular, publicFavorites, sorted(rows, Row::visits), Object2IntMaps.unmodifiable(counts));
    }

    /** Reuse immutable boards on an idle refresh. Only a changed public set invalidates the favorites order. */
    WarpRanking refresh(SkyService sky, WarpStore store, Weights weights) {
        if (popular.size() != store.entries.size()) return rebuild(sky, store, weights);
        long now = System.currentTimeMillis();
        ArrayList<Row> changed = null;
        boolean visitsChanged = false;
        for (int i = 0; i < popular.size(); i++) {
            Row row = popular.get(i);
            var warp = store.entries.get(row.id);
            if (warp == null || store.publiclyOpen(warp, now) != row.visible) return rebuild(sky, store, weights);
            long score = weights.score(warp, row.favorites, sky);
            if (row.visits == warp.visits() && row.score == score) continue;
            if (changed == null) changed = new ArrayList<>(popular);
            if (row.visits != warp.visits()) visitsChanged = true;
            changed.set(i, new Row(row.id, warp.visits(), row.favorites, score, row.visible));
        }
        if (changed == null) return this;
        var ordered = sorted(changed, Row::score);
        boolean restricted = changed.removeIf(row -> !row.visible);
        var visible = restricted ? List.copyOf(changed) : ordered;
        var visits = visitsChanged ? sorted(changed, Row::visits) : publicVisits;
        return new WarpRanking(ordered, favorites, visible, publicFavorites, visits, publicCounts);
    }

    private static WarpRanking rebuild(SkyService sky, WarpStore store, Weights weights) {
        return build(sky, store, new ArrayList<>(store.entries.values()), weights);
    }

    private static List<Row> sorted(ArrayList<Row> rows, ToLongFunction<Row> value) {
        rows.sort(Comparator.comparingLong(value).reversed().thenComparing(Row::id));
        return List.copyOf(rows);
    }

    static CompiledNamespace placeholders(SkyService sky, WarpStore store, Function<Island, String> ownerName) {
        return CompiledNamespace.builder("warps")
                .exact("island_count", SkyPlaceholders.member(sky, "0", i -> Integer.toString(store.count(i.id()))))
                .exact("island_public_count", SkyPlaceholders.member(sky, "0", i ->
                        Integer.toString(store.ranking.publicCounts.getInt(i.id()))))
                .exact("public_count", p -> Integer.toString(store.ranking.publicVisits.size()))
                .prefix("top_visits_", SkyPlaceholders.ranked((rank, field) ->
                        value(sky, store, ownerName, store.ranking.publicVisits, rank, field, Row::visits)))
                .prefix("top_favorites_", SkyPlaceholders.ranked((rank, field) ->
                        value(sky, store, ownerName, store.ranking.publicFavorites, rank, field, Row::favorites)))
                .prefix("top_popular_", SkyPlaceholders.ranked((rank, field) ->
                        value(sky, store, ownerName, store.ranking.publicPopular, rank, field, Row::score)))
                .build();
    }

    private static @Nullable String value(SkyService sky, WarpStore store, Function<Island, String> ownerName, List<Row> board,
                                           int rank, String field, ToLongFunction<Row> metric) {
        if (rank > board.size()) return "";
        Row row = board.get(rank - 1);
        var warp = store.entries.get(row.id);
        if (warp == null || !store.publiclyOpen(warp, System.currentTimeMillis())) return "";
        return switch (field) {
            case "name" -> warp.listing().label();
            case "owner" -> {
                var island = sky.island(warp.island());
                yield island == null ? "" : ownerName.apply(island);
            }
            case "category" -> warp.listing().category(sky.text(null, "addons.category"));
            case "value" -> Long.toString(metric.applyAsLong(row));
            default -> null;
        };
    }
}
