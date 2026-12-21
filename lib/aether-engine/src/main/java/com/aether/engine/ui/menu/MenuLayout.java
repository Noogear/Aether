package com.aether.engine.ui.menu;

import it.unimi.dsi.fastutil.chars.Char2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;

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

    public static MenuLayout standardPaged(int rows) {
        if (rows < 3 || rows > MAX_ROWS) {
            throw new IllegalArgumentException("Standard paged layout requires 3..6 rows: " + rows);
        }
        String[] lines = new String[rows];
        lines[0] = "#########";
        for (int r = 1; r < rows - 1; r++) lines[r] = "#.......#";
        lines[rows - 1] = "#<#B#X#>#";
        return of(MenuKind.chestRows(rows), lines);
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
        return (raw == null || raw.length == 0) ? -1 : raw[0];
    }

    public int countOf(char symbol) {
        int[] raw = slotsBySymbol.get(symbol);
        return raw == null ? 0 : raw.length;
    }

    /** Returns every distinct symbol present in this layout. */
    public char[] symbols() {
        return slotsBySymbol.keySet().toCharArray();
    }

    int @org.jspecify.annotations.Nullable [] rawSlotsOf(char symbol) { return slotsBySymbol.get(symbol); }
}
