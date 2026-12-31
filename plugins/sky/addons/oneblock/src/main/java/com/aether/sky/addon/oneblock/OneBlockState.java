package com.aether.sky.addon.oneblock;

import com.aether.sky.addon.oneblock.OneBlockGame.Stat;
import it.unimi.dsi.fastutil.objects.Object2IntLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;

/** Stable qualified names on disk. Positive slots refer to the account, complemented slots to the run. */
final class OneBlockState {
    private static final int MAGIC = 0x4f423401;
    private static final int LIMIT = 4096;
    static final int FIRST_RUN = Stat.CYCLE.ordinal();

    static int code(Stat key) {
        int index = key.ordinal();
        return index < FIRST_RUN ? index : ~(index - FIRST_RUN);
    }

    static final class Layout {
        private final Object2IntLinkedOpenHashMap<String> slots = new Object2IntLinkedOpenHashMap<>();
        private byte[][] keys = new byte[0][];

        Layout(boolean temporary) {
            for (var stat : Stat.values()) {
                if ((stat.ordinal() >= FIRST_RUN) == temporary) register("base." + stat.name().toLowerCase(Locale.ROOT));
            }
            seal();
        }

        int size() { return keys.length; }

        int register(String id) {
            if (id.length() > 512) throw new IllegalArgumentException("状态标识过长 " + id);
            if (slots.size() >= LIMIT) throw new IllegalArgumentException("状态槽超过 " + LIMIT);
            int index = slots.size();
            if (slots.containsKey(id)) throw new IllegalArgumentException("重复状态 " + id);
            slots.put(id, index);
            return index;
        }

        void seal() {
            keys = new byte[slots.size()][];
            slots.forEach((key, slot) -> keys[slot] = key.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static final Layout PLAYER = new Layout(false);
    private static final Layout RUN = new Layout(true);
    private Layout layout;
    long[] values;
    private Object2LongMap<String> inactive = Object2LongMaps.emptyMap();

    OneBlockState(boolean temporary) {
        layout = temporary ? RUN : PLAYER;
        values = new long[layout.keys.length];
    }

    boolean bound(Layout next) { return layout == next; }

    void bind(Layout next) {
        if (layout == next) return;
        var previous = new Object2LongOpenHashMap<>(inactive);
        layout.slots.forEach((id, index) -> {
            if (values[index] != 0) previous.put(id, values[index]);
        });
        layout = next;
        values = new long[next.keys.length];
        next.slots.forEach((id, index) -> {
            values[index] = previous.removeLong(id);
        });
        inactive = Object2LongMaps.unmodifiable(previous);
    }

    // A market order can outlive its asset definition. Preserve its original account key across reloads.
    void settle(String asset, long amount) {
        if (amount <= 0) throw new IllegalArgumentException("Invalid OneBlock settlement");
        String key = "asset." + asset;
        if (layout.slots.containsKey(key)) {
            int slot = layout.slots.getInt(key);
            values[slot] = Math.addExact(values[slot], amount);
        } else {
            var saved = new Object2LongOpenHashMap<>(inactive);
            saved.put(key, Math.addExact(saved.getLong(key), amount));
            inactive = Object2LongMaps.unmodifiable(saved);
        }
    }

    void copy(OneBlockState source) {
        if (layout != source.layout) {
            layout = source.layout;
            values = new long[source.values.length];
        }
        System.arraycopy(source.values, 0, values, 0, values.length);
        inactive = source.inactive;
    }

    void clear() {
        Arrays.fill(values, 0);
        inactive = Object2LongMaps.emptyMap();
    }

    byte[] encode() {
        var out = new ByteArrayOutputStream(256);
        int count = inactive.size();
        for (long value : values) if (value != 0) count++;
        if (count > LIMIT) throw new IllegalStateException("OneBlock slot limit");
        out.writeBytes(ByteBuffer.allocate(4).putInt(MAGIC).array());
        write(out, count);
        for (int i = 0; i < values.length; i++) if (values[i] != 0) entry(out, layout.keys[i], values[i]);
        inactive.forEach((id, value) -> entry(out, id.getBytes(StandardCharsets.UTF_8), value));
        return out.toByteArray();
    }

    void decode(byte[] data) {
        var in = ByteBuffer.wrap(data);
        if (in.remaining() < 5 || in.getInt() != MAGIC) throw new IllegalStateException("Unknown OneBlock state format");
        long count = read(in);
        if (count > LIMIT) throw new IllegalStateException("Too many OneBlock keys");
        long[] restored = new long[layout.keys.length];
        var tail = new Object2LongOpenHashMap<String>();
        var seen = new HashSet<String>();
        for (int i = 0; i < count; i++) {
            String id = key(in);
            long value = read(in);
            if (value == 0 || !seen.add(id)) throw new IllegalStateException("Invalid OneBlock value for " + id);
            if (layout.slots.containsKey(id)) restored[layout.slots.getInt(id)] = value;
            else tail.put(id, value);
        }
        if (in.hasRemaining()) throw new IllegalStateException("Trailing OneBlock state");
        values = restored;
        inactive = Object2LongMaps.unmodifiable(tail);
    }

    private static String key(ByteBuffer in) {
        long n = read(in);
        if (n == 0 || n > 512 || n > in.remaining()) throw new IllegalStateException("Invalid OneBlock key length");
        byte[] bytes = new byte[(int) n];
        in.get(bytes);
        for (byte c : bytes) if (c < 33 || c > 126) throw new IllegalStateException("Invalid OneBlock key");
        return new String(bytes, StandardCharsets.US_ASCII);
    }

    private static void entry(ByteArrayOutputStream out, byte[] key, long value) {
        write(out, key.length);
        out.writeBytes(key);
        write(out, value);
    }

    private static void write(ByteArrayOutputStream out, long value) {
        if (value < 0) throw new IllegalStateException("Negative OneBlock slot");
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
            if (b < 128) return value;
        }
        throw new IllegalStateException("Truncated or overflowing OneBlock state");
    }
}
