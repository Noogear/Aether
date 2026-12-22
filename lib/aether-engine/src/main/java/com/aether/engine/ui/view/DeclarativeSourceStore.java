package com.aether.engine.ui.view;

import com.aether.engine.ui.menu.MenuLayout;
import com.aether.engine.ui.view.DeclarativeParams.SourceSnapshot;
import com.aether.engine.ui.view.MenuDataSource.MenuItemEntry;
import com.aether.engine.ui.view.MenuDataSource.MenuViewContext;
import com.aether.engine.ui.view.MenuDataSource.PageResult;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * Package-private data-source state store owning per-source pagination, {@link QueryFilterState},
 * and single-flight synchronous/asynchronous page loading without coupling to view rendering.
 */
final class DeclarativeSourceStore {

    private static final class SourceState {
        QueryFilterState filter = QueryFilterState.EMPTY;
        int pageIndex;
        int lastPageSize = 1;
        boolean loading;
        long fetchEpoch;
        PageResult result = PageResult.EMPTY;
    }

    private final Map<String, MenuDataSource> sources;
    private final Player viewer;
    private final DeclarativeBridge bridge;
    private final BooleanSupplier isClosed;
    private final Runnable onAsyncReady;
    private final Map<String, SourceState> states = new LinkedHashMap<>();

    DeclarativeSourceStore(
            Set<String> declaredSourceIds,
            Map<String, MenuDataSource> sources,
            Player viewer,
            DeclarativeBridge bridge,
            BooleanSupplier isClosed,
            Runnable onAsyncReady
    ) {
        this.sources = sources;
        this.viewer = viewer;
        this.bridge = bridge;
        this.isClosed = isClosed;
        this.onAsyncReady = onAsyncReady;
        for (String id : declaredSourceIds) states.put(id, new SourceState());
        for (String id : sources.keySet()) states.computeIfAbsent(id, ignored -> new SourceState());
    }

    @Nullable QueryFilterState filterOf(String sourceId) {
        SourceState st = states.get(sourceId);
        return st != null ? st.filter : null;
    }

    int pageOf(String sourceId) {
        SourceState st = states.get(sourceId);
        return st != null ? st.pageIndex + 1 : 1;
    }

    int pageOffset(@Nullable String sourceId, int slotsPerPage) {
        SourceState st = sourceId != null ? states.get(sourceId) : null;
        return st != null ? st.pageIndex * Math.max(1, slotsPerPage) : 0;
    }

    @Nullable MenuItemEntry entryAt(@Nullable String sourceId, int index) {
        SourceState st = sourceId != null ? states.get(sourceId) : null;
        if (st == null || st.loading) return null;
        List<MenuItemEntry> list = st.result.entries();
        return index < list.size() ? list.get(index) : null;
    }

    List<MenuItemEntry> entriesOf(@Nullable String sourceId) {
        SourceState st = sourceId != null ? states.get(sourceId) : null;
        return (st == null || st.loading) ? List.of() : st.result.entries();
    }

    @Nullable SourceSnapshot snapshot(@Nullable String sourceId) {
        SourceState st = sourceId != null ? states.get(sourceId) : null;
        if (st == null) return null;
        return new SourceSnapshot(
                sourceId, st.result.filteredCount(), st.result.totalCount(),
                st.result.entries().size(), st.loading, st.pageIndex, st.lastPageSize, st.filter
        );
    }

    boolean navigatePage(@Nullable String sourceId, MenuAction.PageOp op, int exactPage) {
        SourceState st = sourceId != null ? states.get(sourceId) : null;
        if (st == null) return false;
        int totalPages = Math.max(1, (st.result.filteredCount() + st.lastPageSize - 1) / st.lastPageSize);
        int next = switch (op) {
            case PREV -> Math.max(0, st.pageIndex - 1);
            case NEXT -> Math.min(totalPages - 1, st.pageIndex + 1);
            case FIRST -> 0;
            case LAST -> totalPages - 1;
            case EXACT -> Math.max(0, Math.min(totalPages - 1, exactPage - 1));
        };
        if (next == st.pageIndex) return false;
        st.pageIndex = next;
        return true;
    }

    boolean applyFilter(@Nullable String sourceId, MenuAction.FilterOp op, @Nullable String key, @Nullable String val) {
        SourceState st = sourceId != null ? states.get(sourceId) : null;
        if (st == null) return false;
        st.filter = mutateFilter(st.filter, op, key, val);
        st.pageIndex = 0;
        return true;
    }

    void reloadActiveLayout(MenuTemplate template, MenuLayout layout, Function<QueryFilterState, MenuViewContext> contextFactory) {
        Map<String, Integer> activeSizes = new LinkedHashMap<>();
        for (char sym : layout.symbols()) {
            MenuTemplate.SlotRule rule = template.slotRule(sym);
            if (rule == null || rule.sourceId() == null) continue;
            activeSizes.put(rule.sourceId(), Math.max(1, layout.countOf(sym)));
        }
        reloadActive(activeSizes, contextFactory);
    }

    void reloadActive(Map<String, Integer> activePageSizes, Function<QueryFilterState, MenuViewContext> contextFactory) {
        for (var entry : activePageSizes.entrySet()) {
            String id = entry.getKey();
            SourceState st = states.computeIfAbsent(id, ignored -> new SourceState());
            st.lastPageSize = Math.max(1, entry.getValue());
            loadSource(id, st, contextFactory);
        }
    }

    private void loadSource(
            String sourceId, @Nullable SourceState st, Function<QueryFilterState, MenuViewContext> contextFactory
    ) {
        MenuDataSource src = sources.get(sourceId);
        if (st == null || src == null) return;
        MenuViewContext ctx = contextFactory.apply(st.filter);
        if (src instanceof MenuDataSource.Sync sync) {
            loadSync(sync, ctx, st);
        } else if (src instanceof MenuDataSource.Async async) {
            loadAsync(async, ctx, st);
        }
    }

    private static void loadSync(MenuDataSource.Sync sync, MenuViewContext ctx, SourceState st) {
        PageResult res = sync.loader().load(ctx, st.pageIndex, st.lastPageSize);
        int maxPage = Math.max(0, (res.filteredCount() - 1) / st.lastPageSize);
        if (st.pageIndex > maxPage) {
            st.pageIndex = maxPage;
            res = sync.loader().load(ctx, st.pageIndex, st.lastPageSize);
        }
        st.loading = false;
        st.result = res;
    }

    private void loadAsync(MenuDataSource.Async async, MenuViewContext ctx, SourceState st) {
        long reqEpoch = ++st.fetchEpoch;
        st.loading = true;
        CompletableFuture<PageResult> future = async.loader().load(ctx, st.pageIndex, st.lastPageSize);
        future.whenComplete((res, err) -> bridge.runOnEntity(viewer, () -> {
            if (isClosed.getAsBoolean() || st.fetchEpoch != reqEpoch) return;
            st.loading = false;
            st.result = (err == null && res != null) ? res : PageResult.EMPTY;
            onAsyncReady.run();
        }));
    }

    private static QueryFilterState mutateFilter(
            QueryFilterState cur, MenuAction.FilterOp op, @Nullable String key, @Nullable String val
    ) {
        if (op == MenuAction.FilterOp.TAG) return (key != null && val != null) ? cur.withTag(key, val) : cur;
        if (op == MenuAction.FilterOp.TAG_CLEAR) return key != null ? cur.withoutTag(key) : cur;
        return mutateSimpleFilter(cur, op, val);
    }

    private static QueryFilterState mutateSimpleFilter(
            QueryFilterState cur, MenuAction.FilterOp op, @Nullable String val
    ) {
        return switch (op) {
            case CLEAR -> QueryFilterState.EMPTY;
            case QUERY -> cur.withQuery(val);
            case CATEGORY -> cur.withCategory(val);
            case CATEGORY_CLEAR -> cur.withCategory(null);
            case SORT -> cur.withSort(val, cur.ascending());
            case SORT_TOGGLE -> cur.toggleDirection();
            case SORT_CLEAR -> cur.withSort(null, true);
            default -> cur;
        };
    }
}
