package com.aether.core.io;

import it.unimi.dsi.fastutil.objects.Object2IntLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;

/** Single-owner nonnegative counters with dense runtime indices and sparse, named persistence. */
public final class NamedLongState {
    private static final int LIMIT = 4096;

    /** Register printable ASCII keys before sealing and sharing this layout across states. */
    public static final class Layout {
        private final Object2IntLinkedOpenHashMap<String> slots = new Object2IntLinkedOpenHashMap<>();
        private byte[][] keys = new byte[0][];
        private boolean sealed;

        public int size() { return slots.size(); }

        public int register(String id) {
            if (sealed) throw new IllegalStateException("Layout is sealed");
            validateKey(id);
            if (slots.size() >= LIMIT) throw new IllegalArgumentException("Too many counter slots");
            int index = slots.size();
            if (slots.containsKey(id)) throw new IllegalArgumentException("Duplicate counter " + id);
            slots.put(id, index);
            return index;
        }

        public Layout seal() {
            if (!sealed) {
                keys = new byte[slots.size()][];
                slots.forEach((key, slot) -> keys[slot] = key.getBytes(StandardCharsets.US_ASCII));
                sealed = true;
            }
            return this;
        }

        private long[] allocate() {
            if (!sealed) throw new IllegalStateException("Layout is not sealed");
            return new long[size()];
        }
    }

    private static void validateKey(String key) {
        if (key.isEmpty() || key.length() > 512 || !key.chars().allMatch(c -> c >= 33 && c <= 126)) {
            throw new IllegalArgumentException("Invalid counter key " + key);
        }
    }

    private final int magic;
    private Layout layout;
    private long[] values;
    private Object2LongMap<String> inactive = Object2LongMaps.emptyMap();

    public NamedLongState(int magic, Layout layout) {
        this.magic = magic;
        this.layout = layout;
        values = layout.allocate();
    }

    public long get(int slot) { return values[slot]; }

    public void set(int slot, long value) {
        if (value < 0) throw new IllegalArgumentException("Negative counter");
        values[slot] = value;
    }

    public boolean bound(Layout next) { return layout == next; }

    public void bind(Layout next) {
        if (layout == next) return;
        long[] restored = next.allocate();
        var previous = new Object2LongOpenHashMap<>(inactive);
        layout.slots.forEach((id, index) -> {
            if (values[index] != 0) previous.put(id, values[index]);
        });
        next.slots.forEach((id, index) -> restored[index] = previous.removeLong(id));
        layout = next;
        values = restored;
        inactive = Object2LongMaps.unmodifiable(previous);
    }

    /** Credits a stable key even if the current layout no longer declares it. */
    public void credit(String key, long amount) {
        if (amount <= 0) throw new IllegalArgumentException("Credit must be positive");
        if (layout.slots.containsKey(key)) {
            int slot = layout.slots.getInt(key);
            values[slot] = Math.addExact(values[slot], amount);
        } else {
            validateKey(key);
            var saved = new Object2LongOpenHashMap<>(inactive);
            saved.put(key, Math.addExact(saved.getLong(key), amount));
            inactive = Object2LongMaps.unmodifiable(saved);
        }
    }

    public void copy(NamedLongState source) {
        if (magic != source.magic) throw new IllegalArgumentException("Mismatched state format");
        if (layout != source.layout) {
            layout = source.layout;
            values = new long[source.values.length];
        }
        System.arraycopy(source.values, 0, values, 0, values.length);
        inactive = source.inactive;
    }

    public void clear() {
        Arrays.fill(values, 0);
        inactive = Object2LongMaps.emptyMap();
    }

    /** Immutable point-in-time copy of counter values for off-lock binary encoding. */
    public static final class Snapshot {
        private final int magic;
        private final Layout layout;
        private final long[] values;
        private final Object2LongMap<String> inactive;

        private Snapshot(int magic, Layout layout, long[] values, Object2LongMap<String> inactive) {
            this.magic = magic;
            this.layout = layout;
            this.values = values;
            this.inactive = inactive;
        }

        /** Encodes this immutable snapshot into the canonical binary counter format. */
        public byte[] encode() {
            return encodeState(magic, layout, values, inactive);
        }
    }

    /** Captures a lightweight immutable snapshot (single {@code long[]} copy) for off-lock encoding. */
    public Snapshot snapshot() {
        return new Snapshot(magic, layout, values.clone(), inactive);
    }

    public byte[] encode() {
        return encodeState(magic, layout, values, inactive);
    }

    private static byte[] encodeState(int magic, Layout layout, long[] values, Object2LongMap<String> inactive) {
        var out = new ByteArrayOutputStream(256);
        int count = inactive.size();
        for (long value : values) if (value != 0) count++;
        if (count > LIMIT) throw new IllegalStateException("counter slot limit");
        out.write((magic >>> 24) & 0xFF);
        out.write((magic >>> 16) & 0xFF);
        out.write((magic >>> 8) & 0xFF);
        out.write(magic & 0xFF);
        write(out, count);
        for (int i = 0; i < values.length; i++) if (values[i] != 0) entry(out, layout.keys[i], values[i]);
        inactive.forEach((id, value) -> entry(out, id.getBytes(StandardCharsets.US_ASCII), value));
        return out.toByteArray();
    }

    public void decode(byte[] data) {
        var in = ByteBuffer.wrap(data);
        if (in.remaining() < 5 || in.getInt() != magic) throw new IllegalStateException("Unknown counter state format");
        long count = read(in);
        if (count > LIMIT) throw new IllegalStateException("Too many counter keys");
        long[] restored = new long[layout.keys.length];
        var tail = new Object2LongOpenHashMap<String>();
        var seen = new HashSet<String>();
        for (int i = 0; i < count; i++) {
            String id = key(in);
            long value = read(in);
            if (value == 0 || !seen.add(id)) throw new IllegalStateException("Invalid counter value for " + id);
            if (layout.slots.containsKey(id)) restored[layout.slots.getInt(id)] = value;
            else tail.put(id, value);
        }
        if (in.hasRemaining()) throw new IllegalStateException("Trailing counter state");
        values = restored;
        inactive = Object2LongMaps.unmodifiable(tail);
    }

    private static String key(ByteBuffer in) {
        long n = read(in);
        if (n == 0 || n > 512 || n > in.remaining()) throw new IllegalStateException("Invalid counter key length");
        byte[] bytes = new byte[(int) n];
        in.get(bytes);
        for (byte c : bytes) if (c < 33 || c > 126) throw new IllegalStateException("Invalid counter key");
        return new String(bytes, StandardCharsets.US_ASCII);
    }

    private static void entry(ByteArrayOutputStream out, byte[] key, long value) {
        write(out, key.length);
        out.writeBytes(key);
        write(out, value);
    }

    private static void write(ByteArrayOutputStream out, long value) {
        while (value >= 128) {
            out.write((int) value | 128);
            value >>>= 7;
        }
        out.write((int) value);
    }

    private static long read(ByteBuffer in) {
        long value = 0;
        for (int shift = 0; shift < 63 && in.hasRemaining(); shift += 7) {
            int b = in.get() & 255;
            value |= (long) (b & 127) << shift;
            if (b < 128) {
                if (shift > 0 && b == 0) throw new IllegalStateException("Overlong counter encoding");
                return value;
            }
        }
        throw new IllegalStateException("Truncated or overflowing counter state");
    }
}
