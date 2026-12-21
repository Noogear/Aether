package com.aether.engine.ui.view;

import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.engine.text.PlaceholderEvalScope;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.ui.menu.MenuLayout;
import com.aether.engine.ui.menu.MenuScreen;
import com.aether.engine.ui.menu.MenuSession;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Flicker-free multi-tab container menu switching named tab views in-place inside a single
 * {@link MenuSession} (atomic title update + dirty slot diff, zero close/reopen).
 * Supports both shared-frame content slots ({@link #of(MenuLayout, char)}) and free-layout tabs
 * ({@link #of(MenuKind)}) where each tab owns the entire non-button canvas.
 */
public final class TabMenu {

    public record TabSpec(
            String id,
            Component title,
            int buttonSlot,
            ItemStack activeIcon,
            ItemStack inactiveIcon,
            BiConsumer<TabSession, MenuSession> contentRenderer
    ) {
        public TabSpec {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(activeIcon, "activeIcon");
            Objects.requireNonNull(inactiveIcon, "inactiveIcon");
            Objects.requireNonNull(contentRenderer, "contentRenderer");
        }
    }

    /** Live controller for an open {@link TabMenu}. */
    @TickThreadOnly
    public static final class TabSession {
        private final TabMenu owner;
        private final int[] clearSlots;
        private @Nullable MenuSession session;
        private String activeTabId;
        private @Nullable Component lastTitle;

        private TabSession(TabMenu owner, String initialTabId) {
            this.owner = owner;
            this.clearSlots = owner.resolveClearSlots();
            this.activeTabId = initialTabId;
        }

        void bind(MenuSession session) {
            this.session = session;
            TabSpec spec = owner.tabs.get(activeTabId);
            this.lastTitle = spec != null ? spec.title() : Component.empty();
            renderActiveTab(false);
        }

        public String activeTabId() { return activeTabId; }
        public @Nullable MenuSession session() { return session; }

        /** Switches to {@code tabId} in-place with zero flicker. */
        public boolean switchTab(String tabId) {
            if (!owner.tabs.containsKey(Objects.requireNonNull(tabId, "tabId")) || tabId.equals(activeTabId)) {
                return false;
            }
            activeTabId = tabId;
            renderActiveTab(true);
            return true;
        }

        public void refresh() { renderActiveTab(true); }

        private void renderActiveTab(boolean allowTitleUpdate) {
            MenuSession live = this.session;
            if (live == null || live.isClosed()) return;
            PlaceholderEvalScope.run(() -> renderTabBody(live, allowTitleUpdate));
        }

        private void renderTabBody(MenuSession live, boolean allowTitleUpdate) {
            live.invalidateAllAsyncSlots();
            for (int i = 0; i < clearSlots.length; i++) live.clearSlotWithHandler(clearSlots[i]);
            for (TabSpec tab : owner.tabs.values()) {
                boolean active = tab.id().equals(activeTabId);
                live.updateSlot(tab.buttonSlot(), active ? tab.activeIcon() : tab.inactiveIcon());
            }
            TabSpec current = Objects.requireNonNull(owner.tabs.get(activeTabId));
            current.contentRenderer().accept(this, live);
            if (allowTitleUpdate && !current.title().equals(lastTitle)) {
                lastTitle = current.title();
                live.updateTitle(current.title());
            } else {
                live.broadcastChanges();
            }
        }
    }

    private final MenuKind kind;
    private final int @Nullable [] explicitContentSlots;
    private final Map<String, TabSpec> tabs = new LinkedHashMap<>();
    private @Nullable String defaultTabId;
    private @Nullable ItemStack borderItem;
    private @Nullable Consumer<Player> closeHandler;

    private TabMenu(MenuKind kind, int @Nullable [] explicitContentSlots) {
        this.kind = Objects.requireNonNull(kind, "kind");
        this.explicitContentSlots = explicitContentSlots == null ? null : explicitContentSlots.clone();
    }

    /** Shared-frame tab menu: only slots mapped to {@code contentSymbol} are cleared between tabs. */
    public static TabMenu of(MenuLayout layout, char contentSymbol) {
        Objects.requireNonNull(layout, "layout");
        return new TabMenu(layout.kind(), layout.slotsOf(contentSymbol));
    }

    /** Free-layout tab menu: every non-tab-button slot is cleared on tab switch so each tab can use its own layout. */
    public static TabMenu of(MenuKind kind) {
        return new TabMenu(kind, null);
    }

    public TabMenu tab(TabSpec spec) {
        Objects.requireNonNull(spec, "spec");
        if (spec.buttonSlot() < 0 || spec.buttonSlot() >= kind.size()) {
            throw new IndexOutOfBoundsException("Tab button slot out of bounds: " + spec.buttonSlot());
        }
        tabs.put(spec.id(), spec);
        if (defaultTabId == null) defaultTabId = spec.id();
        return this;
    }

    public TabMenu defaultTab(String tabId) {
        if (!tabs.containsKey(Objects.requireNonNull(tabId, "tabId"))) {
            throw new IllegalArgumentException("Unknown default tab: " + tabId);
        }
        this.defaultTabId = tabId;
        return this;
    }

    public TabMenu border(@Nullable ItemStack borderItem) { this.borderItem = borderItem; return this; }
    public TabMenu onClose(@Nullable Consumer<Player> closeHandler) { this.closeHandler = closeHandler; return this; }

    public MenuScreen asScreen() {
        String initial = requireDefaultTab();
        TabSession controller = new TabSession(this, initial);
        return buildScreen(controller);
    }

    @TickThreadOnly
    public @Nullable TabSession open(Player player) {
        Objects.requireNonNull(player, "player");
        String initial = requireDefaultTab();
        TabSession controller = new TabSession(this, initial);
        MenuSession session = buildScreen(controller).open(player);
        return session == null ? null : controller;
    }

    TabSession openWithSession(MenuSession session) {
        TabSession controller = new TabSession(this, requireDefaultTab());
        controller.bind(session);
        return controller;
    }

    private int[] resolveClearSlots() {
        if (explicitContentSlots != null) return explicitContentSlots.clone();
        int total = kind.size();
        boolean[] preserve = new boolean[total];
        int preserved = borderItem != null ? markBorderSlots(preserve) : 0;
        for (TabSpec tab : tabs.values()) {
            if (!preserve[tab.buttonSlot()]) { preserve[tab.buttonSlot()] = true; preserved++; }
        }
        int[] out = new int[total - preserved];
        for (int i = 0, w = 0; i < total; i++) { if (!preserve[i]) out[w++] = i; }
        return out;
    }

    private int markBorderSlots(boolean[] preserve) {
        int rows = kind.rows(), cols = kind.columns();
        int count = 0;
        for (int i = 0; i < preserve.length; i++) {
            int r = i / cols, c = i % cols;
            if (r == 0 || r == rows - 1 || c == 0 || c == cols - 1) { preserve[i] = true; count++; }
        }
        return count;
    }

    private MenuScreen buildScreen(TabSession controller) {
        TabSpec initialSpec = Objects.requireNonNull(tabs.get(controller.activeTabId()));
        MenuScreen screen = MenuScreen.create(kind, initialSpec.title());
        if (borderItem != null) screen.fillBorder(borderItem);
        for (TabSpec tab : tabs.values()) {
            boolean active = tab.id().equals(controller.activeTabId());
            screen.slot(tab.buttonSlot(), active ? tab.activeIcon() : tab.inactiveIcon(), c -> controller.switchTab(tab.id()));
        }
        screen.onClose(closeHandler);
        screen.onOpen(controller::bind);
        return screen;
    }

    private String requireDefaultTab() {
        if (defaultTabId == null || tabs.isEmpty()) {
            throw new IllegalStateException("TabMenu requires at least one tab");
        }
        return defaultTabId;
    }
}
