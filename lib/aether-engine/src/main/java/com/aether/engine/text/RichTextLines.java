package com.aether.engine.text;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Package-private multi-line lore expander backing {@link CompiledRichText#renderLines}.
 * Expands pure block-parameter lines (such as {@code {item.lore}}) into lossless Adventure
 * {@link Component} lists and folds adjacent blank separator lines when a block expands empty.
 */
final class RichTextLines {

    private sealed interface ExpandedLine permits VisibleLine, EmptyBlock {}
    private sealed interface VisibleLine extends ExpandedLine permits Content, Blank {
        Component component();
    }
    private record Content(Component component) implements VisibleLine {}
    private record Blank(Component component) implements VisibleLine {}
    private enum EmptyBlock implements ExpandedLine { INSTANCE }

    private RichTextLines() {}

    static List<Component> renderLines(
            List<CompiledRichText> templates,
            @Nullable PlaceholderService placeholders,
            @Nullable OfflinePlayer primary,
            @Nullable Player viewer,
            @Nullable TextParams params,
            TagResolver... extraResolvers
    ) {
        List<ExpandedLine> expanded = new ArrayList<>(templates.size() + 4);
        boolean anyEmptyBlock = false;
        for (int i = 0, n = templates.size(); i < n; i++) {
            CompiledRichText tpl = templates.get(i);
            String pureKey = tpl.pureParamKey();
            List<Component> block = (pureKey != null && params != null) ? params.lines(pureKey) : null;
            if (block != null) {
                if (block.isEmpty()) {
                    expanded.add(EmptyBlock.INSTANCE);
                    anyEmptyBlock = true;
                } else {
                    for (int j = 0, m = block.size(); j < m; j++) {
                        expanded.add(new Content(block.get(j)));
                    }
                }
                continue;
            }
            Component line = tpl.render(placeholders, primary, viewer, params, extraResolvers);
            expanded.add(tpl.raw().isEmpty() ? new Blank(line) : new Content(line));
        }
        return anyEmptyBlock ? foldAdjacentBlanks(expanded) : extractComponents(expanded);
    }

    private static List<Component> foldAdjacentBlanks(List<ExpandedLine> lines) {
        int n = lines.size();
        boolean[] drop = new boolean[n];
        for (int i = 0; i < n; i++) {
            if (lines.get(i) instanceof EmptyBlock) {
                markDroppedBlanks(lines, i, drop);
            }
        }
        List<Component> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            if (!drop[i] && lines.get(i) instanceof VisibleLine visible) {
                out.add(visible.component());
            }
        }
        return List.copyOf(out);
    }

    private static void markDroppedBlanks(List<ExpandedLine> lines, int idx, boolean[] drop) {
        drop[idx] = true;
        boolean before = hasContentBefore(lines, idx);
        boolean after = hasContentAfter(lines, idx);
        boolean prevBlank = isBlankAt(lines, idx - 1);
        boolean nextBlank = isBlankAt(lines, idx + 1);
        if (!before && nextBlank) drop[idx + 1] = true;
        if (!after && prevBlank) drop[idx - 1] = true;
        if (before && after && prevBlank && nextBlank) drop[idx + 1] = true;
    }

    private static boolean isBlankAt(List<ExpandedLine> lines, int idx) {
        return idx >= 0 && idx < lines.size() && lines.get(idx) instanceof Blank;
    }

    private static List<Component> extractComponents(List<ExpandedLine> lines) {
        List<Component> out = new ArrayList<>(lines.size());
        for (int i = 0, n = lines.size(); i < n; i++) {
            if (lines.get(i) instanceof VisibleLine visible) {
                out.add(visible.component());
            }
        }
        return List.copyOf(out);
    }

    private static boolean hasContentBefore(List<ExpandedLine> lines, int idx) {
        for (int i = idx - 1; i >= 0; i--) {
            if (lines.get(i) instanceof Content) return true;
        }
        return false;
    }

    private static boolean hasContentAfter(List<ExpandedLine> lines, int idx) {
        for (int i = idx + 1, n = lines.size(); i < n; i++) {
            if (lines.get(i) instanceof Content) return true;
        }
        return false;
    }
}
