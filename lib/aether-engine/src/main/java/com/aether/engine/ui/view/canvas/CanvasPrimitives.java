package com.aether.engine.ui.view.canvas;

import com.aether.engine.ui.view.canvas.CanvasElements.TextAlign;
import com.aether.engine.ui.view.canvas.CanvasProviders.Glyph;
import com.aether.engine.ui.view.canvas.PixelWidthMetrics.MeasuredLine;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.TextColor;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * Package-private low-level canvas drawing primitives handling cached built-in NineSlice tiling,
 * single glyph placement, cached hit-area fills, sub-row shifted text lines, and MC 26.3 objects.
 */
final class CanvasPrimitives {

    private final CanvasService service;
    private final LineComposer frame;
    private final boolean gridSnapOnly;

    CanvasPrimitives(CanvasService service, LineComposer frame, boolean gridSnapOnly) {
        this.service = service;
        this.frame = frame;
        this.gridSnapOnly = gridSnapOnly;
    }

    boolean drawNineSlice(
            String id, int x, int y, int width, int height,
            @Nullable TextColor tint, @Nullable ClickEvent<?> click, @Nullable HoverEvent<Component> hover
    ) {
        if (gridSnapOnly || width < 16 || height < 16 || id.isEmpty()) return false;
        int builtinIdx = WhiteNineSlice.builtinTemplateIndex(id);
        if (builtinIdx >= 0) {
            drawBuiltinNineSlice(builtinIdx, x, y, width, height, tint, click, hover);
            return true;
        }
        return drawExternalNineSlice(id, x, y, width, height, tint, click, hover);
    }

    boolean drawBuiltinBorder(
            int x, int y, int width, int height,
            TextColor borderTint, @Nullable ClickEvent<?> click, @Nullable HoverEvent<Component> hover
    ) {
        if (gridSnapOnly || width < 16 || height < 16) return false;
        drawBuiltinNineSlice(WhiteNineSlice.BUILTIN_BORDER_INDEX, x, y, width, height, borderTint, click, hover);
        return true;
    }

    boolean drawSingleGlyph(
            String id, int x, int y, int width,
            @Nullable TextColor tint, @Nullable ClickEvent<?> click, @Nullable HoverEvent<Component> hover
    ) {
        if (id.isEmpty()) return false;
        int queryY = gridSnapOnly ? (y / 9) * 9 : y;
        Glyph g = service.resolveGlyph(id, queryY);
        if (g == null || g.advance() > width) return false;
        frame.draw(x, gridSnapOnly ? y / 9 : 0, decorate(g.toComponent(tint), click, hover), g.advance());
        return true;
    }

    void drawHitArea(
            int x, int y, int width, int height,
            @Nullable ClickEvent<?> click, @Nullable HoverEvent<Component> hover
    ) {
        if ((click == null && hover == null) || width < 8 || height < 8) return;
        int[] xs = slicePositions(x, width, 8);
        int[] ys = slicePositions(y, height, 8);
        for (int tileY : ys) {
            Glyph hit = service.resolveHitGlyph(gridSnapOnly ? (tileY / 9) * 9 : tileY);
            Component comp = decorate(hit.toComponent(null), click, hover);
            int line = gridSnapOnly ? tileY / 9 : 0;
            for (int tileX : xs) {
                frame.draw(tileX, line, comp, hit.advance());
            }
        }
    }

    void drawLines(
            List<MeasuredLine> lines, int x, int y, int width, int height,
            @Nullable ClickEvent<?> click, @Nullable HoverEvent<Component> hover, TextAlign align
    ) {
        int baseLine = y / 9;
        int subY = y % 9;
        for (int i = 0, n = lines.size(); i < n; i++) {
            if (i * 9 >= height) break;
            MeasuredLine ml = lines.get(i);
            Component styled = shiftText(decorate(ml.component(), click, hover), subY);
            int lineW = ml.width();
            int drawX = switch (align) {
                case CENTER -> x + Math.max(0, (width - lineW) / 2);
                case RIGHT -> x + Math.max(0, width - lineW);
                case LEFT -> x;
            };
            frame.draw(drawX, baseLine + i, styled, lineW);
        }
    }

    void drawObject(
            Component obj, int x, int y, int width,
            @Nullable ClickEvent<?> click, @Nullable HoverEvent<Component> hover
    ) {
        if (width < PixelWidthMetrics.OBJECT_GLYPH_ADVANCE) return;
        frame.draw(x, y / 9, shiftText(decorate(obj, click, hover), y % 9), PixelWidthMetrics.OBJECT_GLYPH_ADVANCE);
    }

    void drawRepeatedGlyph(
            Glyph glyph, int x, int y, int fillWidth,
            @Nullable TextColor tint, @Nullable ClickEvent<?> click, @Nullable HoverEvent<Component> hover
    ) {
        Component block = decorate(glyph.toComponent(tint), click, hover);
        int line = gridSnapOnly ? y / 9 : 0;
        for (int offset = 0; offset <= fillWidth - glyph.advance(); offset += glyph.advance()) {
            frame.draw(x + offset, line, block, glyph.advance());
        }
    }

    static Component decorate(
            Component comp, @Nullable ClickEvent<?> click, @Nullable HoverEvent<Component> hover
    ) {
        Component out = click != null ? comp.clickEvent(click) : comp;
        return hover != null ? out.hoverEvent(hover) : out;
    }

    private void drawBuiltinNineSlice(
            int tplIdx, int x, int y, int width, int height,
            @Nullable TextColor tint, @Nullable ClickEvent<?> click, @Nullable HoverEvent<Component> hover
    ) {
        int[] xs = slicePositions(x, width, 8);
        int[] ys = slicePositions(y, height, 8);
        for (int r = 0; r < ys.length; r++) {
            int tileY = ys[r];
            int rowBase = (r == 0 ? 0 : (r == ys.length - 1 ? 6 : 3));
            drawTile(xs[0], service.resolveBuiltinTile(tplIdx, rowBase, tileY), tint, click, hover);
            Glyph center = service.resolveBuiltinTile(tplIdx, rowBase + 1, tileY);
            for (int c = 1; c < xs.length - 1; c++) drawTile(xs[c], center, tint, click, hover);
            drawTile(xs[xs.length - 1], service.resolveBuiltinTile(tplIdx, rowBase + 2, tileY), tint, click, hover);
        }
    }

    private boolean drawExternalNineSlice(
            String id, int x, int y, int width, int height,
            @Nullable TextColor tint, @Nullable ClickEvent<?> click, @Nullable HoverEvent<Component> hover
    ) {
        if (service.resolveGlyph(id + "/top-left", y) == null) return false;
        int[] xs = slicePositions(x, width, 8);
        int[] ys = slicePositions(y, height, 8);
        for (int r = 0; r < ys.length; r++) {
            int tileY = ys[r];
            String band = r == 0 ? "top" : (r == ys.length - 1 ? "bottom" : "middle");
            drawTile(xs[0], service.resolveGlyph(id + "/" + band + "-left", tileY), tint, click, hover);
            Glyph center = service.resolveGlyph(id + "/" + band + "-center", tileY);
            for (int c = 1; c < xs.length - 1; c++) drawTile(xs[c], center, tint, click, hover);
            drawTile(xs[xs.length - 1], service.resolveGlyph(id + "/" + band + "-right", tileY), tint, click, hover);
        }
        return true;
    }

    private void drawTile(
            int x, @Nullable Glyph tile, @Nullable TextColor tint,
            @Nullable ClickEvent<?> click, @Nullable HoverEvent<Component> hover
    ) {
        if (tile != null && tile.advance() == 8) {
            frame.draw(x, 0, decorate(tile.toComponent(tint), click, hover), 8);
        }
    }

    private Component shiftText(Component comp, int subY) {
        return gridSnapOnly ? comp : comp.font(service.textShiftFont(subY));
    }

    private static int[] slicePositions(int start, int length, int tile) {
        if (length <= tile * 2) return new int[]{start, start + length - tile};
        int inner = length - tile * 2;
        int mid = (inner + tile - 1) / tile;
        int[] pos = new int[mid + 2];
        pos[0] = start;
        for (int i = 0; i < mid; i++) pos[i + 1] = start + tile + i * tile;
        pos[pos.length - 1] = start + length - tile;
        return pos;
    }
}
