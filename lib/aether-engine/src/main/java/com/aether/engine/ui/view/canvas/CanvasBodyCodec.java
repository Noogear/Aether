package com.aether.engine.ui.view.canvas;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlFieldReader;
import com.aether.core.config.YamlNode;
import com.aether.core.execution.ConditionExpr;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.ui.view.canvas.CanvasElements.AlignExpr;
import com.aether.engine.ui.view.canvas.CanvasElements.AlignInput;
import com.aether.engine.ui.view.canvas.CanvasElements.CanvasLayout;
import com.aether.engine.ui.view.canvas.CanvasElements.ColorExpr;
import com.aether.engine.ui.view.canvas.CanvasElements.Element;
import com.aether.engine.ui.view.canvas.CanvasElements.ElementData;
import com.aether.engine.ui.view.canvas.CanvasElements.ElementOverride;
import com.aether.engine.ui.view.canvas.CanvasElements.ElementStyle;
import com.aether.engine.ui.view.canvas.CanvasElements.ElementType;
import com.aether.engine.ui.view.canvas.CanvasElements.GlyphExpr;
import com.aether.engine.ui.view.canvas.CanvasElements.GridSpec;
import com.aether.engine.ui.view.canvas.CanvasElements.ProgressExpr;
import com.aether.engine.ui.view.canvas.CanvasElements.Rect;
import com.aether.engine.ui.view.canvas.CanvasElements.SourceSpec;
import com.aether.engine.ui.view.canvas.CanvasElements.StylePatch;
import com.aether.engine.ui.view.canvas.CanvasElements.TooltipExpr;
import com.aether.engine.ui.view.dialog.DialogElements;
import com.aether.engine.ui.view.dialog.DialogElements.ButtonAction;
import com.aether.engine.ui.view.dialog.DialogElements.ServerActions;
import com.aether.engine.ui.view.dialog.DialogTemplate;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Declarative {@link YamlCodec} decoding {@code type: canvas} dialog body displays via
 * {@link YamlFieldReader}, {@link YamlCodec#enumOf(Class)}, and {@link YamlCodec#intRange(int, int)}
 * with unknown-key diagnostics, compile-time geometry/alignment checks, and pre-compiled static styles.
 */
public final class CanvasBodyCodec {

    /** Canonical body type key registered into {@link DialogTemplate#BODY_CODEC_KEY}. */
    public static final String BODY_TYPE = "canvas";
    /** Codec decoding a {@code display:} mapping into a compiled {@link CanvasLayout}. */
    public static final YamlCodec<CanvasLayout> CODEC = CanvasBodyCodec::decodeLayout;

    private enum Direction { TOP_DOWN, BOTTOM_UP }

    private static final YamlCodec<ElementType> TYPE_CODEC = YamlCodec.enumOf(ElementType.class);
    private static final YamlCodec<Direction> DIRECTION_CODEC = YamlCodec.enumOf(Direction.class);
    private static final YamlCodec<Integer> WIDTH_CODEC = YamlCodec.intRange(1, CanvasElements.MAX_CANVAS_WIDTH);
    private static final YamlCodec<Integer> HEIGHT_CODEC = YamlCodec.intRange(1, CanvasElements.MAX_CANVAS_HEIGHT);
    private static final YamlCodec<Integer> PER_PAGE_CODEC = YamlCodec.intRange(1, 1024);
    private static final YamlCodec<Integer> GRID_COLS_CODEC = YamlCodec.intRange(1, 64);
    private static final ConditionExpr ALWAYS_TRUE = new ConditionExpr.Const(true);

    private CanvasBodyCodec() {}

    /** Registers {@code type: canvas} into {@link DialogTemplate#BODY_CODEC_KEY}. */
    public static Registration register() {
        return DialogTemplate.registerBodyCodec(BODY_TYPE, CODEC, "aether", List.of());
    }

    private static @Nullable CanvasLayout decodeLayout(YamlNode node, ConfigDiagnostics diag) {
        if (!(node instanceof YamlNode.Mapping map)) {
            diag.error(node.span(), node.path(), "Canvas display must be a YAML mapping");
            return null;
        }
        YamlFieldReader r = YamlFieldReader.of(map, diag);
        int width = r.opt("width", WIDTH_CODEC, CanvasElements.DEFAULT_WIDTH);
        int height = r.opt("height", HEIGHT_CODEC, CanvasElements.DEFAULT_HEIGHT);
        boolean gridSnapOnly = r.opt("grid-snap-only", YamlCodec.BOOL, false);
        AlignInput alignInput = decodeAlignInput(r.optMapping("align-input"), width, diag);
        List<Element> elements = decodeElementsMap(r.optMapping("elements"), width, height, diag);
        r.warnUnknownKeys();
        return r.hasErrors() ? null : new CanvasLayout(width, height, gridSnapOnly, alignInput, elements);
    }

    private static @Nullable AlignInput decodeAlignInput(
            YamlNode.@Nullable Mapping map, int canvasWidth, ConfigDiagnostics diag
    ) {
        if (map == null) return null;
        YamlFieldReader r = YamlFieldReader.of(map, diag);
        int x = r.opt("x", YamlCodec.intRange(0, canvasWidth - 1), 0);
        int w = r.opt("width", YamlCodec.intRange(1, canvasWidth), canvasWidth - x);
        r.warnUnknownKeys();
        if (r.hasErrors()) return null;
        if (x + w > canvasWidth) {
            diag.error(map.span(), map.path(),
                    "align-input [x=" + x + ", width=" + w + "] exceeds canvas width " + canvasWidth);
            return null;
        }
        AlignInput align = new AlignInput(x, w);
        int total = align.totalWidth(canvasWidth);
        if (total > CanvasElements.MAX_CANVAS_WIDTH) {
            diag.error(map.span(), map.path(),
                    "align-input padded canvas width (" + total + ") exceeds MC 26.3 maximum " + CanvasElements.MAX_CANVAS_WIDTH);
            return null;
        }
        return align;
    }

    private static List<Element> decodeElementsMap(
            YamlNode.@Nullable Mapping map, int containerW, int containerH, ConfigDiagnostics diag
    ) {
        if (map == null) return List.of();
        List<Element> out = new ArrayList<>(map.entries().size());
        for (var entry : map.entries().entrySet()) {
            Element el = decodeElement(entry.getKey(), entry.getValue(), containerW, containerH, diag);
            if (el != null) out.add(el);
        }
        return out;
    }

    private static @Nullable Element decodeElement(
            String id, YamlNode node, int containerW, int containerH, ConfigDiagnostics diag
    ) {
        if (!(node instanceof YamlNode.Mapping map)) {
            diag.error(node.span(), node.path(), "Canvas element '" + id + "' must be a YAML mapping");
            return null;
        }
        YamlFieldReader r = YamlFieldReader.of(map, diag);
        ElementType type = r.opt("type", TYPE_CODEC, ElementType.TEXT);
        Rect bounds = decodeRect(r, containerW, containerH);
        SourceSpec source = decodeSourceSpec(r, type, bounds.height(), diag);
        GridSpec grid = decodeGridSpec(r, type, bounds);
        ElementData data = decodeElementData(r, id, type, diag);
        int childW = grid != null ? grid.cellWidth() : bounds.width();
        int childH = grid != null ? grid.cellHeight() : (source != null ? source.rowHeight() : bounds.height());
        List<Element> children = decodeElementsMap(r.optMapping("children"), childW, childH, diag);
        r.warnUnknownKeys();
        return r.hasErrors() ? null : new Element(id, type, bounds, data, source, grid, children);
    }

    private static Rect decodeRect(YamlFieldReader r, int maxW, int maxH) {
        int x = r.opt("x", YamlCodec.intRange(0, Math.max(0, maxW - 1)), 0);
        int y = r.opt("y", YamlCodec.intRange(0, Math.max(0, maxH - 1)), 0);
        int availW = Math.max(1, maxW - x);
        int availH = Math.max(1, maxH - y);
        int w = r.opt("width", YamlCodec.intRange(1, availW), availW);
        int h = r.opt("height", YamlCodec.intRange(1, availH), availH);
        return new Rect(x, y, w, h);
    }

    private static @Nullable SourceSpec decodeSourceSpec(
            YamlFieldReader r, ElementType type, int boundsH, ConfigDiagnostics diag
    ) {
        String srcId = r.optNullable("source", YamlCodec.NON_BLANK_STRING);
        boolean requiresSource = type == ElementType.LIST || type == ElementType.BUBBLE_LIST || type == ElementType.GRID;
        if (srcId == null) {
            if (requiresSource && !r.has("source")) {
                diag.error(r.mapping().span(), r.mapping().path(),
                        "Canvas " + type.name().toLowerCase(Locale.ROOT) + " requires 'source'");
            }
            return null;
        }
        int perPage = r.opt("per-page", PER_PAGE_CODEC, DialogTemplate.DEFAULT_SOURCE_PER_PAGE);
        int scrollStep = r.opt("scroll-step", PER_PAGE_CODEC, 1);
        int rowHeight = r.opt("row-height", YamlCodec.intRange(1, boundsH), Math.min(18, boundsH));
        Direction dir = r.opt("direction", DIRECTION_CODEC, Direction.TOP_DOWN);
        return new SourceSpec(srcId.strip(), perPage, scrollStep, rowHeight, dir == Direction.BOTTOM_UP);
    }

    private static @Nullable GridSpec decodeGridSpec(YamlFieldReader r, ElementType type, Rect bounds) {
        if (type != ElementType.GRID) return null;
        int cols = r.opt("columns", GRID_COLS_CODEC, 2);
        int gapX = r.opt("gap-x", YamlCodec.intRange(0, bounds.width()), 4);
        int gapY = r.opt("gap-y", YamlCodec.intRange(0, bounds.height()), 4);
        int defaultCellW = Math.max(1, (bounds.width() - gapX * (cols - 1)) / cols);
        int cellW = r.opt("cell-width", YamlCodec.intRange(1, bounds.width()), defaultCellW);
        int cellH = r.opt("cell-height", YamlCodec.intRange(1, bounds.height()), Math.min(64, bounds.height()));
        return new GridSpec(cols, cellW, cellH, gapX, gapY);
    }

    private static ElementData decodeElementData(
            YamlFieldReader r, String id, ElementType type, ConfigDiagnostics diag
    ) {
        ConditionExpr cond = r.opt("condition", DialogElements.conditionCodec(), ALWAYS_TRUE);
        ElementStyle style = decodeStyle(r, id, type);
        ButtonAction actions = r.opt("actions", DialogElements.actionCodec(), ServerActions.EMPTY);
        List<ElementOverride> overrides = decodeOverrides(r.optSeq("elements"), diag);
        return new ElementData(cond, style, actions, overrides);
    }

    private static ElementStyle decodeStyle(YamlFieldReader r, String id, ElementType type) {
        CompiledRichText glyphTpl = decodeGlyphTemplate(r, id, type);
        CompiledRichText text = r.opt("text", DialogElements.textCodec(), ElementStyle.EMPTY_TEXT);
        CompiledRichText color = r.opt("color", DialogElements.textCodec(), ElementStyle.EMPTY_TEXT);
        CompiledRichText border = r.opt("border-color", DialogElements.textCodec(), ElementStyle.EMPTY_TEXT);
        CompiledRichText align = r.opt("align", DialogElements.textCodec(), ElementStyle.EMPTY_TEXT);
        CompiledRichText value = r.opt("value", DialogElements.textCodec(), ElementStyle.EMPTY_TEXT);
        List<CompiledRichText> tooltip = r.opt("tooltip", DialogElements.textLinesCodec(), List.of());
        return new ElementStyle(
                GlyphExpr.of(glyphTpl), text, ColorExpr.of(color), ColorExpr.of(border),
                AlignExpr.of(align), ProgressExpr.of(value), TooltipExpr.of(tooltip)
        );
    }

    private static CompiledRichText decodeGlyphTemplate(YamlFieldReader r, String id, ElementType type) {
        CompiledRichText resolved = null;
        if (type == ElementType.HEAD) {
            resolved = r.optNullable("target", DialogElements.textCodec());
            if (resolved == null) resolved = r.optNullable("player", DialogElements.textCodec());
        } else if (type == ElementType.ITEM) {
            resolved = r.optNullable("item", DialogElements.textCodec());
        }
        if (resolved == null) resolved = r.optNullable("glyph", DialogElements.textCodec());
        if (resolved != null) return resolved;
        return type == ElementType.IMAGE ? CompiledRichText.compile(id) : ElementStyle.EMPTY_TEXT;
    }

    private static List<ElementOverride> decodeOverrides(YamlNode.@Nullable Seq seq, ConfigDiagnostics diag) {
        if (seq == null) return List.of();
        List<ElementOverride> out = new ArrayList<>(seq.size());
        for (YamlNode item : seq.elements()) {
            if (!(item instanceof YamlNode.Mapping m)) {
                diag.error(item.span(), item.path(), "Each element override branch must be a YAML mapping");
                continue;
            }
            YamlFieldReader r = YamlFieldReader.of(m, diag);
            ConditionExpr cond = r.opt("condition", DialogElements.conditionCodec(), ALWAYS_TRUE);
            StylePatch patch = decodeStylePatch(r);
            boolean explicit = r.has("actions");
            ButtonAction actions = explicit
                    ? r.opt("actions", DialogElements.actionCodec(), ServerActions.EMPTY)
                    : ServerActions.EMPTY;
            r.warnUnknownKeys();
            out.add(new ElementOverride(cond, patch, actions, explicit));
        }
        return out;
    }

    private static StylePatch decodeStylePatch(YamlFieldReader r) {
        CompiledRichText glyph = r.optNullable("glyph", DialogElements.textCodec());
        if (glyph == null) glyph = r.optNullable("target", DialogElements.textCodec());
        if (glyph == null) glyph = r.optNullable("item", DialogElements.textCodec());
        CompiledRichText text = r.optNullable("text", DialogElements.textCodec());
        CompiledRichText color = r.optNullable("color", DialogElements.textCodec());
        CompiledRichText border = r.optNullable("border-color", DialogElements.textCodec());
        CompiledRichText align = r.optNullable("align", DialogElements.textCodec());
        CompiledRichText value = r.optNullable("value", DialogElements.textCodec());
        List<CompiledRichText> tip = r.optNullable("tooltip", DialogElements.textLinesCodec());
        return new StylePatch(
                glyph != null ? GlyphExpr.of(glyph) : null,
                text,
                color != null ? ColorExpr.of(color) : null,
                border != null ? ColorExpr.of(border) : null,
                align != null ? AlignExpr.of(align) : null,
                value != null ? ProgressExpr.of(value) : null,
                tip != null ? TooltipExpr.of(tip) : null
        );
    }
}
