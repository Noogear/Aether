package com.aether.engine.ui.view;

import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.text.PlaceholderEvalScope;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.menu.MenuLayout;
import com.aether.engine.ui.menu.MenuScreen;
import com.aether.engine.ui.menu.MenuSession;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Flicker-free paginated menu builder supporting synchronous or asynchronous ({@link AsyncPageSource})
 * data sources, single-flight async item rendering, live filtering, customizable layout symbols,
 * session-aware decorations, and seamless {@link MenuNavigator} composition via {@link #asScreen()}.
 *
 * @param <T> domain item type
 */
public final class PaginatedMenu<T> {

    /** Async database/IO page loader returning one page slice + total item count (supports next-page prefetch). */
    @FunctionalInterface
    public interface AsyncPageSource<T> {
        CompletableFuture<PageSlice<T>> loadPage(int pageIndex, int pageSize);
    }

    /** Immutable result of an {@link AsyncPageSource#loadPage} call. */
    public record PageSlice<T>(List<T> items, int totalItems) {
        public PageSlice {
            items = List.copyOf(Objects.requireNonNull(items, "items"));
            totalItems = Math.max(items.size(), totalItems);
        }
    }

    /** Explicit layout symbols mapping content, navigation buttons, and border slots. */
    public record PagedSymbols(char content, char prev, char next, char border) {}

    /** Click callback receiving the domain item, live {@link PaginatedSession}, and {@link MenuClick}. */
    @FunctionalInterface
    public interface ItemClickHandler<T> {
        void onClick(T item, PaginatedSession<T> session, MenuClick click);
    }

    record Decoration<T>(
            char symbol,
            @Nullable ItemStack item,
            @Nullable BiConsumer<PaginatedSession<T>, MenuClick> onClick
    ) {}

    private final MenuLayout layout;
    private final PagedSymbols symbols;
    private BiFunction<Integer, Integer, Component> titleFactory = (page, total) -> Component.text("Page " + page + "/" + total);
    private @Nullable Supplier<List<T>> syncSource = List::of;
    private @Nullable AsyncPageSource<T> asyncSource;
    private @Nullable BiFunction<T, Integer, ItemStack> syncRenderer;
    private @Nullable BiFunction<T, Integer, CompletableFuture<@Nullable ItemStack>> asyncRenderer;
    private @Nullable ItemStack asyncPlaceholder;
    private @Nullable ItemClickHandler<T> onItemClick;
    private @Nullable Predicate<T> initialFilter;
    private @Nullable ItemStack borderItem;
    private @Nullable ItemStack prevButton;
    private @Nullable ItemStack nextButton;
    private @Nullable ItemStack disabledNavItem;
    private @Nullable ItemStack emptyItem;
    private @Nullable AetherScheduler scheduler;
    private @Nullable Consumer<Player> closeHandler;
    private final List<Decoration<T>> decorations = new ArrayList<>();

    private PaginatedMenu(MenuLayout layout, PagedSymbols symbols) {
        this.layout = Objects.requireNonNull(layout, "layout");
        this.symbols = Objects.requireNonNull(symbols, "symbols");
        if (layout.countOf(symbols.content()) == 0) {
            throw new IllegalArgumentException("MenuLayout contains no content slots for symbol '" + symbols.content() + "'");
        }
    }

    /** Creates a paginated menu using explicit layout symbols for content, navigation, and border slots. */
    public static <T> PaginatedMenu<T> builder(MenuLayout layout, PagedSymbols symbols) {
        return new PaginatedMenu<>(layout, symbols);
    }

    public PaginatedMenu<T> title(Component staticTitle) {
        Objects.requireNonNull(staticTitle, "staticTitle");
        this.titleFactory = (page, total) -> staticTitle;
        return this;
    }

    public PaginatedMenu<T> title(BiFunction<Integer, Integer, Component> titleFactory) {
        this.titleFactory = Objects.requireNonNull(titleFactory, "titleFactory");
        return this;
    }

    public PaginatedMenu<T> scheduler(AetherScheduler scheduler) {
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        return this;
    }

    public PaginatedMenu<T> items(List<T> fixedItems) {
        List<T> snapshot = List.copyOf(Objects.requireNonNull(fixedItems, "fixedItems"));
        this.syncSource = () -> snapshot;
        this.asyncSource = null;
        return this;
    }

    public PaginatedMenu<T> items(Supplier<List<T>> dynamicSource) {
        this.syncSource = Objects.requireNonNull(dynamicSource, "dynamicSource");
        this.asyncSource = null;
        return this;
    }

    /** Configures an asynchronous DB/IO page source with automatic next-page prefetching. */
    public PaginatedMenu<T> asyncItems(AsyncPageSource<T> source, @Nullable ItemStack loadingPlaceholder) {
        this.asyncSource = Objects.requireNonNull(source, "source");
        this.syncSource = null;
        this.asyncPlaceholder = loadingPlaceholder;
        return this;
    }

    public PaginatedMenu<T> renderer(BiFunction<T, Integer, ItemStack> renderer) {
        this.syncRenderer = Objects.requireNonNull(renderer, "renderer");
        this.asyncRenderer = null;
        return this;
    }

    /** Configures single-flight async per-slot rendering (displays {@code placeholder} immediately). */
    public PaginatedMenu<T> asyncRenderer(
            @Nullable ItemStack placeholder,
            BiFunction<T, Integer, CompletableFuture<@Nullable ItemStack>> renderer
    ) {
        this.asyncPlaceholder = placeholder;
        this.asyncRenderer = Objects.requireNonNull(renderer, "renderer");
        this.syncRenderer = null;
        return this;
    }

    public PaginatedMenu<T> onItemClick(@Nullable ItemClickHandler<T> handler) {
        this.onItemClick = handler;
        return this;
    }

    public PaginatedMenu<T> filter(@Nullable Predicate<T> filter) { this.initialFilter = filter; return this; }
    public PaginatedMenu<T> border(@Nullable ItemStack borderItem) { this.borderItem = borderItem; return this; }
    public PaginatedMenu<T> emptyItem(@Nullable ItemStack emptyItem) { this.emptyItem = emptyItem; return this; }
    public PaginatedMenu<T> onClose(@Nullable Consumer<Player> closeHandler) { this.closeHandler = closeHandler; return this; }

    public PaginatedMenu<T> navigationButtons(
            @Nullable ItemStack prevButton, @Nullable ItemStack nextButton, @Nullable ItemStack disabledPlaceholder
    ) {
        this.prevButton = prevButton;
        this.nextButton = nextButton;
        this.disabledNavItem = disabledPlaceholder;
        return this;
    }

    /** Adds a layout decoration whose optional click handler receives the live {@link PaginatedSession}. */
    public PaginatedMenu<T> decoration(
            char symbol, @Nullable ItemStack item, @Nullable BiConsumer<PaginatedSession<T>, MenuClick> onClick
    ) {
        decorations.add(new Decoration<>(symbol, item, onClick));
        return this;
    }

    /** Materializes a {@link MenuScreen} with Page 1 pre-populated before open (composable with {@link MenuNavigator}). */
    public MenuScreen asScreen() {
        ensureRendererConfigured();
        PaginatedSession<T> controller = new PaginatedSession<>(this, initialFilter);
        return buildInitialScreen(controller);
    }

    @TickThreadOnly
    public @Nullable PaginatedSession<T> open(Player player) {
        Objects.requireNonNull(player, "player");
        ensureRendererConfigured();
        PaginatedSession<T> controller = new PaginatedSession<>(this, initialFilter);
        MenuSession session = buildInitialScreen(controller).open(player);
        return session == null ? null : controller;
    }

    PaginatedSession<T> openWithSession(MenuSession session) {
        ensureRendererConfigured();
        PaginatedSession<T> controller = new PaginatedSession<>(this, initialFilter);
        controller.bind(session, true);
        return controller;
    }

    private MenuScreen buildInitialScreen(PaginatedSession<T> controller) {
        return PlaceholderEvalScope.call(() -> {
            if (syncSource != null) controller.reloadSyncFiltered();
            MenuScreen screen = MenuScreen.create(layout.kind(), titleFor(1, controller.totalPages()));
            if (scheduler != null) screen.scheduler(scheduler);
            if (borderItem != null) screen.fillSymbol(layout, symbols.border(), borderItem, null);
            for (int i = 0, n = decorations.size(); i < n; i++) {
                Decoration<T> dec = decorations.get(i);
                Consumer<MenuClick> click = dec.onClick() == null ? null : c -> dec.onClick().accept(controller, c);
                screen.fillSymbol(layout, dec.symbol(), dec.item(), click);
            }
            screen.fillSymbol(layout, symbols.prev(), controller.prevIcon(), click -> controller.prevPage());
            screen.fillSymbol(layout, symbols.next(), controller.nextIcon(), click -> controller.nextPage());
            boolean prePopulated = controller.populateInitialScreen(screen);
            screen.onClose(closeHandler);
            screen.onOpen(session -> controller.bind(session, !prePopulated));
            return screen;
        });
    }

    private void ensureRendererConfigured() {
        if (syncRenderer == null && asyncRenderer == null) {
            throw new IllegalStateException("PaginatedMenu requires either renderer(...) or asyncRenderer(...)");
        }
    }

    MenuLayout layout() { return layout; }
    PagedSymbols symbols() { return symbols; }
    @Nullable Supplier<List<T>> syncSource() { return syncSource; }
    @Nullable AsyncPageSource<T> asyncSource() { return asyncSource; }
    @Nullable BiFunction<T, Integer, ItemStack> syncRenderer() { return syncRenderer; }
    @Nullable BiFunction<T, Integer, CompletableFuture<@Nullable ItemStack>> asyncRenderer() { return asyncRenderer; }
    @Nullable ItemStack asyncPlaceholder() { return asyncPlaceholder; }
    @Nullable ItemClickHandler<T> onItemClick() { return onItemClick; }
    @Nullable ItemStack prevButton() { return prevButton; }
    @Nullable ItemStack nextButton() { return nextButton; }
    @Nullable ItemStack disabledNavItem() { return disabledNavItem; }
    @Nullable ItemStack emptyItem() { return emptyItem; }
    @Nullable AetherScheduler scheduler() { return scheduler; }
    Component titleFor(int pageOneBased, int totalPages) { return titleFactory.apply(pageOneBased, totalPages); }
}
