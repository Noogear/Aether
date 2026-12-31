package com.aether.engine.ui.menu;

import it.unimi.dsi.fastutil.chars.Char2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.Objects;

/**
 * Immutable character-grid layout compiling chest (1..6×9), 3×3 grid, or hopper (1×5)
 * row patterns into primitive {@code int[]} slot tables (zero boxed {@code List<Integer>}, {@code PERF-04}).
 */
public final class MenuLayout {

    public static final int COLUMNS = 9;
    public static final int MAX_ROWS = 6;

    private final MenuKind kind;
    private final char[] grid;
    private final Char2ObjectOpenHashMap<int[]> slotsBySymbol;

    private MenuLayout(MenuKind kind, char[] grid, Char2ObjectOpenHashMap<int[]> slotsBySymbol) {
        this.kind = kind;
        this.grid = grid;
        this.slotsBySymbol = slotsBySymbol;
    }

    public static MenuLayout of(String... patternRows) {
        Objects.requireNonNull(patternRows, "patternRows");
        return of(MenuKind.chestRows(patternRows.length), patternRows);
    }

    public static MenuLayout of(MenuKind kind, String... patternRows) {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(patternRows, "patternRows");
        int rows = kind.rows(), cols = kind.columns();
        if (patternRows.length != rows) {
            throw new IllegalArgumentException("MenuLayout for " + kind + " requires " + rows + " row(s), got " + patternRows.length);
        }
        char[] grid = new char[rows * cols];
        Char2ObjectOpenHashMap<IntArrayList> collector = new Char2ObjectOpenHashMap<>();
        for (int r = 0; r < rows; r++) {
            String row = Objects.requireNonNull(patternRows[r], "patternRows[" + r + "]");
            if (row.length() != cols) {
                throw new IllegalArgumentException("MenuLayout row " + r + " for " + kind + " must have length " + cols + ", got " + row.length());
            }
            for (int c = 0; c < cols; c++) {
                int slot = r * cols + c;
                char ch = row.charAt(c);
                grid[slot] = ch;
                collector.computeIfAbsent(ch, ignored -> new IntArrayList(4)).add(slot);
            }
        }
        Char2ObjectOpenHashMap<int[]> compiled = new Char2ObjectOpenHashMap<>(collector.size());
        var it = collector.char2ObjectEntrySet().fastIterator();
        while (it.hasNext()) {
            var entry = it.next();
            compiled.put(entry.getCharKey(), entry.getValue().toIntArray());
        }
        return new MenuLayout(kind, grid, compiled);
    }

    public MenuKind kind() { return kind; }
    public int rows() { return kind.rows(); }
    public int columns() { return kind.columns(); }
    public int size() { return kind.size(); }

    public char symbolAt(int slot) {
        if (slot < 0 || slot >= grid.length) {
            throw new IndexOutOfBoundsException("Slot " + slot + " out of bounds for size " + grid.length);
        }
        return grid[slot];
    }

    public int[] slotsOf(char symbol) {
        int[] raw = slotsBySymbol.get(symbol);
        return raw == null ? new int[0] : Arrays.copyOf(raw, raw.length);
    }

    public int firstSlot(char symbol) {
        int[] raw = slotsBySymbol.get(symbol);
        return raw == null ? -1 : raw[0];
    }

    public int countOf(char symbol) {
        int[] raw = slotsBySymbol.get(symbol);
        return raw == null ? 0 : raw.length;
    }

    /** Returns every distinct symbol present in this layout. */
    public char[] symbols() {
        return slotsBySymbol.keySet().toCharArray();
    }

    int @Nullable [] rawSlotsOf(char symbol) { return slotsBySymbol.get(symbol); }

    /** Prefer an empty cell between neighbors or keep items close to the center. */
    public enum CenterSpacing { SPREAD, COMPACT }

    private static final int[] EMPTY_SLOTS = new int[0];

    /** Centers items on the container grid, capping the result at its capacity. */
    public static int[] centeredSlots(MenuKind kind, int count, CenterSpacing spacing) {
        Objects.requireNonNull(spacing, "spacing");
        if (count <= 0) return EMPTY_SLOTS;
        int rows = kind.rows();
        int cols = kind.columns();
        int n = Math.min(count, kind.size());
        int usedRows = chooseRowCount(rows, cols, n, spacing);
        int[] rowIndices = symmetricAxis(rows, usedRows, spacing);
        int[] perRow = distributePerRow(usedRows, n);
        int[] result = new int[n];
        int pos = 0;
        for (int r = 0; r < usedRows; r++) {
            int rowBase = rowIndices[r] * cols;
            int[] colIndices = symmetricAxis(cols, perRow[r], spacing);
            for (int c : colIndices) {
                result[pos++] = rowBase + c;
            }
        }
        return result;
    }

    private static int chooseRowCount(int rows, int cols, int n, CenterSpacing spacing) {
        if (rows == 1) return 1;
        int minRows;
        if (spacing == CenterSpacing.SPREAD) {
            int spreadCap = Math.max(1, (cols + 1) / 2);
            minRows = n <= rows * spreadCap ? (n + spreadCap - 1) / spreadCap : (n + cols - 1) / cols;
        } else {
            minRows = (n + cols - 1) / cols;
        }
        minRows = Math.min(rows, minRows);
        if (minRows < rows && (minRows & 1) == 0 && (n & 1) == 1) {
            minRows++;
        }
        return minRows;
    }

    private static int[] distributePerRow(int usedRows, int total) {
        int[] perRow = new int[usedRows];
        int base = total / usedRows;
        int rem = total % usedRows;
        Arrays.fill(perRow, base);
        if (rem > 0) {
            int[] bonusRows = symmetricAxis(usedRows, rem, CenterSpacing.COMPACT);
            for (int idx : bonusRows) perRow[idx]++;
        }
        return perRow;
    }

    /** Symmetric 1D placement of {@code count} items across {@code length} cells. */
    private static int[] symmetricAxis(int length, int count, CenterSpacing spacing) {
        if (count <= 0 || length <= 0) return EMPTY_SLOTS;
        int k = Math.min(count, length);
        boolean evenAxis = (length & 1) == 0;
        boolean evenCount = (k & 1) == 0;
        if (evenAxis && evenCount && spacing == CenterSpacing.SPREAD && k * 2 <= length) {
            return mirrorPairSpread(length, k);
        }
        if (spacing == CenterSpacing.SPREAD && (2 * k - 1) <= length) {
            return stridedAxis(length, k, 2);
        }
        if (!evenAxis && evenCount) {
            return splitAroundCenter(length / 2, k);
        }
        return stridedAxis(length, k, 1);
    }

    private static int[] mirrorPairSpread(int length, int count) {
        int[] out = new int[count];
        int half = count / 2;
        int[] left = symmetricAxis(length / 2, half, CenterSpacing.SPREAD);
        for (int i = 0; i < half; i++) {
            out[i] = left[i];
            out[count - 1 - i] = length - 1 - left[i];
        }
        return out;
    }

    private static int[] stridedAxis(int length, int count, int step) {
        int[] out = new int[count];
        int span = (count - 1) * step + 1;
        int start = (length - span) / 2;
        for (int i = 0; i < count; i++) out[i] = start + i * step;
        return out;
    }

    private static int[] splitAroundCenter(int mid, int count) {
        int[] out = new int[count];
        int half = count / 2;
        for (int i = 0; i < half; i++) {
            out[i] = mid - half + i;
            out[half + i] = mid + 1 + i;
        }
        return out;
    }
}
