package com.aether.engine.ui.menu;

import ca.spottedleaf.moonrise.common.util.TickThread;
import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.ui.inventory.SharedVirtualInventory;
import io.papermc.paper.adventure.PaperAdventure;
import net.kyori.adventure.text.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.SimpleMenuProvider;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Reusable, zero-SparrowUI, zero-NMS-leak container menu builder backed directly by NMS
 * {@link NativeContainerMenu}. Composable by higher-level views strictly via public APIs.
 */
public final class MenuScreen {

    public static final long DEFAULT_CLICK_THROTTLE_MS = 50L;
    public static final int LOWER_CANVAS_SLOTS = 36;

    /** Configuration for an interactive player-accessible staging/submission slot. */
    public record StagingSpec(
            Predicate<ItemStack> filter,
            int maxStackSize,
            @Nullable BiConsumer<MenuSession, Integer> onChange
    ) {
        public StagingSpec {
            Objects.requireNonNull(filter, "filter");
            maxStackSize = Math.max(1, Math.min(99, maxStackSize));
        }
    }

    private final MenuKind kind;
    private final Component title;
    private final boolean mergedLowerCanvas;
    private final @Nullable ItemStack[] items;
    private final @Nullable Consumer<MenuClick>[] handlers;
    private final @Nullable StagingSpec[] stagingSpecs;
    private final List<MenuScreenConfig.SharedBinding> sharedBindings = new ArrayList<>();
    private final List<MenuScreenConfig.AsyncSlotSpec> asyncSlots = new ArrayList<>();
    private @Nullable AetherScheduler scheduler;
    private @Nullable Consumer<Player> closeHandler;
    private @Nullable Consumer<MenuClick> playerInventoryClickHandler;
    private @Nullable BiConsumer<Player, List<ItemStack>> stagingOverflowHandler;
    private @Nullable Consumer<MenuSession> openListener;
    private boolean allowPlayerInventory;
    private boolean returnStagingOnClose = true;
    private long clickThrottleMillis = DEFAULT_CLICK_THROTTLE_MS;

    @SuppressWarnings("unchecked")
    private MenuScreen(MenuKind kind, Component title, boolean mergedLowerCanvas) {
        this.kind = Objects.requireNonNull(kind, "kind");
        this.title = Objects.requireNonNull(title, "title");
        this.mergedLowerCanvas = mergedLowerCanvas;
        int total = kind.size() + (mergedLowerCanvas ? LOWER_CANVAS_SLOTS : 0);
        this.items = new ItemStack[total];
        this.handlers = (Consumer<MenuClick>[]) new Consumer<?>[total];
        this.stagingSpecs = new StagingSpec[kind.size()];
    }

    public static MenuScreen create(int rows, Component title) { return new MenuScreen(MenuKind.chestRows(rows), title, false); }
    public static MenuScreen create(MenuKind kind, Component title) { return new MenuScreen(kind, title, false); }
    public static MenuScreen createMerged(MenuKind kind, Component title) { return new MenuScreen(kind, title, true); }
    public static MenuScreen fromLayout(MenuLayout layout, Component title) {
        return new MenuScreen(Objects.requireNonNull(layout, "layout").kind(), title, false);
    }

    public MenuKind kind() { return kind; }
    public int rows() { return kind.rows(); }
    public int size() { return items.length; }
    public int topSize() { return kind.size(); }
    public boolean isMergedLowerCanvas() { return mergedLowerCanvas; }
    public Component title() { return title; }

    public MenuScreen scheduler(AetherScheduler scheduler) {
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        return this;
    }

    public MenuScreen slot(int index, @Nullable ItemStack item, @Nullable Consumer<MenuClick> onClick) {
        checkSlot(index);
        if (index < stagingSpecs.length) stagingSpecs[index] = null;
        items[index] = item;
        handlers[index] = onClick;
        return this;
    }

    public MenuScreen item(int index, @Nullable ItemStack item) { return slot(index, item, null); }

    public MenuScreen asyncSlot(
            int index, @Nullable ItemStack placeholder,
            Supplier<CompletableFuture<@Nullable ItemStack>> futureFactory, @Nullable Consumer<MenuClick> onClick
    ) {
        checkSlot(index);
        slot(index, placeholder, onClick);
        asyncSlots.add(new MenuScreenConfig.AsyncSlotSpec(index, placeholder, Objects.requireNonNull(futureFactory, "futureFactory")));
        return this;
    }

    public MenuScreen stagingSlot(
            int index, Predicate<ItemStack> filter, int maxStackSize, @Nullable BiConsumer<MenuSession, Integer> onChange
    ) {
        checkTopSlot(index);
        items[index] = null;
        handlers[index] = null;
        stagingSpecs[index] = new StagingSpec(filter, maxStackSize, onChange);
        return this;
    }

    public MenuScreen stagingSlot(int index, Predicate<ItemStack> filter) { return stagingSlot(index, filter, 64, null); }

    /** Binds a slice of a multi-viewer {@link SharedVirtualInventory} to top slots starting at {@code menuSlotOffset}. */
    public MenuScreen bindSharedInventory(int menuSlotOffset, SharedVirtualInventory shared, int virtualOffset, int length) {
        Objects.requireNonNull(shared, "shared");
        if (length < 1 || menuSlotOffset < 0 || menuSlotOffset + length > kind.size()
                || virtualOffset < 0 || virtualOffset + length > shared.size()) {
            throw new IndexOutOfBoundsException("Invalid shared inventory slice binding");
        }
        sharedBindings.add(new MenuScreenConfig.SharedBinding(menuSlotOffset, shared, virtualOffset, length));
        return this;
    }

    public MenuScreen bindSharedInventory(int menuSlotOffset, SharedVirtualInventory shared) {
        return bindSharedInventory(menuSlotOffset, shared, 0, shared.size());
    }

    public MenuScreen fillSymbol(MenuLayout layout, char symbol, @Nullable ItemStack item, @Nullable Consumer<MenuClick> onClick) {
        Objects.requireNonNull(layout, "layout");
        if (layout.kind() != this.kind) {
            throw new IllegalArgumentException("Layout kind (" + layout.kind() + ") != screen kind (" + this.kind + ")");
        }
        int[] slots = layout.rawSlotsOf(symbol);
        if (slots != null) {
            for (int i = 0; i < slots.length; i++) slot(slots[i], item, onClick);
        }
        return this;
    }

    public MenuScreen fillBorder(ItemStack filler) {
        Objects.requireNonNull(filler, "filler");
        int rows = kind.rows(), cols = kind.columns();
        for (int i = 0, total = kind.size(); i < total; i++) {
            int r = i / cols, c = i % cols;
            if ((r == 0 || r == rows - 1 || c == 0 || c == cols - 1) && items[i] == null && stagingSpecs[i] == null) {
                items[i] = filler;
            }
        }
        return this;
    }

    public MenuScreen allowPlayerInventory(boolean allowed) { this.allowPlayerInventory = allowed; return this; }
    public MenuScreen returnStagingOnClose(boolean returnItems) { this.returnStagingOnClose = returnItems; return this; }
    public MenuScreen clickThrottleMillis(long millis) { this.clickThrottleMillis = Math.max(0L, millis); return this; }
    public MenuScreen onClose(@Nullable Consumer<Player> onClose) { this.closeHandler = onClose; return this; }
    public MenuScreen onPlayerInventoryClick(@Nullable Consumer<MenuClick> handler) { this.playerInventoryClickHandler = handler; return this; }
    public MenuScreen onStagingOverflow(@Nullable BiConsumer<Player, List<ItemStack>> handler) { this.stagingOverflowHandler = handler; return this; }

    /** Registers a callback invoked immediately after a live {@link MenuSession} opens for a viewer. */
    public MenuScreen onOpen(Consumer<MenuSession> listener) {
        Objects.requireNonNull(listener, "listener");
        Consumer<MenuSession> prev = this.openListener;
        this.openListener = prev == null ? listener : s -> { prev.accept(s); listener.accept(s); };
        return this;
    }

    @TickThreadOnly
    public @Nullable MenuSession open(Player player) { return open(player, null); }

    /** Opens this screen with a per-open close listener without mutating this reusable builder. */
    @TickThreadOnly
    public @Nullable MenuSession open(Player player, @Nullable Consumer<Player> extraCloseHook) {
        Objects.requireNonNull(player, "player");
        ServerPlayer nmsPlayer = ((CraftPlayer) player).getHandle();
        TickThread.ensureTickThread(nmsPlayer, "Cannot open MenuScreen off entity tick thread");
        MenuScreenConfig.Snapshot config = new MenuScreenConfig.Snapshot(
                kind, mergedLowerCanvas, items.clone(), handlers.clone(), stagingSpecs.clone(),
                List.copyOf(sharedBindings), scheduler, combineClose(closeHandler, extraCloseHook),
                playerInventoryClickHandler, stagingOverflowHandler,
                allowPlayerInventory, returnStagingOnClose, clickThrottleMillis * 1_000_000L
        );
        AtomicReference<@Nullable NativeContainerMenu> created = new AtomicReference<>();
        nmsPlayer.openMenu(new SimpleMenuProvider(
                (syncId, inv, p) -> {
                    NativeContainerMenu menu = new NativeContainerMenu(syncId, inv, config);
                    created.set(menu);
                    return menu;
                },
                PaperAdventure.asVanilla(title)
        ));
        NativeContainerMenu session = created.get();
        if (session != null) {
            for (int i = 0, n = asyncSlots.size(); i < n; i++) {
                MenuScreenConfig.AsyncSlotSpec spec = asyncSlots.get(i);
                session.renderInitialAsyncSlot(spec.slot(), spec.placeholder(), spec.futureFactory().get());
            }
            if (openListener != null) openListener.accept(session);
        }
        return session;
    }

    private static @Nullable Consumer<Player> combineClose(@Nullable Consumer<Player> a, @Nullable Consumer<Player> b) {
        if (a == null) return b;
        if (b == null) return a;
        return p -> { a.accept(p); b.accept(p); };
    }

    private void checkSlot(int index) {
        if (index < 0 || index >= items.length) throw new IndexOutOfBoundsException("Slot " + index + " out of bounds for size " + items.length);
    }

    private void checkTopSlot(int index) {
        if (index < 0 || index >= stagingSpecs.length) throw new IndexOutOfBoundsException("Top slot " + index + " out of bounds for topSize " + stagingSpecs.length);
    }
}
