package com.aether.engine.ui.view.internal;

import com.aether.engine.item.ItemSpec;
import com.aether.engine.text.TextParams;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.ui.view.core.QueryFilterState;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.core.ViewDataSource.PrevSnapshot;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Engine-internal {@link TextParams} view exposing all 13 declarative view parameter namespaces
 * (including {@code scroll.*}, {@code input.*}, and {@code @<sourceId>} qualifiers) via immutable
 * dispatch tables.
 */
public final class ViewParams implements TextParams {

    @FunctionalInterface
    private interface Resolver {
        @Nullable String resolve(ViewParams self, String suffix, @Nullable String qualifier);
    }

    /** View-level metadata exposed to {@code {menu.*}} placeholders. */
    public record ViewMeta(
            String menuId, @Nullable MenuKind kind, String viewMode, String layoutId, int layoutCount,
            int refreshCount, boolean canBack, int depth
    ) {}

    /** Per-slot render metadata exposed to {@code {slot.*}} placeholders. */
    public record SlotSnapshot(
            int raw, int cols, char symbol, int count,
            int index, int globalIndex, boolean hasItem, boolean armed
    ) {}

    /** Per-source pagination and scroll state exposed to {@code {source.*}} placeholders. */
    public record SourceSnapshot(
            String sourceId, int filteredCount, int totalCount, int pageItems,
            boolean loading, int offset, int windowSize, int scrollStep, QueryFilterState filter
    ) {
        public int pageIndex() { return windowSize > 0 ? offset / windowSize : 0; }
        public int totalPages() { return windowSize > 0 ? Math.max(1, (filteredCount + windowSize - 1) / windowSize) : 1; }
        public int maxScrollOffset() { return Math.max(0, filteredCount - Math.max(1, windowSize)); }
    }

    /** Immutable session state snapshot bound into {@link ViewParams} during rendering and action evaluation. */
    public record Snapshot(
            ViewMeta meta, @Nullable Player viewer, Map<String, String> args, Map<String, String> vars,
            Set<String> untrustedVars, Map<String, String> inputs, PrevSnapshot prev,
            Function<@Nullable String, @Nullable SourceSnapshot> sourceLookup
    ) {}

    private static final Map<String, Function<ViewMeta, String>> MENU_FIELDS = Map.ofEntries(
            Map.entry("id", ViewMeta::menuId),
            Map.entry("mode", ViewMeta::viewMode),
            Map.entry("kind", m -> m.kind() != null ? m.kind().name() : m.viewMode()),
            Map.entry("rows", m -> m.kind() != null ? String.valueOf(m.kind().rows()) : "0"),
            Map.entry("cols", m -> m.kind() != null ? String.valueOf(m.kind().columns()) : "0"),
            Map.entry("size", m -> m.kind() != null ? String.valueOf(m.kind().size()) : "0"),
            Map.entry("layout", ViewMeta::layoutId),
            Map.entry("layouts", m -> String.valueOf(m.layoutCount())),
            Map.entry("refresh_count", m -> String.valueOf(m.refreshCount())),
            Map.entry("can_back", m -> String.valueOf(m.canBack())),
            Map.entry("depth", m -> String.valueOf(m.depth()))
    );

    private static final Map<String, Function<SlotSnapshot, String>> SLOT_FIELDS = Map.ofEntries(
            Map.entry("raw", s -> String.valueOf(s.raw())),
            Map.entry("row", s -> String.valueOf(s.raw() / s.cols())),
            Map.entry("col", s -> String.valueOf(s.raw() % s.cols())),
            Map.entry("symbol", s -> String.valueOf(s.symbol())),
            Map.entry("count", s -> String.valueOf(s.count())),
            Map.entry("index", s -> String.valueOf(s.index())),
            Map.entry("number", s -> String.valueOf(s.index() + 1)),
            Map.entry("global_index", s -> String.valueOf(s.globalIndex())),
            Map.entry("global_number", s -> String.valueOf(s.globalIndex() + 1)),
            Map.entry("is_first", s -> String.valueOf(s.index() == 0)),
            Map.entry("is_last", s -> String.valueOf(s.index() == s.count() - 1)),
            Map.entry("is_center", s -> String.valueOf(s.index() == s.count() / 2)),
            Map.entry("has_item", s -> String.valueOf(s.hasItem())),
            Map.entry("armed", s -> String.valueOf(s.armed()))
    );

    private static final Map<String, Function<SourceSnapshot, String>> SOURCE_FIELDS = Map.of(
            "id", SourceSnapshot::sourceId,
            "count", s -> String.valueOf(s.filteredCount()),
            "total", s -> String.valueOf(s.totalCount()),
            "page_items", s -> String.valueOf(s.pageItems()),
            "loading", s -> String.valueOf(s.loading()),
            "empty", s -> String.valueOf(s.filteredCount() == 0 && !s.loading())
    );

    private static final Map<String, Function<SourceSnapshot, String>> PAGE_FIELDS = Map.of(
            "current", s -> String.valueOf(s.pageIndex() + 1),
            "total", s -> String.valueOf(s.totalPages()),
            "size", s -> String.valueOf(s.windowSize()),
            "has_prev", s -> String.valueOf(s.pageIndex() > 0),
            "has_next", s -> String.valueOf(s.pageIndex() + 1 < s.totalPages()),
            "is_first", s -> String.valueOf(s.pageIndex() == 0),
            "is_last", s -> String.valueOf(s.pageIndex() + 1 >= s.totalPages())
    );

    private static final Map<String, Function<SourceSnapshot, String>> SCROLL_FIELDS = Map.of(
            "offset", s -> String.valueOf(s.offset()),
            "max", s -> String.valueOf(s.maxScrollOffset()),
            "step", s -> String.valueOf(s.scrollStep()),
            "start", s -> String.valueOf(s.filteredCount() == 0 ? 0 : s.offset() + 1),
            "end", s -> String.valueOf(s.filteredCount() == 0 ? 0 : Math.min(s.filteredCount(), s.offset() + s.pageItems())),
            "has_prev", s -> String.valueOf(s.offset() > 0),
            "has_next", s -> String.valueOf(s.offset() < s.maxScrollOffset()),
            "is_first", s -> String.valueOf(s.offset() == 0),
            "is_last", s -> String.valueOf(s.offset() >= s.maxScrollOffset())
    );

    private static final Map<String, Function<QueryFilterState, String>> FILTER_FIELDS = Map.of(
            "active", f -> String.valueOf(!f.isEmpty()),
            "has_query", f -> String.valueOf(f.hasQuery()),
            "query", QueryFilterState::query,
            "has_category", f -> String.valueOf(f.hasCategory()),
            "category", f -> f.category() != null ? f.category() : "",
            "has_sort", f -> String.valueOf(f.sortKey() != null),
            "sort", f -> f.sortKey() != null ? f.sortKey() : "",
            "ascending", f -> String.valueOf(f.ascending())
    );

    private static final Map<String, Resolver> DISPATCH = Map.ofEntries(
            Map.entry("menu", (s, k, q) -> apply(MENU_FIELDS.get(k), s.view.meta())),
            Map.entry("player", (s, k, q) -> s.resolvePlayer(k)),
            Map.entry("slot", (s, k, q) -> s.slot != null ? apply(SLOT_FIELDS.get(k), s.slot) : null),
            Map.entry("source", (s, k, q) -> s.resolveFromSource(SOURCE_FIELDS.get(k), q)),
            Map.entry("page", (s, k, q) -> s.resolveFromSource(PAGE_FIELDS.get(k), q)),
            Map.entry("scroll", (s, k, q) -> s.resolveFromSource(SCROLL_FIELDS.get(k), q)),
            Map.entry("filter", (s, k, q) -> s.resolveFilter(k, q)),
            Map.entry("item", (s, k, q) -> s.itemParams != null ? s.itemParams.string("item." + k) : null),
            Map.entry("click", (s, k, q) -> s.resolveClick(k)),
            Map.entry("arg", (s, k, q) -> s.view.args().get(k)),
            Map.entry("prev", (s, k, q) -> s.resolvePrev(k)),
            Map.entry("var", (s, k, q) -> s.view.vars().get(k)),
            Map.entry("input", (s, k, q) -> s.view.inputs().get(k))
    );

    private final Snapshot view;
    private final @Nullable String defaultSourceId;
    private final @Nullable SlotSnapshot slot;
    private final @Nullable TextParams itemParams;
    private final @Nullable TextParams entryParams;
    private final @Nullable MenuClick click;

    public ViewParams(
            Snapshot view, @Nullable String defaultSourceId, @Nullable SlotSnapshot slot,
            @Nullable Entry entry, @Nullable MenuClick click
    ) {
        this.view = view;
        this.defaultSourceId = defaultSourceId;
        this.slot = slot;
        this.itemParams = (entry != null && entry.prototype() != null)
                ? ItemSpec.itemParams(entry.prototype(), entry.customId()) : null;
        this.entryParams = entry != null ? entry.params() : null;
        this.click = click;
    }

    @Override
    public @Nullable String string(String key) {
        int dot = key.indexOf('.');
        if (dot <= 0 || dot >= key.length() - 1) return null;
        String head = key.substring(0, dot);
        String suffix = key.substring(dot + 1);
        int at = head.indexOf('@');
        String ns = at > 0 ? head.substring(0, at) : head;
        String qualifier = (at > 0 && at + 1 < head.length()) ? head.substring(at + 1) : null;
        Resolver resolver = DISPATCH.get(ns);
        if (resolver != null) return resolver.resolve(this, suffix, qualifier);
        return entryParams != null ? entryParams.string(key) : null;
    }

    @Override
    public @Nullable Component component(String key) {
        if ("item.name".equals(key)) return itemParams != null ? itemParams.component(key) : null;
        return entryParams != null && !isBuiltinKey(key) ? entryParams.component(key) : null;
    }

    @Override
    public @Nullable List<Component> lines(String key) {
        if ("item.lore".equals(key)) return itemParams != null ? itemParams.lines(key) : null;
        return entryParams != null && !isBuiltinKey(key) ? entryParams.lines(key) : null;
    }

    @Override
    public boolean isUntrusted(String key) {
        if (key.startsWith("input.")) return true;
        if ("filter.query".equals(key) || (key.startsWith("filter@") && key.endsWith(".query"))) return true;
        if (key.startsWith("var.")) return view.untrustedVars().contains(key.substring(4));
        return entryParams != null && !isBuiltinKey(key) && entryParams.isUntrusted(key);
    }

    private boolean isBuiltinKey(String key) {
        int dot = key.indexOf('.');
        if (dot <= 0) return false;
        String head = key.substring(0, dot);
        int at = head.indexOf('@');
        return DISPATCH.containsKey(at > 0 ? head.substring(0, at) : head);
    }

    private @Nullable String resolvePlayer(String k) {
        Player p = view.viewer();
        if (p == null) return null;
        if ("name".equals(k)) return p.getName();
        return "uuid".equals(k) ? p.getUniqueId().toString() : null;
    }

    private @Nullable String resolveFromSource(@Nullable Function<SourceSnapshot, String> fn, @Nullable String qualifier) {
        if (fn == null) return null;
        SourceSnapshot src = lookupSource(qualifier);
        return src != null ? fn.apply(src) : null;
    }

    private @Nullable String resolveFilter(String k, @Nullable String qualifier) {
        SourceSnapshot src = lookupSource(qualifier);
        if (src == null) return null;
        if (k.startsWith("tag.")) return src.filter().tag(k.substring(4));
        return apply(FILTER_FIELDS.get(k), src.filter());
    }

    private @Nullable String resolveClick(String k) {
        MenuClick c = this.click;
        if (c == null) return null;
        if ("type".equals(k)) return c.action().name();
        if ("is_shift".equals(k)) return String.valueOf(c.isShiftClick());
        return "hotbar".equals(k) ? String.valueOf(c.hotbarButton() >= 0 ? c.hotbarButton() + 1 : 0) : null;
    }

    private @Nullable String resolvePrev(String k) {
        PrevSnapshot prev = view.prev();
        if (k.startsWith("arg.")) return prev.args().get(k.substring(4));
        if (k.startsWith("var.")) return prev.vars().get(k.substring(4));
        if ("exists".equals(k)) return String.valueOf(prev.exists());
        if (!prev.exists()) return null;
        if ("menu".equals(k)) return prev.menuId();
        if ("layout".equals(k)) return prev.layoutId();
        return "page".equals(k) ? String.valueOf(prev.page()) : null;
    }

    private @Nullable SourceSnapshot lookupSource(@Nullable String qualifier) {
        String id = qualifier != null ? qualifier : defaultSourceId;
        return id != null ? view.sourceLookup().apply(id) : null;
    }

    private static <T> @Nullable String apply(@Nullable Function<T, String> fn, T value) {
        return fn != null ? fn.apply(value) : null;
    }
}
