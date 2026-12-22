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
            params = params != null ? params : TextParams.EMPTY;
            customId = customId == null ? "" : customId;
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
            menuId = menuId == null ? "" : menuId;
            layoutId = layoutId == null ? "" : layoutId;
            page = Math.max(1, page);
            args = args == null || args.isEmpty() ? Map.of() : Map.copyOf(args);
            vars = vars == null || vars.isEmpty() ? Map.of() : Map.copyOf(vars);
        }

        public boolean exists() { return !menuId.isEmpty(); }
    }

    /** Immutable query context passed to {@link ViewDataSource} loaders on every evaluation. */
    record Context(
            @Nullable Player viewer,
            String menuId,
            String layoutId,
            QueryFilterState filter,
            Map<String, String> args,
            Map<String, String> vars,
            PrevSnapshot previous
    ) {
        public Context {
            menuId = menuId == null ? "" : menuId;
            layoutId = layoutId == null ? "" : layoutId;
            filter = Objects.requireNonNull(filter, "filter");
            args = args == null || args.isEmpty() ? Map.of() : Map.copyOf(args);
            vars = vars == null || vars.isEmpty() ? Map.of() : Map.copyOf(vars);
            previous = previous != null ? previous : PrevSnapshot.EMPTY;
        }

        public String arg(String key, String fallback) { return args.getOrDefault(key, fallback); }
        public String var(String key, String fallback) { return vars.getOrDefault(key, fallback); }
    }

    /** Paginated slice returned by a {@link ViewDataSource}. */
    record PageResult(List<Entry> entries, int filteredCount, int totalCount) {
        public static final PageResult EMPTY = new PageResult(List.of(), 0, 0);

        public PageResult {
            entries = List.copyOf(Objects.requireNonNull(entries, "entries"));
            filteredCount = Math.max(entries.size(), filteredCount);
            totalCount = Math.max(filteredCount, totalCount);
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
        return new Sync((ctx, offset, limit) -> slice(loader.apply(ctx), -1, offset, limit));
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

    static PageResult slice(List<Entry> filtered, int totalCount, int offset, int limit) {
        int count = filtered.size();
        int total = totalCount >= 0 ? Math.max(totalCount, count) : count;
        if (count == 0 || limit <= 0) return new PageResult(List.of(), count, total);
        int start = Math.max(0, offset);
        if (start >= count) return new PageResult(List.of(), count, total);
        int end = Math.min(count, start + limit);
        return new PageResult(filtered.subList(start, end), count, total);
    }
}
