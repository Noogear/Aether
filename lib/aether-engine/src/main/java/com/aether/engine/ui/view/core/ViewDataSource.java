package com.aether.engine.ui.view.core;

import com.aether.engine.text.TextParams;
import com.aether.engine.ui.menu.MenuClick;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Synchronous and asynchronous data source contracts feeding paginated and scrollable declarative
 * view slots, paired with immutable {@link Entry}, {@link Context}, and {@link PrevSnapshot}
 * models.
 */
public sealed interface ViewDataSource permits ViewDataSource.Sync, ViewDataSource.Async {

    /** Single item entry returned by a {@link ViewDataSource} with optional prototype item and params. */
    record Entry(
            @Nullable ItemStack prototype,
            TextParams params,
            String customId,
            @Nullable Consumer<MenuClick> nativeClick
    ) {
        public Entry {
            Objects.requireNonNull(params, "params");
            Objects.requireNonNull(customId, "customId");
        }

        public static Entry of(@Nullable ItemStack prototype, TextParams params) {
            return new Entry(prototype, params, "", null);
        }

        public static Entry of(@Nullable ItemStack prototype, Map<String, String> params) {
            return new Entry(prototype, TextParams.ofMap(params), "", null);
        }

        public static Entry ofCustom(@Nullable ItemStack prototype, String customId, TextParams params) {
            return new Entry(prototype, params, customId, null);
        }

        public static Entry extension(ItemStack prototype, Consumer<MenuClick> onClick) {
            return new Entry(Objects.requireNonNull(prototype, "prototype"), TextParams.EMPTY, "",
                    Objects.requireNonNull(onClick, "onClick"));
        }
    }

    /** Immutable snapshot of the upstream menu preserved across navigation transitions. */
    record PrevSnapshot(
            String menuId,
            String layoutId,
            int page,
            Map<String, String> args,
            Map<String, String> vars
    ) {
        public static final PrevSnapshot EMPTY = new PrevSnapshot("", "", 1, Map.of(), Map.of());

        public PrevSnapshot {
            Objects.requireNonNull(menuId, "menuId");
            Objects.requireNonNull(layoutId, "layoutId");
            if (page < 1) throw new IllegalArgumentException("page must be >= 1: " + page);
            args = Map.copyOf(Objects.requireNonNull(args, "args"));
            vars = Map.copyOf(Objects.requireNonNull(vars, "vars"));
        }

        public boolean exists() { return !menuId.isEmpty(); }
    }

    /** Immutable query context passed to {@link ViewDataSource} loaders on every evaluation. */
    record Context(
            Player viewer,
            String menuId,
            String layoutId,
            QueryFilterState filter,
            Map<String, String> args,
            Map<String, String> vars,
            PrevSnapshot previous
    ) {
        public Context {
            Objects.requireNonNull(viewer, "viewer");
            Objects.requireNonNull(menuId, "menuId");
            Objects.requireNonNull(layoutId, "layoutId");
            Objects.requireNonNull(filter, "filter");
            args = Map.copyOf(Objects.requireNonNull(args, "args"));
            vars = Map.copyOf(Objects.requireNonNull(vars, "vars"));
            Objects.requireNonNull(previous, "previous");
        }
    }

    /** Paginated slice returned by a {@link ViewDataSource}. */
    record PageResult(List<Entry> entries, int filteredCount, int totalCount) {
        public static final PageResult EMPTY = new PageResult(List.of(), 0, 0);

        public PageResult {
            entries = List.copyOf(Objects.requireNonNull(entries, "entries"));
            if (filteredCount < entries.size()) {
                throw new IllegalArgumentException("filteredCount " + filteredCount + " < entries size " + entries.size());
            }
            if (totalCount < filteredCount) {
                throw new IllegalArgumentException("totalCount " + totalCount + " < filteredCount " + filteredCount);
            }
        }
    }

    /** Synchronous slice loader receiving a 0-based element {@code offset} and maximum {@code limit}. */
    @FunctionalInterface
    interface SyncLoader {
        PageResult load(Context context, int offset, int limit);
    }

    /** Asynchronous slice loader (single-flight coalesced by view sessions). */
    @FunctionalInterface
    interface AsyncLoader {
        CompletableFuture<PageResult> load(Context context, int offset, int limit);
    }

    record Sync(SyncLoader loader) implements ViewDataSource {
        public Sync { Objects.requireNonNull(loader, "loader"); }
    }

    record Async(AsyncLoader loader) implements ViewDataSource {
        public Async { Objects.requireNonNull(loader, "loader"); }
    }

    /** Wraps an in-memory list provider with automatic offset/limit slicing. */
    static ViewDataSource sync(Function<Context, List<Entry>> loader) {
        Objects.requireNonNull(loader, "loader");
        return new Sync((ctx, offset, limit) -> {
            List<Entry> all = loader.apply(ctx);
            return slice(all, all.size(), offset, limit);
        });
    }

    /** Wraps an unfiltered list provider with predicate filtering and automatic total/filtered counts. */
    static ViewDataSource syncFiltered(
            Function<Context, List<Entry>> unfilteredLoader,
            BiPredicate<Entry, QueryFilterState> filterPredicate
    ) {
        Objects.requireNonNull(unfilteredLoader, "unfilteredLoader");
        Objects.requireNonNull(filterPredicate, "filterPredicate");
        return new Sync((ctx, offset, limit) -> {
            List<Entry> all = unfilteredLoader.apply(ctx);
            int total = all.size();
            if (ctx.filter().isEmpty()) return slice(all, total, offset, limit);
            List<Entry> filtered = new ArrayList<>(total);
            for (int i = 0; i < total; i++) {
                Entry entry = all.get(i);
                if (filterPredicate.test(entry, ctx.filter())) filtered.add(entry);
            }
            return slice(filtered, total, offset, limit);
        });
    }

    static ViewDataSource syncSliced(SyncLoader loader) { return new Sync(loader); }

    static ViewDataSource async(AsyncLoader loader) { return new Async(loader); }

    /** Maps only visible items while retaining the complete source count. */
    static <T> PageResult mapPage(List<T> items, int offset, int limit, Function<T, Entry> mapper) {
        return mapPage(items, offset, limit, null, mapper);
    }

    /** Maps a page with an optional leading action that consumes one slot. */
    static <T> PageResult mapPage(List<T> items, int offset, int limit, @Nullable Supplier<Entry> first, Function<T, Entry> mapper) {
        if (offset < 0 || limit < 0) throw new IllegalArgumentException("Negative page range");
        int prefix = first == null ? 0 : 1;
        int total = items.size() + prefix;
        int start = Math.min(total, offset);
        int size = Math.min(limit, total - start);
        var entries = new ArrayList<Entry>(size);
        if (first != null && start == 0 && size > 0) entries.add(first.get());
        for (int i = entries.size(); i < size; i++) entries.add(mapper.apply(items.get(start + i - prefix)));
        return new PageResult(entries, total, total);
    }

    static PageResult slice(List<Entry> filtered, int totalCount, int offset, int limit) {
        Objects.requireNonNull(filtered, "filtered");
        int count = filtered.size();
        if (totalCount < count) throw new IllegalArgumentException("totalCount " + totalCount + " < filtered size " + count);
        if (offset < 0) throw new IllegalArgumentException("offset must be >= 0: " + offset);
        if (limit < 0) throw new IllegalArgumentException("limit must be >= 0: " + limit);
        if (count == 0 || limit == 0 || offset >= count) return new PageResult(List.of(), count, totalCount);
        int end = offset + Math.min(count - offset, limit);
        return new PageResult(filtered.subList(offset, end), count, totalCount);
    }
}
