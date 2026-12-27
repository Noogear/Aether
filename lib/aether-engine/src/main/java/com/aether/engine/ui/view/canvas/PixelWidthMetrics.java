package com.aether.engine.ui.view.canvas;

import com.aether.core.config.YamlLoader;
import com.aether.core.config.YamlNode;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.engine.ui.view.canvas.CanvasProviders.FontMetricsProvider;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.ObjectComponent;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.Style;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Pixel-width measurement and styled line-wrapping engine for Dialog Canvas text.
 * Resolves exact glyph advances from an optional live {@link FontMetricsProvider}
 * (such as CraftEngine's {@code JavaFontResolver}), optional {@code glyph-widths.yml} overrides,
 * and a built-in Minecraft 26.3 fallback table. Wraps Latin/English text on word boundaries while
 * wrapping CJK/ideographic scripts per character.
 */
@ThreadSafe
public final class PixelWidthMetrics {

    /** Pixel advance reserved for inline MC 26.3 {@link ObjectComponent} sprites and player heads. */
    public static final int OBJECT_GLYPH_ADVANCE = 9;

    /** Wrapped line paired with its already-measured rendered pixel width. */
    public record MeasuredLine(Component component, int width) {}

    private static final Logger LOGGER = LoggerFactory.getLogger(PixelWidthMetrics.class);
    private static final String NARROW = "!:;.,i|'`";
    private static final String WIDTH_4 = "()[]{}tI*<>";

    private sealed interface Run permits TextRun, AtomicRun {}
    private record TextRun(String text, Style style, boolean bold) implements Run {}
    private record AtomicRun(Component component, int width) implements Run {}

    private record OverrideTable(int[] codePoints, int[] widths) {
        static final OverrideTable EMPTY = new OverrideTable(new int[0], new int[0]);

        int lookup(int codePoint) {
            if (codePoints.length == 0) return -1;
            int idx = Arrays.binarySearch(codePoints, codePoint);
            return idx >= 0 ? widths[idx] : -1;
        }
    }

    private volatile @Nullable FontMetricsProvider liveProvider;
    private volatile OverrideTable overrides = OverrideTable.EMPTY;

    public PixelWidthMetrics() {}

    /** Binds or clears the live resource-pack font metrics provider. */
    public void setLiveProvider(@Nullable FontMetricsProvider provider) {
        this.liveProvider = provider;
    }

    /** Replaces manual code-point width overrides using parallel primitive arrays. */
    public void setOverrides(int[] codePoints, int[] widths) {
        Objects.requireNonNull(codePoints, "codePoints");
        Objects.requireNonNull(widths, "widths");
        if (codePoints.length != widths.length) {
            throw new IllegalArgumentException("Override codePoints and widths length mismatch");
        }
        this.overrides = buildSortedTable(codePoints, widths, codePoints.length);
    }

    /** Loads optional {@code glyph-widths.yml} overrides mapping characters or hex code points to pixel widths. */
    public void reloadOverridesYaml(Path file) {
        Objects.requireNonNull(file, "file");
        if (!Files.isRegularFile(file)) {
            this.overrides = OverrideTable.EMPTY;
            return;
        }
        try {
            var doc = YamlLoader.loadFile(file);
            this.overrides = parseWidthMapping(doc.asNode());
        } catch (RuntimeException ex) {
            LOGGER.warn("Failed to load canvas glyph-widths overrides from {}", file, ex);
        }
    }

    /** Measures the total rendered pixel width of {@code component}. */
    public int width(Component component) {
        Objects.requireNonNull(component, "component");
        return measureComponent(component, false);
    }

    /** Returns the pixel advance of a single Unicode code point (excluding bold +1). */
    public int charWidth(int codePoint) {
        if (codePoint == '\n' || codePoint == '\r' || Character.getType(codePoint) == Character.NON_SPACING_MARK) {
            return 0;
        }
        int ov = overrides.lookup(codePoint);
        if (ov >= 0) return ov;
        FontMetricsProvider live = liveProvider;
        if (live != null) {
            float measured = live.advance(codePoint);
            if (measured > 0.0F) return Math.round(measured);
        }
        return builtinWidth(codePoint);
    }

    /**
     * Wraps a styled Adventure {@link Component} into pixel-bounded lines with pre-computed line
     * widths, skipping intermediate run buffers for simple single-line literals that fit {@code limit}.
     */
    public List<MeasuredLine> wrapMeasured(Component component, int limit) {
        Objects.requireNonNull(component, "component");
        if (limit < 1) throw new IllegalArgumentException("Canvas wrap width must be >= 1: " + limit);
        if (component instanceof TextComponent tc && tc.children().isEmpty()) {
            String text = tc.content();
            if (text.indexOf('\n') < 0 && text.indexOf('\r') < 0) {
                boolean bold = tc.decoration(TextDecoration.BOLD) == TextDecoration.State.TRUE;
                int w = measureString(text, bold);
                if (w <= limit) return List.of(new MeasuredLine(component, w));
            }
        }
        List<Run> runs = new ArrayList<>();
        collectRuns(component, Style.empty(), runs);
        WrapState state = new WrapState(limit);
        for (int i = 0, n = runs.size(); i < n; i++) {
            Run run = runs.get(i);
            if (run instanceof AtomicRun atomic) {
                state.appendAtomic(atomic);
            } else if (run instanceof TextRun textRun) {
                appendTextRun(state, textRun);
            }
        }
        return state.finish();
    }

    /**
     * Wraps a styled Adventure {@link Component} into pixel-bounded lines, preserving component
     * styles, inline sprites/heads, explicit newlines, English word boundaries, and CJK char breaks.
     */
    public List<Component> wrapStyled(Component component, int limit) {
        List<MeasuredLine> measured = wrapMeasured(component, limit);
        List<Component> out = new ArrayList<>(measured.size());
        for (int i = 0, n = measured.size(); i < n; i++) {
            out.add(measured.get(i).component());
        }
        return List.copyOf(out);
    }

    /** Wraps plain text into pixel-bounded lines with English word boundaries and CJK char breaks. */
    public List<String> wrapPlain(String value, int limit) {
        List<MeasuredLine> wrapped = wrapMeasured(Component.text(Objects.requireNonNull(value, "value")), limit);
        List<String> out = new ArrayList<>(wrapped.size());
        for (int i = 0, n = wrapped.size(); i < n; i++) {
            out.add(PlainTextComponentSerializer.plainText().serialize(wrapped.get(i).component()));
        }
        return List.copyOf(out);
    }

    private void appendTextRun(WrapState state, TextRun run) {
        String text = run.text();
        int len = text.length();
        int i = 0;
        while (i < len) {
            int cp = text.codePointAt(i);
            int next = i + Character.charCount(cp);
            if (cp == '\n' || cp == '\r') {
                state.newLine();
                i = (cp == '\r' && next < len && text.charAt(next) == '\n') ? next + 1 : next;
            } else if (cp == ' ') {
                appendSpace(state, run.style());
                i = next;
            } else if (isBreakableChar(cp)) {
                appendSingleChar(state, text.substring(i, next), cp, run.style(), run.bold());
                i = next;
            } else {
                int wordEnd = findWordEnd(text, i, len);
                appendWord(state, text.substring(i, wordEnd), run.style(), run.bold());
                i = wordEnd;
            }
        }
    }

    private void appendSpace(WrapState state, Style style) {
        if (state.lineWidth <= 0) return;
        state.queueSpace(style, charWidth(' '));
    }

    private void appendSingleChar(WrapState state, String glyph, int cp, Style style, boolean bold) {
        int w = glyphWidth(cp, bold);
        int extraSpace = state.pendingSpaceWidth;
        if (state.lineWidth > 0 && state.lineWidth + extraSpace + w > state.limit) {
            state.newLine();
        }
        state.flushPendingSpace();
        state.appendSegment(glyph, style, w);
    }

    private void appendWord(WrapState state, String word, Style style, boolean bold) {
        int wordWidth = measureString(word, bold);
        int extraSpace = state.pendingSpaceWidth;
        if (state.lineWidth + extraSpace + wordWidth <= state.limit) {
            state.flushPendingSpace();
            state.appendSegment(word, style, wordWidth);
            return;
        }
        if (state.lineWidth > 0 && wordWidth <= state.limit) {
            state.newLine();
            state.appendSegment(word, style, wordWidth);
            return;
        }
        state.flushPendingSpace();
        int start = 0;
        for (int i = 0, n = word.length(); i < n;) {
            int cp = word.codePointAt(i);
            int next = i + Character.charCount(cp);
            int cw = glyphWidth(cp, bold);
            if (state.lineWidth > 0 && state.lineWidth + cw > state.limit) {
                if (i > start) state.appendRaw(word.substring(start, i), style);
                state.newLine();
                start = i;
            }
            state.lineWidth += cw;
            i = next;
        }
        if (start < word.length()) state.appendRaw(word.substring(start), style);
    }

    private static int findWordEnd(String text, int start, int len) {
        int i = start;
        while (i < len) {
            int cp = text.codePointAt(i);
            if (cp == ' ' || cp == '\n' || cp == '\r' || isBreakableChar(cp)) break;
            i += Character.charCount(cp);
        }
        return i;
    }

    private static boolean isBreakableChar(int cp) {
        return cp >= 0x2E80 || Character.isIdeographic(cp);
    }

    private void collectRuns(Component component, Style inherited, List<Run> out) {
        Style merged = component.style().merge(inherited, Style.Merge.Strategy.IF_ABSENT_ON_TARGET);
        boolean bold = merged.decoration(TextDecoration.BOLD) == TextDecoration.State.TRUE;
        if (component instanceof ObjectComponent obj) {
            out.add(new AtomicRun(obj.children(List.of()).style(merged), OBJECT_GLYPH_ADVANCE));
        } else if (component instanceof TextComponent literal) {
            if (!literal.content().isEmpty()) out.add(new TextRun(literal.content(), merged, bold));
        } else {
            Component self = component.children(List.of()).style(merged);
            String plain = PlainTextComponentSerializer.plainText().serialize(self);
            int est = plain.isEmpty() ? OBJECT_GLYPH_ADVANCE : measureString(plain, bold);
            out.add(new AtomicRun(self, est));
        }
        for (Component child : component.children()) collectRuns(child, merged, out);
    }

    private int measureComponent(Component text, boolean inheritedBold) {
        TextDecoration.State own = text.decoration(TextDecoration.BOLD);
        boolean bold = own == TextDecoration.State.NOT_SET ? inheritedBold : own == TextDecoration.State.TRUE;
        int sum;
        if (text instanceof ObjectComponent) {
            sum = OBJECT_GLYPH_ADVANCE;
        } else if (text instanceof TextComponent literal) {
            sum = measureString(literal.content(), bold);
        } else {
            String plain = PlainTextComponentSerializer.plainText().serialize(text.children(List.of()));
            sum = plain.isEmpty() ? 0 : measureString(plain, bold);
        }
        for (Component child : text.children()) sum += measureComponent(child, bold);
        return sum;
    }

    private int measureString(String value, boolean bold) {
        int sum = 0;
        for (int i = 0, n = value.length(); i < n;) {
            int cp = value.codePointAt(i);
            sum += glyphWidth(cp, bold);
            i += Character.charCount(cp);
        }
        return sum;
    }

    private int glyphWidth(int cp, boolean bold) {
        int base = charWidth(cp);
        return base + (bold && cp != ' ' && base > 0 ? 1 : 0);
    }

    private static int builtinWidth(int cp) {
        if (cp == ' ') return 4;
        if (NARROW.indexOf(cp) >= 0) return 2;
        if (cp == 'l' || cp == '"') return 3;
        if (WIDTH_4.indexOf(cp) >= 0) return 4;
        if (cp == 'f' || cp == 'k') return 5;
        if (cp == '@' || cp == '~') return 7;
        if (cp >= 0x2E80) return 9;
        return 6;
    }

    private static OverrideTable parseWidthMapping(YamlNode root) {
        if (!(root instanceof YamlNode.Mapping map)) return OverrideTable.EMPTY;
        YamlNode widthsNode = map.childAdaptive("widths");
        YamlNode.Mapping source = widthsNode instanceof YamlNode.Mapping sub ? sub : map;
        int cap = source.entries().size();
        if (cap == 0) return OverrideTable.EMPTY;
        int[] keys = new int[cap];
        int[] vals = new int[cap];
        int count = 0;
        for (var entry : source.entries().entrySet()) {
            int cp = parseCodePointKey(entry.getKey());
            if (cp < 0 || !(entry.getValue() instanceof YamlNode.Scalar sc)) continue;
            int w = tryParseNonNegInt(sc.asString().strip());
            if (w >= 0) {
                keys[count] = cp;
                vals[count] = w;
                count++;
            }
        }
        return buildSortedTable(keys, vals, count);
    }

    private static OverrideTable buildSortedTable(int[] rawKeys, int[] rawVals, int count) {
        if (count == 0) return OverrideTable.EMPTY;
        long[] packed = new long[count];
        for (int i = 0; i < count; i++) {
            packed[i] = (((long) rawKeys[i]) << 32) | (rawVals[i] & 0xFFFFFFFFL);
        }
        Arrays.sort(packed);
        int[] keys = new int[count];
        int[] vals = new int[count];
        int out = 0;
        for (int i = 0; i < count; i++) {
            int k = (int) (packed[i] >>> 32);
            int v = (int) packed[i];
            if (out > 0 && keys[out - 1] == k) {
                vals[out - 1] = v;
            } else {
                keys[out] = k;
                vals[out] = v;
                out++;
            }
        }
        return new OverrideTable(Arrays.copyOf(keys, out), Arrays.copyOf(vals, out));
    }

    private static int parseCodePointKey(String key) {
        String s = key.strip();
        if (s.isEmpty()) return -1;
        if (s.codePointCount(0, s.length()) == 1) return s.codePointAt(0);
        if (s.length() > 2 && (s.startsWith("U+") || s.startsWith("u+") || s.startsWith("0x") || s.startsWith("0X"))) {
            try {
                return Integer.parseInt(s.substring(2), 16);
            } catch (NumberFormatException ignored) {
                return -1;
            }
        }
        return -1;
    }

    private static int tryParseNonNegInt(String raw) {
        try {
            int val = Integer.parseInt(raw);
            return val >= 0 ? val : -1;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private static final class WrapState {
        final int limit;
        final List<MeasuredLine> lines = new ArrayList<>();
        net.kyori.adventure.text.TextComponent.Builder current = Component.text();
        int lineWidth;
        @Nullable Style pendingSpaceStyle;
        int pendingSpaceWidth;

        WrapState(int limit) { this.limit = limit; }

        void queueSpace(Style style, int width) {
            pendingSpaceStyle = style;
            pendingSpaceWidth = width;
        }

        void flushPendingSpace() {
            if (pendingSpaceStyle != null && pendingSpaceWidth > 0) {
                current.append(Component.text(" ", pendingSpaceStyle));
                lineWidth += pendingSpaceWidth;
            }
            pendingSpaceStyle = null;
            pendingSpaceWidth = 0;
        }

        void appendAtomic(AtomicRun atomic) {
            if (lineWidth > 0 && lineWidth + pendingSpaceWidth + atomic.width() > limit) newLine();
            flushPendingSpace();
            current.append(atomic.component());
            lineWidth += atomic.width();
        }

        void appendSegment(String text, Style style, int width) {
            current.append(Component.text(text, style));
            lineWidth += width;
        }

        void appendRaw(String text, Style style) {
            current.append(Component.text(text, style));
        }

        void newLine() {
            pendingSpaceStyle = null;
            pendingSpaceWidth = 0;
            lines.add(new MeasuredLine(current.build(), lineWidth));
            current = Component.text();
            lineWidth = 0;
        }

        List<MeasuredLine> finish() {
            lines.add(new MeasuredLine(current.build(), lineWidth));
            return List.copyOf(lines);
        }
    }
}
