package com.aether.engine.ui.view.canvas;

import com.aether.engine.ui.view.canvas.CanvasElements.Element;
import com.aether.engine.ui.view.canvas.CanvasElements.ElementStyle;
import com.aether.engine.ui.view.canvas.CanvasElements.GridSpec;
import com.aether.engine.ui.view.canvas.CanvasElements.Rect;
import com.aether.engine.ui.view.canvas.CanvasElements.SourceSpec;
import com.aether.engine.ui.view.canvas.CanvasElements.TextAlign;
import com.aether.engine.ui.view.canvas.CanvasRenderer.ResolvedNode;
import com.aether.engine.ui.view.canvas.PixelWidthMetrics.MeasuredLine;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.dialog.DialogElements.BodyRenderContext;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.TextColor;

import java.util.List;

/**
 * Package-private data-bound container compositor handling {@code list}, {@code bubble_list},
 * and {@code grid} elements inside {@link CanvasRenderer}.
 */
final class CanvasContainerRenderer {

    private final CanvasRenderer parent;

    CanvasContainerRenderer(CanvasRenderer parent) {
        this.parent = parent;
    }

    void drawList(Element element, int x, int y, BodyRenderContext ctx) {
        SourceSpec spec = element.source();
        if (spec == null) return;
        List<Entry> rows = ctx.sourceEntries(spec.sourceId());
        if (rows.isEmpty()) return;
        Rect bounds = element.bounds();
        int rowH = spec.rowHeight();
        int count = Math.min(bounds.height() / rowH, rows.size());
        int offset = ctx.sourceWindowOffset(spec.sourceId());
        for (int i = 0; i < count; i++) {
            int dataIdx = spec.bottomUp() ? rows.size() - 1 - i : i;
            int rowY = spec.bottomUp() ? y + bounds.height() - (i + 1) * rowH : y + i * rowH;
            BodyRenderContext rowCtx = ctx.withRow(spec.sourceId(), rows.get(dataIdx), dataIdx, rows.size(), offset + dataIdx);
            drawRowContainer(element, x, rowY, bounds.width(), rowH, rowCtx);
        }
    }

    void drawGrid(Element element, int x, int y, BodyRenderContext ctx) {
        SourceSpec spec = element.source();
        GridSpec grid = element.grid();
        if (spec == null || grid == null) return;
        List<Entry> rows = ctx.sourceEntries(spec.sourceId());
        if (rows.isEmpty()) return;
        Rect bounds = element.bounds();
        int cols = grid.columns();
        int stepX = grid.cellWidth() + grid.gapX();
        int stepY = grid.cellHeight() + grid.gapY();
        int offset = ctx.sourceWindowOffset(spec.sourceId());
        for (int i = 0, n = rows.size(); i < n; i++) {
            int cellX = x + (i % cols) * stepX;
            int cellY = y + (i / cols) * stepY;
            if (cellX + grid.cellWidth() > x + bounds.width() || cellY + grid.cellHeight() > y + bounds.height()) {
                continue;
            }
            BodyRenderContext rowCtx = ctx.withRow(spec.sourceId(), rows.get(i), i, n, offset + i);
            drawRowContainer(element, cellX, cellY, grid.cellWidth(), grid.cellHeight(), rowCtx);
        }
    }

    void drawBubbleList(Element element, int x, int y, BodyRenderContext ctx) {
        SourceSpec spec = element.source();
        if (spec == null) return;
        List<Entry> rows = ctx.sourceEntries(spec.sourceId());
        if (rows.isEmpty()) return;
        Rect bounds = element.bounds();
        int areaW = bounds.width();
        int areaH = bounds.height();
        int maxText = Math.max(1, areaW - 16);
        int cursorY = spec.bottomUp() ? y + areaH : y;
        int offset = ctx.sourceWindowOffset(spec.sourceId());
        int count = rows.size();
        for (int i = 0; i < count; i++) {
            int dataIdx = spec.bottomUp() ? count - 1 - i : i;
            BodyRenderContext rowCtx = ctx.withRow(spec.sourceId(), rows.get(dataIdx), dataIdx, count, offset + dataIdx);
            int used = drawBubbleRow(element, spec, x, y, areaW, areaH, maxText, cursorY, rowCtx);
            if (used < 0) break;
            cursorY = spec.bottomUp() ? cursorY - used - 2 : cursorY + used + 2;
        }
    }

    private int drawBubbleRow(
            Element element, SourceSpec spec, int x, int y, int areaW, int areaH,
            int maxText, int cursorY, BodyRenderContext rowCtx
    ) {
        ResolvedNode node = parent.resolveNode(element, rowCtx);
        ElementStyle style = node.style();
        Component msg = parent.renderStyledText(style.text(), rowCtx);
        List<MeasuredLine> lines = parent.service().metrics().wrapMeasured(msg, maxText);
        int maxLineW = measureMaxLineWidth(lines);
        int bubbleH = Math.max(spec.rowHeight(), lines.size() * 9 + 7);
        int rowY = spec.bottomUp() ? cursorY - bubbleH : cursorY;
        if (rowY < y || rowY + bubbleH > y + areaH) return -1;

        int bubbleW = Math.min(areaW, Math.max(24, maxLineW + 12));
        TextAlign align = resolveBubbleAlign(style, rowCtx);
        int bubbleX = switch (align) {
            case RIGHT -> x + areaW - bubbleW;
            case CENTER -> x + (areaW - bubbleW) / 2;
            case LEFT -> x;
        };
        ClickEvent<?> click = rowCtx.clickEvent(node.action());
        HoverEvent<Component> hover = style.tooltip().resolve(rowCtx);
        String skin = style.glyph().resolve(rowCtx);
        CanvasPrimitives p = parent.primitives();
        TextColor tint = style.color().resolve(rowCtx);
        TextColor borderTint = style.borderColor().resolve(rowCtx);
        if (p.drawNineSlice(skin, bubbleX, rowY, bubbleW, bubbleH, tint, click, hover)) {
            if (borderTint != null) p.drawBuiltinBorder(bubbleX, rowY, bubbleW, bubbleH, borderTint, click, hover);
            p.drawLines(lines, bubbleX + 6, rowY + 3, bubbleW - 12, bubbleH - 4, click, hover, TextAlign.LEFT);
        } else {
            if (!p.drawSingleGlyph(skin, bubbleX, rowY, bubbleW, tint, click, hover)
                    && (click != null || hover != null)) {
                p.drawHitArea(bubbleX, rowY, bubbleW, bubbleH, click, hover);
            }
            p.drawLines(lines, bubbleX + 2, rowY, bubbleW - 4, bubbleH, click, hover, TextAlign.LEFT);
        }
        drawChildren(element.children(), bubbleX, rowY, rowCtx);
        return bubbleH;
    }

    private void drawRowContainer(
            Element element, int x, int y, int width, int height, BodyRenderContext rowCtx
    ) {
        ResolvedNode node = parent.resolveNode(element, rowCtx);
        ClickEvent<?> click = rowCtx.clickEvent(node.action());
        HoverEvent<Component> hover = node.style().tooltip().resolve(rowCtx);
        drawChildren(element.children(), x, y, rowCtx);
        if (click != null || hover != null) {
            parent.primitives().drawHitArea(x, y, width, height, click, hover);
        }
    }

    private void drawChildren(List<Element> children, int originX, int originY, BodyRenderContext ctx) {
        for (int i = 0, n = children.size(); i < n; i++) {
            parent.drawElement(children.get(i), originX, originY, ctx);
        }
    }

    private static int measureMaxLineWidth(List<MeasuredLine> lines) {
        int max = 0;
        for (int i = 0, n = lines.size(); i < n; i++) {
            max = Math.max(max, lines.get(i).width());
        }
        return max;
    }

    private static TextAlign resolveBubbleAlign(ElementStyle style, BodyRenderContext rowCtx) {
        TextAlign configured = style.align().resolve(rowCtx);
        if (configured != null) return configured;
        String rowAlign = rowCtx.resolveParamString("row.align");
        if (rowAlign != null) {
            TextAlign parsed = TextAlign.parse(rowAlign);
            if (parsed != null) return parsed;
        }
        String self = rowCtx.resolveParamString("row.self");
        if (self == null) self = rowCtx.resolveParamString("msg.self");
        return "true".equalsIgnoreCase(self) ? TextAlign.RIGHT : TextAlign.LEFT;
    }
}
