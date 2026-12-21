package com.aether.engine.ui.view;

import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.engine.text.PlaceholderEvalScope;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.menu.MenuLayout;
import com.aether.engine.ui.menu.MenuScreen;
import com.aether.engine.ui.menu.MenuSession;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Smooth row-by-row vertical scrolling container menu scrolling 1 row at a time over a
 * configurable rectangular viewport inside a single {@link MenuSession}, composable with
 * {@link MenuNavHub} via {@link #asScreen()}.
 *
 * @param <T> domain item type
 */
public final class ScrollMenu<T> {

    /** Explicit layout symbols mapping viewport, scroll buttons, and border slots. */
    public record ScrollSymbols(char viewport, char up, char down, char border) {}

    /** Live scroll controller mutating the viewport in-place. */
    @TickThreadOnly
    public static final class ScrollSession<T> {
        private final ScrollMenu<T> owner;
        private final int[] viewportSlots;
        private final int viewportCols;
        private final int viewportRows;
        private List<T> items = List.of();
        private int rowOffset;
        private @Nullable MenuSession session;

        private ScrollSession(ScrollMenu<T> owner) {
            this.owner = owner;
            this.viewportSlots = owner.layout.slotsOf(owner.viewportSymbol);
            this.viewportCols = owner.viewportColumns;
            this.viewportRows = Math.max(1, viewportSlots.length / viewportCols);
        }

        void bind(MenuSession session) {
            this.session = session;
            refresh();
        }

        public int rowOffset() { return rowOffset; }
        public @Nullable MenuSession session() { return session; }

        public int maxRowOffset() {
            int totalRows = (items.size() + viewportCols - 1) / viewportCols;
            return Math.max(0, totalRows - viewportRows);
        }

        public boolean canScrollUp() { return rowOffset > 0; }
        public boolean canScrollDown() { return rowOffset < maxRowOffset(); }

        public boolean scrollUp() { return canScrollUp() && scrollTo(rowOffset - 1); }
        public boolean scrollDown() { return canScrollDown() && scrollTo(rowOffset + 1); }

        public boolean scrollTo(int targetRow) {
            int clamped = Math.max(0, Math.min(maxRowOffset(), targetRow));
            if (clamped == rowOffset) return false;
            rowOffset = clamped;
            renderInPlace();
            return true;
        }

        public void refresh() {
            List<T> loaded = owner.itemSource.get();
            items = loaded == null ? List.of() : loaded;
            rowOffset = Math.max(0, Math.min(maxRowOffset(), rowOffset));
            renderInPlace();
        }

        private void renderInPlace() {
            MenuSession live = this.session;
            if (live == null || live.isClosed()) return;
            PlaceholderEvalScope.run(() -> renderViewport(live));
        }

        private void renderViewport(MenuSession live) {
            var renderer = Objects.requireNonNull(owner.renderer);
            int startIndex = rowOffset * viewportCols;
            for (int i = 0; i < viewportSlots.length; i++) {
                int slot = viewportSlots[i];
                int dataIdx = startIndex + i;
                if (dataIdx < items.size()) {
                    T elem = items.get(dataIdx);
                    Consumer<MenuClick> click = owner.onItemClick == null ? null
                            : c -> owner.onItemClick.accept(elem, c);
                    live.setSlot(slot, renderer.apply(elem, dataIdx), click);
                } else {
                    live.clearSlotWithHandler(slot);
                }
            }
            if (owner.upSlot >= 0) live.updateSlot(owner.upSlot, canScrollUp() ? owner.upButton : owner.disabledButton);
            if (owner.downSlot >= 0) live.updateSlot(owner.downSlot, canScrollDown() ? owner.downButton : owner.disabledButton);
            live.broadcastChanges();
        }
    }

    private final MenuLayout layout;
    private final char viewportSymbol;
    private final char borderSymbol;
    private final int viewportColumns;
    private final int upSlot;
    private final int downSlot;
    private Component title = Component.text("Scroll");
    private Supplier<List<T>> itemSource = List::of;
    private @Nullable BiFunction<T, Integer, ItemStack> renderer;
    private @Nullable BiConsumer<T, MenuClick> onItemClick;
    private @Nullable ItemStack borderItem;
    private @Nullable ItemStack upButton;
    private @Nullable ItemStack downButton;
    private @Nullable ItemStack disabledButton;
    private @Nullable Consumer<Player> closeHandler;

    private ScrollMenu(MenuLayout layout, int viewportColumns, ScrollSymbols symbols) {
        this.layout = Objects.requireNonNull(layout, "layout");
        Objects.requireNonNull(symbols, "symbols");
        this.viewportSymbol = symbols.viewport();
        this.borderSymbol = symbols.border();
        if (viewportColumns < 1) throw new IllegalArgumentException("viewportColumns must be >= 1");
        if (layout.countOf(viewportSymbol) == 0) throw new IllegalArgumentException("No viewport slots for '" + viewportSymbol + "'");
        this.viewportColumns = viewportColumns;
        this.upSlot = layout.firstSlot(symbols.up());
        this.downSlot = layout.firstSlot(symbols.down());
    }

    /** Creates a scroll menu using explicit layout symbols for viewport, scroll buttons, and border. */
    public static <T> ScrollMenu<T> builder(MenuLayout layout, int viewportColumns, ScrollSymbols symbols) {
        return new ScrollMenu<>(layout, viewportColumns, symbols);
    }

    public ScrollMenu<T> title(Component title) { this.title = Objects.requireNonNull(title, "title"); return this; }
    public ScrollMenu<T> items(List<T> items) {
        List<T> copy = List.copyOf(items);
        this.itemSource = () -> copy;
        return this;
    }
    public ScrollMenu<T> items(Supplier<List<T>> source) { this.itemSource = Objects.requireNonNull(source, "source"); return this; }
    public ScrollMenu<T> renderer(BiFunction<T, Integer, ItemStack> renderer) { this.renderer = Objects.requireNonNull(renderer, "renderer"); return this; }
    public ScrollMenu<T> onItemClick(@Nullable BiConsumer<T, MenuClick> onClick) { this.onItemClick = onClick; return this; }
    public ScrollMenu<T> border(@Nullable ItemStack border) { this.borderItem = border; return this; }
    public ScrollMenu<T> onClose(@Nullable Consumer<Player> closeHandler) { this.closeHandler = closeHandler; return this; }

    public ScrollMenu<T> scrollButtons(@Nullable ItemStack up, @Nullable ItemStack down, @Nullable ItemStack disabled) {
        this.upButton = up;
        this.downButton = down;
        this.disabledButton = disabled;
        return this;
    }

    /** Materializes a composable {@link MenuScreen} (compatible with {@link MenuNavHub}). */
    public MenuScreen asScreen() {
        Objects.requireNonNull(renderer, "renderer must be configured");
        return buildScreen(new ScrollSession<>(this));
    }

    @TickThreadOnly
    public @Nullable ScrollSession<T> open(Player player) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(renderer, "renderer must be configured");
        ScrollSession<T> controller = new ScrollSession<>(this);
        return buildScreen(controller).open(player) == null ? null : controller;
    }

    ScrollSession<T> openWithSession(MenuSession session) {
        Objects.requireNonNull(renderer, "renderer must be configured");
        ScrollSession<T> controller = new ScrollSession<>(this);
        controller.bind(session);
        return controller;
    }

    private MenuScreen buildScreen(ScrollSession<T> controller) {
        MenuScreen screen = MenuScreen.create(layout.kind(), title);
        if (borderItem != null) screen.fillSymbol(layout, borderSymbol, borderItem, null);
        if (upSlot >= 0) screen.slot(upSlot, disabledButton, c -> controller.scrollUp());
        if (downSlot >= 0) screen.slot(downSlot, disabledButton, c -> controller.scrollDown());
        screen.onClose(closeHandler);
        screen.onOpen(controller::bind);
        return screen;
    }
}
