package com.aether.engine.ui.view.internal;

import com.aether.engine.ui.view.internal.ViewParams.SourceSnapshot;
import com.aether.engine.ui.view.core.QueryFilterState;
import com.aether.engine.ui.view.core.ViewAction;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.engine.ui.view.core.ViewDataSource.Context;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.core.ViewDataSource.PageResult;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * Engine-internal data-source state store owning per-source pagination, arbitrary-step scrolling,
 * {@link QueryFilterState}, and single-flight synchronous/asynchronous loading.
 */
public final class ViewSourceStore {

    /** Window size and default scroll step for an active data-source slot binding. */
    public record WindowSpec(int size, int scrollStep) {
        public WindowSpec {
            size = Math.max(1, size);
            scrollStep = Math.max(1, scrollStep);
        }
    }

    private static final class SourceState {
        QueryFilterState filter = QueryFilterState.EMPTY;
        int offset;
        int windowSize = 1;
        int scrollStep = 1;
        boolean scrollMode;
        boolean loading;
        long fetchEpoch;
        PageResult result = PageResult.EMPTY;
        @Nullable SourceSnapshot cachedSnapshot;
    }

    private final Map<String, ViewDataSource> sources;
    private final Player viewer;
    private final ViewBridge bridge;
    private final BooleanSupplier isClosed;
    private final Runnable onAsyncReady;
    private final Map<String, SourceState> states = new LinkedHashMap<>();

    public ViewSourceStore(
            Set<String> declaredSourceIds,
            Map<String, ViewDataSource> sources,
            Player viewer,
            ViewBridge bridge,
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

    public @Nullable QueryFilterState filterOf(String sourceId) {
        SourceState st = states.get(sourceId);
        return st != null ? st.filter : null;
    }

    public int pageOf(String sourceId) {
        SourceState st = states.get(sourceId);
        return st != null ? (st.offset / st.windowSize) + 1 : 1;
    }

    public int scrollOffsetOf(String sourceId) {
        SourceState st = states.get(sourceId);
        return st != null ? st.offset : 0;
    }

    public int windowOffset(@Nullable String sourceId) {
        SourceState st = sourceId != null ? states.get(sourceId) : null;
        return st != null ? st.offset : 0;
    }

    public @Nullable Entry entryAt(@Nullable String sourceId, int index) {
        SourceState st = sourceId != null ? states.get(sourceId) : null;
        if (st == null || st.loading) return null;
        List<Entry> list = st.result.entries();
        return index < list.size() ? list.get(index) : null;
    }

    public List<Entry> entriesOf(@Nullable String sourceId) {
        SourceState st = sourceId != null ? states.get(sourceId) : null;
        return (st == null || st.loading) ? List.of() : st.result.entries();
    }

    public @Nullable SourceSnapshot snapshot(@Nullable String sourceId) {
        SourceState st = sourceId != null ? states.get(sourceId) : null;
        if (st == null) return null;
        SourceSnapshot cached = st.cachedSnapshot;
        if (cached != null) return cached;
        SourceSnapshot created = new SourceSnapshot(
                sourceId, st.result.filteredCount(), st.result.totalCount(),
                st.result.entries().size(), st.loading, st.offset, st.windowSize, st.scrollStep, st.filter
        );
        st.cachedSnapshot = created;
        return created;
    }

    public boolean navigatePage(@Nullable String sourceId, ViewAction.PageOp op, int exactPage) {
        SourceState st = sourceId != null ? states.get(sourceId) : null;
        if (st == null) return false;
        int curPage = st.offset / st.windowSize;
        int totalPages = Math.max(1, (st.result.filteredCount() + st.windowSize - 1) / st.windowSize);
        int nextPage = switch (op) {
            case PREV -> Math.max(0, curPage - 1);
            case NEXT -> Math.min(totalPages - 1, curPage + 1);
            case FIRST -> 0;
            case LAST -> totalPages - 1;
            case EXACT -> Math.max(0, Math.min(totalPages - 1, exactPage - 1));
        };
        int nextOffset = nextPage * st.windowSize;
        st.scrollMode = false;
        if (nextOffset == st.offset) return false;
        st.offset = nextOffset;
        st.cachedSnapshot = null;
        return true;
    }

    public boolean scroll(@Nullable String sourceId, ViewAction.ScrollOp op, int explicitStep) {
        SourceState st = sourceId != null ? states.get(sourceId) : null;
        if (st == null) return false;
        int step = explicitStep > 0 ? explicitStep : st.scrollStep;
        int maxOffset = Math.max(0, st.result.filteredCount() - st.windowSize);
        int next = switch (op) {
            case PREV -> Math.min(maxOffset, (int) Math.max(0L, (long) st.offset - step));
            case NEXT -> (int) Math.min(maxOffset, (long) st.offset + step);
            case FIRST -> 0;
            case LAST -> maxOffset;
            case EXACT -> Math.max(0, Math.min(maxOffset, Math.max(0, explicitStep)));
        };
        st.scrollMode = true;
        if (next == st.offset) return false;
        st.offset = next;
        st.cachedSnapshot = null;
        return true;
    }

    public boolean applyFilter(@Nullable String sourceId, ViewAction.FilterOp op, @Nullable String key, @Nullable String val) {
        SourceState st = sourceId != null ? states.get(sourceId) : null;
        if (st == null) return false;
        st.filter = mutateFilter(st.filter, op, key, val);
        st.offset = 0;
        st.cachedSnapshot = null;
        return true;
    }

    public void reloadActive(Map<String, WindowSpec> activeWindows, Function<QueryFilterState, Context> contextFactory) {
        for (var entry : activeWindows.entrySet()) {
            String id = entry.getKey();
            WindowSpec spec = entry.getValue();
            SourceState st = states.computeIfAbsent(id, ignored -> new SourceState());
            st.windowSize = spec.size();
            st.scrollStep = spec.scrollStep();
            loadSource(id, st, contextFactory);
        }
    }

    private void loadSource(
            String sourceId, @Nullable SourceState st, Function<QueryFilterState, Context> contextFactory
    ) {
        ViewDataSource src = sources.get(sourceId);
        if (st == null || src == null) return;
        Context ctx = contextFactory.apply(st.filter);
        if (src instanceof ViewDataSource.Sync sync) {
            loadSync(sync, ctx, st);
        } else if (src instanceof ViewDataSource.Async async) {
            loadAsync(async, ctx, st);
        }
    }

    private static void loadSync(ViewDataSource.Sync sync, Context ctx, SourceState st) {
        PageResult res = sync.loader().load(ctx, st.offset, st.windowSize);
        int maxOffset = maxValidOffset(res.filteredCount(), st.windowSize, st.scrollMode);
        if (st.offset > maxOffset) {
            st.offset = maxOffset;
            res = sync.loader().load(ctx, st.offset, st.windowSize);
        }
        st.loading = false;
        st.result = res;
        st.cachedSnapshot = null;
    }

    private static int maxValidOffset(int filteredCount, int windowSize, boolean scrollMode) {
        if (filteredCount <= 0) return 0;
        if (scrollMode) return Math.max(0, filteredCount - windowSize);
        return ((filteredCount - 1) / windowSize) * windowSize;
    }

    private void loadAsync(ViewDataSource.Async async, Context ctx, SourceState st) {
        loadAsync(async, ctx, st, false);
    }

    private void loadAsync(ViewDataSource.Async async, Context ctx, SourceState st, boolean retried) {
        long reqEpoch = ++st.fetchEpoch;
        st.loading = true;
        st.cachedSnapshot = null;
        CompletableFuture<PageResult> future = async.loader().load(ctx, st.offset, st.windowSize);
        future.whenComplete((res, err) -> bridge.runOnEntity(viewer, () -> {
            if (isClosed.getAsBoolean() || st.fetchEpoch != reqEpoch) return;
            if (err == null && res != null) {
                int maxOffset = maxValidOffset(res.filteredCount(), st.windowSize, st.scrollMode);
                if (!retried && st.offset > maxOffset) {
                    st.offset = maxOffset;
                    loadAsync(async, ctx, st, true);
                    return;
                }
                st.loading = false;
                st.result = res;
            } else {
                st.loading = false;
                st.result = PageResult.EMPTY;
                st.cachedSnapshot = null;
            }
            onAsyncReady.run();
        }));
    }

    private static QueryFilterState mutateFilter(
            QueryFilterState cur, ViewAction.FilterOp op, @Nullable String key, @Nullable String val
    ) {
        if (op == ViewAction.FilterOp.TAG) return (key != null && val != null) ? cur.withTag(key, val) : cur;
        if (op == ViewAction.FilterOp.TAG_CLEAR) return key != null ? cur.withoutTag(key) : cur;
        return mutateSimpleFilter(cur, op, val);
    }

    private static QueryFilterState mutateSimpleFilter(
            QueryFilterState cur, ViewAction.FilterOp op, @Nullable String val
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
