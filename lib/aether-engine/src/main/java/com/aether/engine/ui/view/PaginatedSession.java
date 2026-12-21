package com.aether.engine.ui.view;

import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.text.PlaceholderEvalScope;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.menu.MenuScreen;
import com.aether.engine.ui.menu.MenuSession;
import net.kyori.adventure.text.Component;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Live in-place pagination controller supporting synchronous/asynchronous data sources (with
 * next-page prefetching), single-flight async item rendering, live filtering, auto-clamping
 * on data shrink, and atomic flicker-free title updates.
 *
 * @param <T> domain item type
 */
@TickThreadOnly
public final class PaginatedSession<T> {

    private static final Logger LOG = LoggerFactory.getLogger(PaginatedSession.class);

    private final PaginatedMenu<T> owner;
    private final int[] contentSlots;
    private final int[] prevSlots;
    private final int[] nextSlots;
    private final AtomicLong asyncEpoch = new AtomicLong();
    private @Nullable Predicate<T> filter;
    private List<T> pageItems = List.of();
    private int totalItems;
    private int pageIndex;
    private @Nullable Component lastTitle;
    private @Nullable MenuSession session;
    private int prefetchedPage = -1;
    private @Nullable CompletableFuture<PaginatedMenu.PageSlice<T>> prefetchedFuture;

    PaginatedSession(PaginatedMenu<T> owner, @Nullable Predicate<T> initialFilter) {
        this.owner = owner;
        PaginatedMenu.PagedSymbols sym = owner.symbols();
        this.contentSlots = owner.layout().slotsOf(sym.content());
        this.prevSlots = owner.layout().slotsOf(sym.prev());
        this.nextSlots = owner.layout().slotsOf(sym.next());
        this.filter = initialFilter;
    }

    boolean populateInitialScreen(MenuScreen screen) {
        if (owner.asyncSource() != null || owner.asyncRenderer() != null) return false;
        int perPage = contentSlots.length;
        if (totalItems == 0 && owner.emptyItem() != null) {
            screen.slot(contentSlots[perPage / 2], owner.emptyItem(), null);
            return true;
        }
        var renderer = Objects.requireNonNull(owner.syncRenderer());
        for (int i = 0; i < perPage && i < pageItems.size(); i++) {
            T elem = pageItems.get(i);
            screen.slot(contentSlots[i], renderer.apply(elem, i), clickHandlerFor(elem));
        }
        return true;
    }

    void bind(MenuSession session, boolean renderNow) {
        this.session = Objects.requireNonNull(session, "session");
        this.lastTitle = owner.titleFor(pageIndex + 1, totalPages());
        if (owner.asyncSource() != null) {
            loadAsyncPage(pageIndex);
            return;
        }
        if (renderNow) {
            reloadSyncFiltered();
            renderSyncInPlace(false);
        }
    }

    void reloadSyncFiltered() {
        var source = owner.syncSource();
        if (source == null) return;
        List<T> raw = source.get();
        if (raw == null || raw.isEmpty()) {
            pageItems = List.of();
            totalItems = 0;
            return;
        }
        if (filter == null) {
            pageItems = raw;
            totalItems = raw.size();
            return;
        }
        List<T> matched = new ArrayList<>(raw.size());
        for (int i = 0, n = raw.size(); i < n; i++) {
            T elem = raw.get(i);
            if (filter.test(elem)) matched.add(elem);
        }
        pageItems = matched;
        totalItems = matched.size();
    }

    public int page() { return pageIndex; }
    public int totalItems() { return totalItems; }
    public int totalPages() { return Math.max(1, (totalItems + contentSlots.length - 1) / contentSlots.length); }
    public boolean hasPrevPage() { return pageIndex > 0; }
    public boolean hasNextPage() { return pageIndex + 1 < totalPages(); }
    public boolean nextPage() { return hasNextPage() && goToPage(pageIndex + 1); }
    public boolean prevPage() { return hasPrevPage() && goToPage(pageIndex - 1); }
    public @Nullable MenuSession session() { return session; }

    public boolean goToPage(int targetPage) {
        int clamped = Math.max(0, Math.min(totalPages() - 1, targetPage));
        if (clamped == pageIndex) return false;
        pageIndex = clamped;
        if (owner.asyncSource() != null) {
            loadAsyncPage(pageIndex);
        } else {
            renderSyncInPlace(true);
        }
        return true;
    }

    public void setFilter(@Nullable Predicate<T> filter) {
        this.filter = filter;
        this.pageIndex = 0;
        refresh();
    }

    public void refresh() {
        clearPrefetch();
        if (owner.asyncSource() != null) {
            loadAsyncPage(pageIndex);
            return;
        }
        reloadSyncFiltered();
        pageIndex = Math.max(0, Math.min(totalPages() - 1, pageIndex));
        renderSyncInPlace(true);
    }

    @Nullable ItemStack prevIcon() { return hasPrevPage() ? owner.prevButton() : owner.disabledNavItem(); }
    @Nullable ItemStack nextIcon() { return hasNextPage() ? owner.nextButton() : owner.disabledNavItem(); }

    private void loadAsyncPage(int targetPage) { loadAsyncPage(targetPage, false); }

    private void loadAsyncPage(int targetPage, boolean retryingShrink) {
        MenuSession live = this.session;
        var source = owner.asyncSource();
        if (live == null || live.isClosed() || source == null) return;
        long token = asyncEpoch.incrementAndGet();
        live.invalidateAllAsyncSlots();
        showPlaceholders(live);
        CompletableFuture<PaginatedMenu.PageSlice<T>> future = takeOrLoad(source, targetPage);
        future.whenComplete((slice, error) -> {
            if (error != null || slice == null) { handleAsyncFailure(live, targetPage, token, error); return; }
            if (asyncEpoch.get() != token || live.isClosed()) return;
            dispatchToEntity(live, () -> applyAsyncSlice(live, source, targetPage, token, slice, retryingShrink));
        });
    }

    private void handleAsyncFailure(MenuSession live, int targetPage, long token, @Nullable Throwable error) {
        if (error != null) LOG.warn("Async page {} load failed", targetPage, error);
        if (asyncEpoch.get() != token || live.isClosed()) return;
        dispatchToEntity(live, () -> { if (asyncEpoch.get() == token && !live.isClosed()) clearContentSlots(live); });
    }

    private void applyAsyncSlice(
            MenuSession live, PaginatedMenu.AsyncPageSource<T> source, int targetPage,
            long token, PaginatedMenu.PageSlice<T> slice, boolean retryingShrink
    ) {
        if (asyncEpoch.get() != token || live.isClosed()) return;
        this.totalItems = slice.totalItems();
        int clamped = Math.max(0, Math.min(totalPages() - 1, targetPage));
        this.pageIndex = clamped;
        if (!retryingShrink && clamped < targetPage && slice.items().isEmpty() && this.totalItems > 0) {
            loadAsyncPage(clamped, true);
            return;
        }
        this.pageItems = slice.items();
        renderSliceInPlace(live, slice.items(), this.pageIndex * contentSlots.length, true);
        prefetchNextPage(source, this.pageIndex + 1);
    }

    private void clearContentSlots(MenuSession live) {
        for (int i = 0; i < contentSlots.length; i++) live.clearSlotWithHandler(contentSlots[i]);
        live.broadcastChanges();
    }

    private CompletableFuture<PaginatedMenu.PageSlice<T>> takeOrLoad(
            PaginatedMenu.AsyncPageSource<T> source, int targetPage
    ) {
        if (prefetchedPage == targetPage && prefetchedFuture != null) {
            CompletableFuture<PaginatedMenu.PageSlice<T>> hit = prefetchedFuture;
            clearPrefetch();
            return hit;
        }
        clearPrefetch();
        return source.loadPage(targetPage, contentSlots.length);
    }

    private void prefetchNextPage(PaginatedMenu.AsyncPageSource<T> source, int nextPage) {
        if (nextPage < totalPages()) {
            this.prefetchedPage = nextPage;
            this.prefetchedFuture = source.loadPage(nextPage, contentSlots.length);
        }
    }

    private void clearPrefetch() { prefetchedPage = -1; prefetchedFuture = null; }

    private void renderSyncInPlace(boolean allowTitleUpdate) {
        MenuSession live = this.session;
        if (live == null || live.isClosed()) return;
        live.invalidateAllAsyncSlots();
        int offset = pageIndex * contentSlots.length;
        int end = Math.min(pageItems.size(), offset + contentSlots.length);
        List<T> slice = offset < end ? pageItems.subList(offset, end) : List.of();
        renderSliceInPlace(live, slice, offset, allowTitleUpdate);
    }

    private void renderSliceInPlace(MenuSession live, List<T> slice, int globalOffset, boolean allowTitleUpdate) {
        PlaceholderEvalScope.run(() -> renderSliceBody(live, slice, globalOffset, allowTitleUpdate));
    }

    private void renderSliceBody(MenuSession live, List<T> slice, int globalOffset, boolean allowTitleUpdate) {
        int perPage = contentSlots.length;
        if (totalItems == 0 && owner.emptyItem() != null) {
            int center = contentSlots[perPage / 2];
            for (int i = 0; i < perPage; i++) {
                int slot = contentSlots[i];
                live.setSlot(slot, slot == center ? owner.emptyItem() : null, null);
            }
        } else {
            for (int i = 0; i < perPage; i++) {
                int slot = contentSlots[i];
                if (i < slice.size()) {
                    renderElementSlot(live, slot, slice.get(i), globalOffset + i);
                } else {
                    live.clearSlotWithHandler(slot);
                }
            }
        }
        updateNavButtons(live);
        Component nextTitle = owner.titleFor(pageIndex + 1, totalPages());
        if (allowTitleUpdate && !nextTitle.equals(lastTitle)) {
            lastTitle = nextTitle;
            live.updateTitle(nextTitle);
        } else {
            live.broadcastChanges();
        }
    }

    private void renderElementSlot(MenuSession live, int slot, T element, int globalIndex) {
        Consumer<MenuClick> click = clickHandlerFor(element);
        var asyncRend = owner.asyncRenderer();
        if (asyncRend != null) {
            live.setAsyncSlot(slot, owner.asyncPlaceholder(), asyncRend.apply(element, globalIndex), click);
        } else {
            var syncRend = Objects.requireNonNull(owner.syncRenderer());
            live.setSlot(slot, syncRend.apply(element, globalIndex), click);
        }
    }

    private void showPlaceholders(MenuSession live) {
        for (int i = 0; i < contentSlots.length; i++) {
            live.setSlot(contentSlots[i], owner.asyncPlaceholder(), null);
        }
        live.broadcastChanges();
    }

    private void updateNavButtons(MenuSession live) {
        ItemStack prev = prevIcon();
        for (int i = 0; i < prevSlots.length; i++) live.updateSlot(prevSlots[i], prev);
        ItemStack next = nextIcon();
        for (int i = 0; i < nextSlots.length; i++) live.updateSlot(nextSlots[i], next);
    }

    private @Nullable Consumer<MenuClick> clickHandlerFor(T element) {
        var handler = owner.onItemClick();
        return handler == null ? null : event -> handler.onClick(element, this, event);
    }

    private void dispatchToEntity(MenuSession live, Runnable task) {
        AetherScheduler sched = owner.scheduler();
        if (sched == null) sched = AetherServiceHub.find(AetherScheduler.class);
        if (sched != null) {
            sched.runOnEntity(live.viewer(), task, null);
        } else {
            task.run();
        }
    }
}
