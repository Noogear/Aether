package com.aether.engine.ui.view.internal;

import com.aether.core.execution.CompiledText;
import com.aether.core.execution.ContextKey;
import com.aether.core.execution.ContextSchema;
import com.aether.core.execution.ExecutionContext;
import com.aether.core.execution.ExecutionContext.PlaceholderResolver;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.text.CompiledPlaceholderTemplate;
import com.aether.engine.text.CompiledPlaceholderTemplate.CompiledToken;
import com.aether.engine.text.PlaceholderService;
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
import java.util.function.Predicate;

/**
 * Engine-internal {@link ContextSchema} and {@link ExecutionContext} factory exposing all 13
 * declarative view namespaces and bridging cleanly to {@link TextParams} and {@link PlaceholderService}.
 */
public final class ViewExecutionContext {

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

    /** Immutable session state snapshot bound into {@link ExecutionContext} during rendering and actions. */
    public record Snapshot(
            ViewMeta meta, @Nullable Player viewer, Map<String, String> args, Map<String, String> vars,
            Set<String> untrustedVars, Map<String, String> inputs, PrevSnapshot prev,
            Function<@Nullable String, @Nullable SourceSnapshot> sourceLookup
    ) {}

    private record ViewStateHolder(
            Snapshot view, @Nullable String defaultSourceId, @Nullable SlotSnapshot slot,
            @Nullable TextParams itemParams, @Nullable TextParams entryParams, @Nullable MenuClick click
    ) {
        @Nullable SourceSnapshot lookupSource(@Nullable String qualifier) {
            String id = qualifier != null ? qualifier : defaultSourceId;
            return id != null ? view.sourceLookup().apply(id) : null;
        }
    }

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

    public static final ContextSchema SCHEMA;
    private static final ContextKey<ViewStateHolder> HOLDER_KEY;
    private static final ContextKey<ViewStateHolder> MENU_KEY;
    private static final ContextKey<ViewStateHolder> PLAYER_KEY;
    private static final ContextKey<ViewStateHolder> SLOT_KEY;
    private static final ContextKey<ViewStateHolder> SOURCE_KEY;
    private static final ContextKey<ViewStateHolder> PAGE_KEY;
    private static final ContextKey<ViewStateHolder> SCROLL_KEY;
    private static final ContextKey<ViewStateHolder> FILTER_KEY;
    private static final ContextKey<ViewStateHolder> ITEM_KEY;
    private static final ContextKey<ViewStateHolder> CLICK_KEY;
    private static final ContextKey<ViewStateHolder> ARG_KEY;
    private static final ContextKey<ViewStateHolder> PREV_KEY;
    private static final ContextKey<ViewStateHolder> VAR_KEY;
    private static final ContextKey<ViewStateHolder> INPUT_KEY;

    static {
        ContextSchema.Builder b = ContextSchema.builder();
        HOLDER_KEY = b.register("aether:view_holder");
        MENU_KEY = b.register("menu", "aether:view_menu", (h, k, q) -> apply(MENU_FIELDS.get(k), h.view.meta()));
        PLAYER_KEY = b.register("player", "aether:view_player", (h, k, q) -> resolvePlayer(h.view.viewer(), k));
        SLOT_KEY = b.register("slot", "aether:view_slot", (h, k, q) -> h.slot != null ? apply(SLOT_FIELDS.get(k), h.slot) : null);
        SOURCE_KEY = b.register("source", "aether:view_source", (h, k, q) -> resolveFromSource(h, SOURCE_FIELDS.get(k), q));
        PAGE_KEY = b.register("page", "aether:view_page", (h, k, q) -> resolveFromSource(h, PAGE_FIELDS.get(k), q));
        SCROLL_KEY = b.register("scroll", "aether:view_scroll", (h, k, q) -> resolveFromSource(h, SCROLL_FIELDS.get(k), q));
        FILTER_KEY = b.register("filter", "aether:view_filter", ViewExecutionContext::resolveFilter);
        ITEM_KEY = b.register("item", "aether:view_item", (h, k, q) -> h.itemParams != null ? h.itemParams.string("item." + k) : null);
        CLICK_KEY = b.register("click", "aether:view_click", (h, k, q) -> resolveClick(h.click, k));
        ARG_KEY = b.register("arg", "aether:view_arg", (h, k, q) -> h.view.args().get(k));
        PREV_KEY = b.register("prev", "aether:view_prev", (h, k, q) -> resolvePrev(h.view.prev(), k));
        VAR_KEY = b.register("var", "aether:view_var", (h, k, q) -> h.view.vars().get(k));
        INPUT_KEY = b.register("input", "aether:view_input", (h, k, q) -> h.view.inputs().get(k));
        SCHEMA = b.build();
    }

    private ViewExecutionContext() {}

    public static ExecutionContext create(
            Snapshot view, @Nullable String defaultSourceId, @Nullable SlotSnapshot slot,
            @Nullable Entry entry, @Nullable MenuClick click,
            @Nullable PlaceholderService placeholders,
            @Nullable Predicate<String> permissionChecker
    ) {
        TextParams itemParams = (entry != null && entry.prototype() != null)
                ? ItemSpec.itemParams(entry.prototype(), entry.customId()) : null;
        TextParams entryParams = entry != null ? entry.params() : null;
        ViewStateHolder holder = new ViewStateHolder(view, defaultSourceId, slot, itemParams, entryParams, click);
        ExecutionContext ctx = ExecutionContext.create(SCHEMA);
        bindHolder(ctx, holder);
        if (entryParams != null) {
            ctx.withFallbackParams(entryParams::string);
        }
        ctx.withPlaceholders(placeholderResolver(placeholders, view.viewer()));
        ctx.withPermissions(node -> {
            if (permissionChecker != null) {
                return permissionChecker.test(node);
            }
            Player p = view.viewer();
            return p != null && p.hasPermission(node);
        });
        return ctx;
    }

    public static TextParams asTextParams(ExecutionContext ctx) {
        ViewStateHolder holder = ctx.get(HOLDER_KEY);
        if (holder == null) {
            return key -> ctx.resolveParam(key);
        }
        return new ViewTextParams(ctx, holder);
    }

    public static PlaceholderResolver placeholderResolver(
            @Nullable PlaceholderService service, @Nullable Player viewer
    ) {
        return new PlaceholderResolver() {
            @Override
            public @Nullable String resolve(CompiledText.PlaceholderToken token) {
                if (service == null) {
                    return null;
                }
                CompiledToken compiled = pinToken(token);
                return compiled != null ? compiled.evaluate(service, viewer, viewer) : null;
            }

            @Override
            public double resolveNumberOrNaN(CompiledText.PlaceholderToken token) {
                if (service == null) {
                    String def = token.defaultValue();
                    if (def == null || def.isBlank()) {
                        return Double.NaN;
                    }
                    Double parsed = com.aether.core.execution.ConditionExpr.parseFiniteDouble(def.strip());
                    return parsed != null ? parsed : Double.NaN;
                }
                CompiledToken compiled = pinToken(token);
                return compiled != null ? compiled.resolveNumberOrNaN(service, viewer, viewer) : Double.NaN;
            }
        };
    }

    private static @Nullable CompiledToken pinToken(CompiledText.PlaceholderToken token) {
        CompiledPlaceholderTemplate tpl = token.cachedAttachment(CompiledPlaceholderTemplate::compile);
        return tpl.tokenCount() > 0 ? tpl.token(0) : null;
    }

    private static void bindHolder(ExecutionContext ctx, ViewStateHolder holder) {
        ctx.set(HOLDER_KEY, holder);
        ctx.set(MENU_KEY, holder);
        ctx.set(PLAYER_KEY, holder);
        ctx.set(SLOT_KEY, holder);
        ctx.set(SOURCE_KEY, holder);
        ctx.set(PAGE_KEY, holder);
        ctx.set(SCROLL_KEY, holder);
        ctx.set(FILTER_KEY, holder);
        ctx.set(ITEM_KEY, holder);
        ctx.set(CLICK_KEY, holder);
        ctx.set(ARG_KEY, holder);
        ctx.set(PREV_KEY, holder);
        ctx.set(VAR_KEY, holder);
        ctx.set(INPUT_KEY, holder);
    }

    private static @Nullable String resolvePlayer(@Nullable Player p, String k) {
        if (p == null) {
            return null;
        }
        if ("name".equals(k)) {
            return p.getName();
        }
        return "uuid".equals(k) ? p.getUniqueId().toString() : null;
    }

    private static @Nullable String resolveFromSource(
            ViewStateHolder h, @Nullable Function<SourceSnapshot, String> fn, @Nullable String qualifier
    ) {
        if (fn == null) {
            return null;
        }
        SourceSnapshot src = h.lookupSource(qualifier);
        return src != null ? fn.apply(src) : null;
    }

    private static @Nullable String resolveFilter(ViewStateHolder h, String k, @Nullable String qualifier) {
        SourceSnapshot src = h.lookupSource(qualifier);
        if (src == null) {
            return null;
        }
        if (k.startsWith("tag.")) {
            return src.filter().tag(k.substring(4));
        }
        return apply(FILTER_FIELDS.get(k), src.filter());
    }

    private static @Nullable String resolveClick(@Nullable MenuClick c, String k) {
        if (c == null) {
            return null;
        }
        if ("type".equals(k)) {
            return c.action().name();
        }
        if ("is_shift".equals(k)) {
            return String.valueOf(c.isShiftClick());
        }
        return "hotbar".equals(k) ? String.valueOf(c.hotbarButton() >= 0 ? c.hotbarButton() + 1 : 0) : null;
    }

    private static @Nullable String resolvePrev(PrevSnapshot prev, String k) {
        if (k.startsWith("arg.")) {
            return prev.args().get(k.substring(4));
        }
        if (k.startsWith("var.")) {
            return prev.vars().get(k.substring(4));
        }
        if ("exists".equals(k)) {
            return String.valueOf(prev.exists());
        }
        if (!prev.exists()) {
            return null;
        }
        if ("menu".equals(k)) {
            return prev.menuId();
        }
        if ("layout".equals(k)) {
            return prev.layoutId();
        }
        return "page".equals(k) ? String.valueOf(prev.page()) : null;
    }

    private static <T> @Nullable String apply(@Nullable Function<T, String> fn, T value) {
        return fn != null ? fn.apply(value) : null;
    }

    private static final class ViewTextParams implements TextParams {
        private final ExecutionContext ctx;
        private final ViewStateHolder holder;

        ViewTextParams(ExecutionContext ctx, ViewStateHolder holder) {
            this.ctx = ctx;
            this.holder = holder;
        }

        @Override
        public @Nullable String string(String key) {
            return ctx.resolveParam(key);
        }

        @Override
        public @Nullable Component component(String key) {
            if ("item.name".equals(key)) {
                return holder.itemParams != null ? holder.itemParams.component(key) : null;
            }
            return holder.entryParams != null && !isBuiltinKey(key) ? holder.entryParams.component(key) : null;
        }

        @Override
        public @Nullable List<Component> lines(String key) {
            if ("item.lore".equals(key)) {
                return holder.itemParams != null ? holder.itemParams.lines(key) : null;
            }
            return holder.entryParams != null && !isBuiltinKey(key) ? holder.entryParams.lines(key) : null;
        }

        @Override
        public boolean isUntrusted(String key) {
            if (key.startsWith("input.")) {
                return true;
            }
            if ("filter.query".equals(key) || (key.startsWith("filter@") && key.endsWith(".query"))) {
                return true;
            }
            if (key.startsWith("var.")) {
                return holder.view.untrustedVars().contains(key.substring(4));
            }
            return holder.entryParams != null && !isBuiltinKey(key) && holder.entryParams.isUntrusted(key);
        }

        private static boolean isBuiltinKey(String key) {
            int dot = key.indexOf('.');
            if (dot <= 0) {
                return false;
            }
            String head = key.substring(0, dot);
            int at = head.indexOf('@');
            return SCHEMA.hasNamespace(at > 0 ? head.substring(0, at) : head);
        }
    }
}
