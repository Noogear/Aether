package com.aether.engine.ui.view.canvas;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.TextReplacementConfig;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Pixel-accurate multi-line Adventure {@link Component} compositor supporting asymmetric
 * {@code align-input} left/right viewport padding and delegate horizontal spacing via
 * {@link CanvasService#move(int)}.
 */
public final class LineComposer {

    private static final TextReplacementConfig STRIP_LF = TextReplacementConfig.builder()
            .matchLiteral("\n")
            .replacement(" ")
            .build();
    private static final TextReplacementConfig STRIP_CR = TextReplacementConfig.builder()
            .matchLiteral("\r")
            .replacement(" ")
            .build();

    private final CanvasService service;
    private final int contentWidth;
    private final int leftPadding;
    private final int totalWidth;
    private final List<Line> lines;

    private static final class Line {
        final TextComponent.Builder text = Component.text();
        int cursorX;
    }

    public LineComposer(int contentWidth, int height, int leftPadding, int totalWidth, CanvasService service) {
        if (contentWidth < 1 || totalWidth > CanvasElements.MAX_CANVAS_WIDTH
                || height < 1 || height > CanvasElements.MAX_CANVAS_HEIGHT
                || leftPadding < 0 || leftPadding + contentWidth > totalWidth) {
            throw new IllegalArgumentException("Canvas dimensions out of bounds: "
                    + contentWidth + "x" + height + " padL=" + leftPadding + " total=" + totalWidth);
        }
        this.service = Objects.requireNonNull(service, "service");
        this.contentWidth = contentWidth;
        this.leftPadding = leftPadding;
        this.totalWidth = totalWidth;
        int lineCount = (height + 8) / 9;
        this.lines = new ArrayList<>(lineCount);
        for (int i = 0; i < lineCount; i++) {
            this.lines.add(new Line());
        }
    }

    /** Draws {@code content} with horizontal pixel {@code advance} at canvas coordinate {@code (x, line)}. */
    public void draw(int x, int lineIndex, Component content, int advance) {
        if (lineIndex < 0 || lineIndex >= lines.size() || x < 0 || x >= contentWidth
                || advance < 0 || advance > contentWidth - x) {
            return;
        }
        Line target = lines.get(lineIndex);
        int targetX = leftPadding + x;
        int delta = targetX - target.cursorX;
        if (delta != 0) {
            target.text.append(service.move(delta));
        }
        target.text.append(containsNewline(content) ? sanitizeSingleLine(content) : content);
        target.cursorX = targetX + advance;
    }

    /** Finalizes all lines into a single padded multi-line {@link Component}. */
    public Component compose() {
        TextComponent.Builder out = Component.text();
        for (int i = 0, n = lines.size(); i < n; i++) {
            if (i > 0) out.appendNewline();
            Line line = lines.get(i);
            out.append(line.text.build());
            int trailing = totalWidth - line.cursorX;
            if (trailing != 0) {
                out.append(service.move(trailing));
            }
        }
        return out.build();
    }

    private static boolean containsNewline(Component node) {
        if (node instanceof TextComponent tc) {
            String s = tc.content();
            if (s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0) return true;
        }
        List<Component> children = node.children();
        for (int i = 0, n = children.size(); i < n; i++) {
            if (containsNewline(children.get(i))) return true;
        }
        return false;
    }

    private static Component sanitizeSingleLine(Component content) {
        return content.replaceText(STRIP_CR).replaceText(STRIP_LF);
    }
}
