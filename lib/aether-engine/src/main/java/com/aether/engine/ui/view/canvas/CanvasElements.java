package com.aether.engine.ui.view.canvas;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.execution.ConditionExpr;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.ui.view.dialog.DialogElements.BodyRenderContext;
import com.aether.engine.ui.view.dialog.DialogElements.BodySourceWindow;
import com.aether.engine.ui.view.dialog.DialogElements.ButtonAction;
import com.aether.engine.ui.view.dialog.DialogElements.CustomBodyDisplay;
import com.aether.engine.ui.view.dialog.DialogElements.RenderedBody;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Immutable Dialog Canvas IR models covering all 11 declarative element types, compile-time
 * pre-parsed static style expressions, asymmetric {@code align-input} viewport alignment,
 * conditional overrides, and {@link CustomBodyDisplay} integration into {@code DialogTemplate}.
 */
@ThreadSafe
public final class CanvasElements {

    public static final int MAX_CANVAS_WIDTH = 1016;
    public static final int MAX_CANVAS_HEIGHT = 1024;
    public static final int DEFAULT_WIDTH = 360;
    public static final int DEFAULT_HEIGHT = 220;

    private CanvasElements() {}

    /** Supported declarative canvas element kinds. */
    public enum ElementType {
        PANEL, IMAGE, TEXT, HEAD, ITEM, BUTTON, BADGE, PROGRESS_BAR, LIST, BUBBLE_LIST, GRID
    }

    /** Horizontal text or bubble alignment. */
    public enum TextAlign {
        LEFT, CENTER, RIGHT;

        /** Parses an alignment string token, or {@code null} when blank or unrecognized. */
        public static @Nullable TextAlign parse(String raw) {
            String s = raw.strip().toLowerCase(Locale.ROOT);
            return switch (s) {
                case "left" -> LEFT;
                case "center" -> CENTER;
                case "right" -> RIGHT;
                default -> null;
            };
        }
    }

    /** Pixel bounding box relative to the parent container or canvas origin. */
    public record Rect(int x, int y, int width, int height) {
        public Rect {
            if (x < 0 || y < 0 || width < 1 || height < 1) {
                throw new IllegalArgumentException("Invalid canvas rect: " + x + "," + y + " " + width + "x" + height);
            }
        }
    }

    /** Asymmetric padding specification aligning {@code [x, x + width]} above a centered native input. */
    public record AlignInput(int x, int width) {
        public AlignInput {
            if (x < 0) throw new IllegalArgumentException("align-input.x must be >= 0: " + x);
            if (width < 1) throw new IllegalArgumentException("align-input.width must be >= 1: " + width);
        }

        public int leftPadding(int canvasWidth) {
            int twoCenter = 2 * x + width;
            return twoCenter < canvasWidth ? canvasWidth - twoCenter : 0;
        }

        public int rightPadding(int canvasWidth) {
            int twoCenter = 2 * x + width;
            return twoCenter > canvasWidth ? twoCenter - canvasWidth : 0;
        }

        public int totalWidth(int canvasWidth) {
            return canvasWidth + leftPadding(canvasWidth) + rightPadding(canvasWidth);
        }
    }

    /** Pre-stripped glyph/id expression avoiding runtime evaluation when static. */
    public record GlyphExpr(CompiledRichText template, String staticValue) {
        public static final GlyphExpr EMPTY = new GlyphExpr(ElementStyle.EMPTY_TEXT, "");

        public static GlyphExpr of(CompiledRichText tpl) {
            return tpl.isStatic() ? new GlyphExpr(tpl, tpl.raw().strip()) : new GlyphExpr(tpl, "");
        }

        public String resolve(BodyRenderContext ctx) {
            return template.isStatic() ? staticValue : ctx.renderPlain(template).strip();
        }
    }

    /** Pre-parsed {@link TextColor} expression avoiding per-frame hex/name parsing when static. */
    public record ColorExpr(CompiledRichText template, @Nullable TextColor staticValue) {
        public static final ColorExpr EMPTY = new ColorExpr(ElementStyle.EMPTY_TEXT, null);

        public static ColorExpr of(CompiledRichText tpl) {
            return tpl.isStatic() ? new ColorExpr(tpl, parseColor(tpl.raw())) : new ColorExpr(tpl, null);
        }

        public @Nullable TextColor resolve(BodyRenderContext ctx) {
            return template.isStatic() ? staticValue : parseColor(ctx.renderPlain(template));
        }

        static @Nullable TextColor parseColor(String raw) {
            String s = raw.strip();
            if (s.isEmpty()) return null;
            return s.charAt(0) == '#' ? TextColor.fromHexString(s) : NamedTextColor.NAMES.value(s.toLowerCase(Locale.ROOT));
        }
    }

    /** Pre-parsed alignment expression avoiding per-frame string normalization when static. */
    public record AlignExpr(CompiledRichText template, @Nullable TextAlign staticValue) {
        public static final AlignExpr EMPTY = new AlignExpr(ElementStyle.EMPTY_TEXT, null);

        public static AlignExpr of(CompiledRichText tpl) {
            return tpl.isStatic() ? new AlignExpr(tpl, TextAlign.parse(tpl.raw())) : new AlignExpr(tpl, null);
        }

        public @Nullable TextAlign resolve(BodyRenderContext ctx) {
            return template.isStatic() ? staticValue : TextAlign.parse(ctx.renderPlain(template));
        }
    }

    /** Pre-parsed progress-bar ratio expression in {@code [0.0, 1.0]}. */
    public record ProgressExpr(CompiledRichText template, double staticValue) {
        public static final ProgressExpr ZERO = new ProgressExpr(ElementStyle.EMPTY_TEXT, 0.0);

        public static ProgressExpr of(CompiledRichText tpl) {
            return tpl.isStatic() ? new ProgressExpr(tpl, parseRatio(tpl.raw())) : new ProgressExpr(tpl, 0.0);
        }

        public double resolve(BodyRenderContext ctx) {
            return template.isStatic() ? staticValue : parseRatio(ctx.renderPlain(template));
        }

        private static double parseRatio(String raw) {
            String s = raw.strip();
            if (s.isEmpty()) return 0.0;
            try {
                double v = Double.parseDouble(s);
                return Double.isFinite(v) ? Math.clamp(v, 0.0, 1.0) : 0.0;
            } catch (NumberFormatException ignored) {
                return 0.0;
            }
        }
    }

    /** Pre-built hover tooltip expression avoiding per-frame line joining when all lines are static. */
    public record TooltipExpr(List<CompiledRichText> lines, @Nullable HoverEvent<Component> staticHover) {
        public static final TooltipExpr EMPTY = new TooltipExpr(List.of(), null);

        public TooltipExpr {
            lines = List.copyOf(Objects.requireNonNull(lines, "lines"));
        }

        public static TooltipExpr of(List<CompiledRichText> lines) {
            if (lines.isEmpty()) return EMPTY;
            boolean allStatic = true;
            for (int i = 0, n = lines.size(); i < n; i++) {
                if (lines.get(i).isDynamic()) {
                    allStatic = false;
                    break;
                }
            }
            if (!allStatic) return new TooltipExpr(lines, null);
            return new TooltipExpr(lines, joinStaticHover(lines));
        }

        public @Nullable HoverEvent<Component> resolve(BodyRenderContext ctx) {
            if (lines.isEmpty()) return null;
            if (staticHover != null) return staticHover;
            List<Component> rendered = ctx.renderLines(lines);
            return joinHover(rendered);
        }

        private static @Nullable HoverEvent<Component> joinStaticHover(List<CompiledRichText> lines) {
            if (lines.size() == 1) return HoverEvent.showText(lines.getFirst().staticComponent());
            var joined = Component.text();
            for (int i = 0, n = lines.size(); i < n; i++) {
                if (i > 0) joined.appendNewline();
                joined.append(lines.get(i).staticComponent());
            }
            return HoverEvent.showText(joined.build());
        }

        private static @Nullable HoverEvent<Component> joinHover(List<Component> lines) {
            if (lines.isEmpty()) return null;
            if (lines.size() == 1) return HoverEvent.showText(lines.getFirst());
            var joined = Component.text();
            for (int i = 0, n = lines.size(); i < n; i++) {
                if (i > 0) joined.appendNewline();
                joined.append(lines.get(i));
            }
            return HoverEvent.showText(joined.build());
        }
    }

    /** Visual and textual properties shared across canvas elements with pre-compiled static fast reads. */
    public record ElementStyle(
            GlyphExpr glyph,
            CompiledRichText text,
            ColorExpr color,
            ColorExpr borderColor,
            AlignExpr align,
            ProgressExpr value,
            TooltipExpr tooltip
    ) {
        public static final CompiledRichText EMPTY_TEXT = CompiledRichText.compile("");

        public ElementStyle {
            Objects.requireNonNull(glyph, "glyph");
            Objects.requireNonNull(text, "text");
            Objects.requireNonNull(color, "color");
            Objects.requireNonNull(borderColor, "borderColor");
            Objects.requireNonNull(align, "align");
            Objects.requireNonNull(value, "value");
            Objects.requireNonNull(tooltip, "tooltip");
        }
    }

    /** Optional incremental style patch applied by a matching conditional {@link ElementOverride}. */
    public record StylePatch(
            @Nullable GlyphExpr glyph,
            @Nullable CompiledRichText text,
            @Nullable ColorExpr color,
            @Nullable ColorExpr borderColor,
            @Nullable AlignExpr align,
            @Nullable ProgressExpr value,
            @Nullable TooltipExpr tooltip
    ) {
        public ElementStyle applyTo(ElementStyle base) {
            return new ElementStyle(
                    glyph != null ? glyph : base.glyph(),
                    text != null ? text : base.text(),
                    color != null ? color : base.color(),
                    borderColor != null ? borderColor : base.borderColor(),
                    align != null ? align : base.align(),
                    value != null ? value : base.value(),
                    tooltip != null ? tooltip : base.tooltip()
            );
        }
    }

    /** Conditional override branch modifying an element's style and/or click actions when matched. */
    public record ElementOverride(
            ConditionExpr condition, StylePatch patch, ButtonAction actions, boolean explicitActions
    ) {
        public ElementOverride {
            Objects.requireNonNull(condition, "condition");
            Objects.requireNonNull(patch, "patch");
            Objects.requireNonNull(actions, "actions");
        }
    }

    /** Grouped condition, base style, actions, and conditional overrides for one element. */
    public record ElementData(
            ConditionExpr condition, ElementStyle style, ButtonAction actions, List<ElementOverride> overrides
    ) {
        public ElementData {
            Objects.requireNonNull(condition, "condition");
            Objects.requireNonNull(style, "style");
            Objects.requireNonNull(actions, "actions");
            overrides = List.copyOf(Objects.requireNonNull(overrides, "overrides"));
        }
    }

    /** Data-source binding metadata for {@code list}, {@code bubble_list}, and {@code grid} containers. */
    public record SourceSpec(String sourceId, int perPage, int scrollStep, int rowHeight, boolean bottomUp) {
        public SourceSpec {
            Objects.requireNonNull(sourceId, "sourceId");
            if (sourceId.isBlank()) throw new IllegalArgumentException("Canvas sourceId cannot be blank");
            if (perPage < 1) throw new IllegalArgumentException("Canvas perPage must be >= 1: " + perPage);
            if (scrollStep < 1) throw new IllegalArgumentException("Canvas scrollStep must be >= 1: " + scrollStep);
            if (rowHeight < 1) throw new IllegalArgumentException("Canvas rowHeight must be >= 1: " + rowHeight);
        }
    }

    /** Grid geometry metadata for {@code grid} containers. */
    public record GridSpec(int columns, int cellWidth, int cellHeight, int gapX, int gapY) {
        public GridSpec {
            if (columns < 1 || cellWidth < 1 || cellHeight < 1 || gapX < 0 || gapY < 0) {
                throw new IllegalArgumentException("Invalid grid spec");
            }
        }
    }

    /** Compiled canvas element node with optional container specs and nested children. */
    public record Element(
            String id, ElementType type, Rect bounds, ElementData data,
            @Nullable SourceSpec source, @Nullable GridSpec grid, List<Element> children
    ) {
        public Element {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(bounds, "bounds");
            Objects.requireNonNull(data, "data");
            children = List.copyOf(Objects.requireNonNull(children, "children"));
        }
    }

    /** Compiled {@code type: canvas} dialog body payload implementing {@link CustomBodyDisplay}. */
    public record CanvasLayout(
            int width, int height, boolean gridSnapOnly, @Nullable AlignInput alignInput, List<Element> elements
    ) implements CustomBodyDisplay {

        public CanvasLayout {
            if (width < 1 || width > MAX_CANVAS_WIDTH) {
                throw new IllegalArgumentException("Canvas width out of range [1, 1016]: " + width);
            }
            if (height < 1 || height > MAX_CANVAS_HEIGHT) {
                throw new IllegalArgumentException("Canvas height out of range [1, 1024]: " + height);
            }
            if (alignInput != null && (alignInput.x() + alignInput.width() > width
                    || alignInput.totalWidth(width) > MAX_CANVAS_WIDTH)) {
                throw new IllegalArgumentException("align-input out of canvas viewport bounds");
            }
            elements = List.copyOf(Objects.requireNonNull(elements, "elements"));
        }

        public int totalWidth() { return alignInput != null ? alignInput.totalWidth(width) : width; }
        public int leftPadding() { return alignInput != null ? alignInput.leftPadding(width) : 0; }

        @Override
        public void collectSourceWindows(Consumer<BodySourceWindow> out) {
            collectSourcesRecursive(elements, out);
        }

        @Override
        public void collectActions(Consumer<ButtonAction> out) {
            collectActionsRecursive(elements, out);
        }

        @Override
        public List<RenderedBody> render(BodyRenderContext ctx) {
            CanvasService service = CanvasService.sharedOrNull();
            return CanvasRenderer.composeBody(this, ctx, service != null ? service : CanvasRenderer.DEFAULT_SERVICE);
        }

        private static void collectSourcesRecursive(List<Element> nodes, Consumer<BodySourceWindow> out) {
            for (int i = 0, n = nodes.size(); i < n; i++) {
                Element el = nodes.get(i);
                if (el.source() != null) {
                    SourceSpec s = el.source();
                    out.accept(new BodySourceWindow(s.sourceId(), s.perPage(), s.scrollStep()));
                }
                if (!el.children().isEmpty()) collectSourcesRecursive(el.children(), out);
            }
        }

        private static void collectActionsRecursive(List<Element> nodes, Consumer<ButtonAction> out) {
            for (int i = 0, n = nodes.size(); i < n; i++) {
                Element el = nodes.get(i);
                if (!el.data().actions().isEmpty()) out.accept(el.data().actions());
                List<ElementOverride> overrides = el.data().overrides();
                for (int j = 0, m = overrides.size(); j < m; j++) {
                    ButtonAction act = overrides.get(j).actions();
                    if (!act.isEmpty()) out.accept(act);
                }
                if (!el.children().isEmpty()) collectActionsRecursive(el.children(), out);
            }
        }
    }
}
