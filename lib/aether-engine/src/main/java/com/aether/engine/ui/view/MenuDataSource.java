package com.aether.engine.ui.view;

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
 * Synchronous and asynchronous data source contracts feeding paginated declarative menu slots,
 * paired with immutable {@link MenuItemEntry}, {@link MenuViewContext}, and {@link PrevMenuSnapshot}
 * models.
 */
public sealed interface MenuDataSource permits MenuDataSource.Sync, MenuDataSource.Async {

    /** Single item entry returned by a {@link MenuDataSource} with optional prototype item and params. */
    record MenuItemEntry(
            @Nullable ItemStack prototype,
            TextParams params,
            String customId,
            @Nullable Consumer<MenuClick> nativeClick
    ) {
        public MenuItemEntry {
            params = params != null ? params : TextParams.EMPTY;
            customId = customId == null ? "" : customId;
        }

        public static MenuItemEntry of(@Nullable ItemStack prototype, TextParams params) {
            return new MenuItemEntry(prototype, params, "", null);
        }

        public static MenuItemEntry of(@Nullable ItemStack prototype, Map<String, String> params) {
            return new MenuItemEntry(prototype, TextParams.ofMap(params), "", null);
        }

        public static MenuItemEntry ofCustom(@Nullable ItemStack prototype, String customId, TextParams params) {
            return new MenuItemEntry(prototype, params, customId, null);
        }

        public static MenuItemEntry extension(ItemStack prototype, Consumer<MenuClick> onClick) {
            return new MenuItemEntry(Objects.requireNonNull(prototype, "prototype"), TextParams.EMPTY, "",
                    Objects.requireNonNull(onClick, "onClick"));
        }
    }

    /** Immutable snapshot of the upstream menu preserved across navigation transitions. */
    record PrevMenuSnapshot(
            String menuId,
            String layoutId,
            int page,
            Map<String, String> args,
            Map<String, String> vars
    ) {
        public static final PrevMenuSnapshot EMPTY = new PrevMenuSnapshot("", "", 1, Map.of(), Map.of());

        public PrevMenuSnapshot {
            menuId = menuId == null ? "" : menuId;
            layoutId = layoutId == null ? "" : layoutId;
            page = Math.max(1, page);
            args = args == null || args.isEmpty() ? Map.of() : Map.copyOf(args);
            vars = vars == null || vars.isEmpty() ? Map.of() : Map.copyOf(vars);
        }

        public boolean exists() { return !menuId.isEmpty(); }
    }

    /** Immutable query context passed to {@link MenuDataSource} loaders on every evaluation. */
    record MenuViewContext(
            @Nullable Player viewer,
            String menuId,
            String layoutId,
            QueryFilterState filter,
            Map<String, String> args,
            Map<String, String> vars,
            PrevMenuSnapshot previous
    ) {
        public MenuViewContext {
            menuId = menuId == null ? "" : menuId;
            layoutId = layoutId == null ? "" : layoutId;
            filter = Objects.requireNonNull(filter, "filter");
            args = args == null || args.isEmpty() ? Map.of() : Map.copyOf(args);
            vars = vars == null || vars.isEmpty() ? Map.of() : Map.copyOf(vars);
            previous = previous != null ? previous : PrevMenuSnapshot.EMPTY;
        }

        public String arg(String key, String fallback) { return args.getOrDefault(key, fallback); }
        public String var(String key, String fallback) { return vars.getOrDefault(key, fallback); }
    }

    /** Paginated slice returned by a {@link MenuDataSource}. */
    record PageResult(List<MenuItemEntry> entries, int filteredCount, int totalCount) {
        public static final PageResult EMPTY = new PageResult(List.of(), 0, 0);

        public PageResult {
            entries = List.copyOf(Objects.requireNonNull(entries, "entries"));
            filteredCount = Math.max(entries.size(), filteredCount);
            totalCount = Math.max(filteredCount, totalCount);
        }
    }

    /** Synchronous page loader. */
    @FunctionalInterface
    interface SyncPageLoader {
        PageResult load(MenuViewContext context, int pageIndex, int pageSize);
    }

    /** Asynchronous page loader (single-flight coalesced by {@link DeclarativeSession}). */
    @FunctionalInterface
    interface AsyncPageLoader {
        CompletableFuture<PageResult> load(MenuViewContext context, int pageIndex, int pageSize);
    }

    record Sync(SyncPageLoader loader) implements MenuDataSource {
        public Sync { Objects.requireNonNull(loader, "loader"); }
    }

    record Async(AsyncPageLoader loader) implements MenuDataSource {
        public Async { Objects.requireNonNull(loader, "loader"); }
    }

    /** Wraps an in-memory list provider with automatic pagination slicing. */
    static MenuDataSource sync(Function<MenuViewContext, List<MenuItemEntry>> loader) {
        Objects.requireNonNull(loader, "loader");
        return new Sync((ctx, pageIndex, pageSize) -> slice(loader.apply(ctx), -1, pageIndex, pageSize));
    }

    /** Wraps an unfiltered list provider with predicate filtering and automatic total/filtered counts. */
    static MenuDataSource syncFiltered(
            Function<MenuViewContext, List<MenuItemEntry>> unfilteredLoader,
            BiPredicate<MenuItemEntry, QueryFilterState> filterPredicate
    ) {
        Objects.requireNonNull(unfilteredLoader, "unfilteredLoader");
        Objects.requireNonNull(filterPredicate, "filterPredicate");
        return new Sync((ctx, pageIndex, pageSize) -> {
            List<MenuItemEntry> all = unfilteredLoader.apply(ctx);
            int total = all.size();
            if (ctx.filter().isEmpty()) return slice(all, total, pageIndex, pageSize);
            List<MenuItemEntry> filtered = new ArrayList<>(total);
            for (int i = 0; i < total; i++) {
                MenuItemEntry entry = all.get(i);
                if (filterPredicate.test(entry, ctx.filter())) filtered.add(entry);
            }
            return slice(filtered, total, pageIndex, pageSize);
        });
    }

    static MenuDataSource syncPaged(SyncPageLoader loader) { return new Sync(loader); }

    static MenuDataSource async(AsyncPageLoader loader) { return new Async(loader); }

    static PageResult slice(List<MenuItemEntry> filtered, int totalCount, int pageIndex, int pageSize) {
        int count = filtered.size();
        int total = totalCount >= 0 ? Math.max(totalCount, count) : count;
        if (count == 0 || pageSize <= 0) return new PageResult(List.of(), count, total);
        int start = Math.max(0, pageIndex) * pageSize;
        if (start >= count) return new PageResult(List.of(), count, total);
        int end = Math.min(count, start + pageSize);
        return new PageResult(filtered.subList(start, end), count, total);
    }
}
