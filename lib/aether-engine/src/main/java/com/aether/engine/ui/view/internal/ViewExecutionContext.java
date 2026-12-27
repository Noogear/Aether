package com.aether.engine.ui.view.internal;

import com.aether.engine.ui.view.core.ViewServices;
import com.aether.core.execution.CompiledText;
import com.aether.core.execution.ContextKey;
import com.aether.core.execution.ContextSchema;
import com.aether.core.execution.ExecutionContext;
import com.aether.core.execution.ExecutionContext.PlaceholderResolver;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.item.ItemSpriteResolver;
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
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Engine-internal single-slot {@link ContextSchema} and {@link ExecutionContext} factory exposing
 * all 13 declarative view namespaces via shared-slot aliases.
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
        public int pageIndex() { return offset / windowSize; }
        public int totalPages() { return Math.max(1, (filteredCount + windowSize - 1) / windowSize); }
        public int maxScrollOffset() { return Math.max(0, filteredCount - windowSize); }
    }

    /** Immutable session state snapshot bound into {@link ExecutionContext} during rendering and actions. */
    public record Snapshot(
            ViewMeta meta, Player viewer, Map<String, String> args, Map<String, String> vars,
            Set<String> untrustedVars, Map<String, String> inputs, PrevSnapshot prev,
            Function<String, @Nullable SourceSnapshot> sourceLookup
    ) {
        public Snapshot {
            Objects.requireNonNull(meta, "meta");
            Objects.requireNonNull(viewer, "viewer");
            Objects.requireNonNull(args, "args");
            Objects.requireNonNull(vars, "vars");
            Objects.requireNonNull(untrustedVars, "untrustedVars");
            Objects.requireNonNull(inputs, "inputs");
            Objects.requireNonNull(prev, "prev");
            Objects.requireNonNull(sourceLookup, "sourceLookup");
        }
    }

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

    private static final ContextSchema SCHEMA;
    private static final ContextKey<ViewStateHolder> HOLDER_KEY;

    static {
        ContextSchema.Builder b = ContextSchema.builder();
        HOLDER_KEY = b.register("aether:view_holder");
        b.alias("menu", HOLDER_KEY, (h, k, _) -> apply(MENU_FIELDS.get(k), h.view.meta()));
        b.alias("player", HOLDER_KEY, (h, k, _) -> resolvePlayer(h.view.viewer(), k));
        b.alias("slot", HOLDER_KEY, (h, k, _) -> h.slot != null ? apply(SLOT_FIELDS.get(k), h.slot) : null);
        b.alias("source", HOLDER_KEY, (h, k, q) -> resolveFromSource(h, SOURCE_FIELDS.get(k), q));
        b.alias("page", HOLDER_KEY, (h, k, q) -> resolveFromSource(h, PAGE_FIELDS.get(k), q));
        b.alias("scroll", HOLDER_KEY, (h, k, q) -> resolveFromSource(h, SCROLL_FIELDS.get(k), q));
        b.alias("filter", HOLDER_KEY, ViewExecutionContext::resolveFilter);
        b.alias("item", HOLDER_KEY, (h, k, _) -> h.itemParams != null ? h.itemParams.string("item." + k) : null);
        b.alias("click", HOLDER_KEY, (h, k, _) -> resolveClick(h.click, k));
        b.alias("arg", HOLDER_KEY, (h, k, _) -> h.view.args().get(k));
        b.alias("prev", HOLDER_KEY, (h, k, _) -> resolvePrev(h.view.prev(), k));
        b.alias("var", HOLDER_KEY, (h, k, _) -> h.view.vars().get(k));
        b.alias("input", HOLDER_KEY, (h, k, _) -> h.view.inputs().get(k));
        SCHEMA = b.build();
    }

    private ViewExecutionContext() {}

    public static ExecutionContext create(
            Snapshot view, @Nullable String defaultSourceId, @Nullable SlotSnapshot slot,
            @Nullable Entry entry, @Nullable MenuClick click,
            ViewServices services
    ) {
        TextParams itemParams = (entry != null && entry.prototype() != null)
                ? ItemSpec.itemParams(entry.prototype(), entry.customId(), services.items()) : null;
        var placeholders = services.placeholders();
        var permissionChecker = services.permissionChecker();
        TextParams entryParams = entry == null ? null : entry.params();
        if (services.params() != TextParams.EMPTY) entryParams = TextParams.layered(entryParams, services.params());
        ExecutionContext ctx = ExecutionContext.create(SCHEMA);
        ctx.set(HOLDER_KEY, new ViewStateHolder(view, defaultSourceId, slot, itemParams, entryParams, click));
        if (entryParams != null) ctx.withFallbackParams(entryParams::string);
        if (placeholders != null) ctx.withPlaceholders(placeholderResolver(placeholders, view.viewer()));
        ctx.withPermissions(node -> permissionChecker != null ? permissionChecker.test(node) : view.viewer().hasPermission(node));
        return ctx;
    }

    public static TextParams asTextParams(ExecutionContext ctx) {
        ViewStateHolder holder = Objects.requireNonNull(ctx.get(HOLDER_KEY), "ExecutionContext missing ViewStateHolder");
        return new ViewTextParams(ctx, holder);
    }

    public static PlaceholderResolver placeholderResolver(PlaceholderService service, @Nullable Player viewer) {
        return new PlaceholderResolver() {
            @Override
            public @Nullable String resolve(CompiledText.PlaceholderToken token) {
                CompiledToken compiled = pinToken(token);
                return compiled != null ? compiled.evaluate(service, viewer, viewer) : null;
            }

            @Override
            public double resolveNumberOrNaN(CompiledText.PlaceholderToken token) {
                CompiledToken compiled = pinToken(token);
                return compiled != null ? compiled.resolveNumberOrNaN(service, viewer, viewer) : Double.NaN;
            }
        };
    }

    private static @Nullable CompiledToken pinToken(CompiledText.PlaceholderToken token) {
        CompiledPlaceholderTemplate tpl = token.cachedAttachment(CompiledPlaceholderTemplate::compile);
        return tpl.tokenCount() > 0 ? tpl.token(0) : null;
    }

    private static @Nullable String resolvePlayer(Player p, String k) {
        if ("name".equals(k)) return p.getName();
        return "uuid".equals(k) ? p.getUniqueId().toString() : null;
    }

    private static @Nullable String resolveFromSource(
            ViewStateHolder h, @Nullable Function<SourceSnapshot, String> fn, @Nullable String qualifier
    ) {
        if (fn == null) return null;
        SourceSnapshot src = h.lookupSource(qualifier);
        return src != null ? fn.apply(src) : null;
    }

    private static @Nullable String resolveFilter(ViewStateHolder h, String k, @Nullable String qualifier) {
        SourceSnapshot src = h.lookupSource(qualifier);
        if (src == null) return null;
        return k.startsWith("tag.") ? src.filter().tag(k.substring(4)) : apply(FILTER_FIELDS.get(k), src.filter());
    }

    private static @Nullable String resolveClick(@Nullable MenuClick c, String k) {
        if (c == null) return null;
        if ("type".equals(k)) return c.action().name();
        if ("is_shift".equals(k)) return String.valueOf(c.isShiftClick());
        return "hotbar".equals(k) ? String.valueOf(c.hotbarButton() >= 0 ? c.hotbarButton() + 1 : 0) : null;
    }

    private static @Nullable String resolvePrev(PrevSnapshot prev, String k) {
        if (k.startsWith("arg.")) return prev.args().get(k.substring(4));
        if (k.startsWith("var.")) return prev.vars().get(k.substring(4));
        if ("exists".equals(k)) return String.valueOf(prev.exists());
        if (!prev.exists()) return null;
        if ("menu".equals(k)) return prev.menuId();
        if ("layout".equals(k)) return prev.layoutId();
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

        @Override public @Nullable String string(String key) { return ctx.resolveParam(key); }

        @Override
        public @Nullable Component component(String key) {
            if ("item.name".equals(key) || "item.sprite".equals(key)) {
                return holder.itemParams != null ? holder.itemParams.component(key) : null;
            }
            if ("player.head".equals(key)) {
                return ItemSpriteResolver.playerHead(holder.view.viewer());
            }
            return holder.entryParams != null && !isBuiltinKey(key) ? holder.entryParams.component(key) : null;
        }

        @Override
        public @Nullable List<Component> lines(String key) {
            if ("item.lore".equals(key)) return holder.itemParams != null ? holder.itemParams.lines(key) : null;
            return holder.entryParams != null && !isBuiltinKey(key) ? holder.entryParams.lines(key) : null;
        }

        @Override
        public boolean isUntrusted(String key) {
            if (key.startsWith("input.")) return true;
            if ("filter.query".equals(key) || (key.startsWith("filter@") && key.endsWith(".query"))) return true;
            if (key.startsWith("var.")) return holder.view.untrustedVars().contains(key.substring(4));
            return holder.entryParams != null && !isBuiltinKey(key) && holder.entryParams.isUntrusted(key);
        }

        private static boolean isBuiltinKey(String key) {
            int dot = key.indexOf('.');
            if (dot <= 0) return false;
            String head = key.substring(0, dot);
            int at = head.indexOf('@');
            return SCHEMA.hasNamespace(at > 0 ? head.substring(0, at) : head);
        }
    }
}
