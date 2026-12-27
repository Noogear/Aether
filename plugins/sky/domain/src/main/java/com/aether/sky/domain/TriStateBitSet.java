package com.aether.sky.domain;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.contract.ZeroAlloc;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** Immutable two-bit permission vector with explicit parent denials and member-first resolution. */
@ThreadSafe
public final class TriStateBitSet {
    /** Inherit falls through to the next lower priority layer. */
    public enum Value {
        INHERIT, ALLOW, DENY;

        public Value next() {
            return switch (this) {
                case INHERIT -> ALLOW;
                case ALLOW -> DENY;
                case DENY -> INHERIT;
            };
        }
    }

    public static final int NO_PARENT = -1;
    public static final TriStateBitSet EMPTY = new TriStateBitSet(new long[0]);
    private final long[] words;

    private TriStateBitSet(long[] words) {
        this.words = words;
    }

    @HotPath
    @ZeroAlloc
    public Value value(int id) {
        if (id < 0) throw new IllegalArgumentException("Negative permission id: " + id);
        int word = id >>> 5;
        if (word >= words.length) return Value.INHERIT;
        return switch ((int) (words[word] >>> ((id & 31) << 1)) & 3) {
            case 0 -> Value.INHERIT;
            case 1 -> Value.ALLOW;
            default -> Value.DENY;
        };
    }

    public TriStateBitSet with(int id, Value value) {
        if (id < 0 || id > 65535) throw new IllegalArgumentException("Permission id outside registry");
        if (value(id) == value) return this;
        int index = id >>> 5;
        int shift = (id & 31) << 1;
        long[] next = Arrays.copyOf(words, Math.max(words.length, index + 1));
        next[index] = (next[index] & ~(3L << shift)) | ((long) value.ordinal() << shift);
        return canonical(next);
    }

    @HotPath
    @ZeroAlloc
    public static boolean allows(Value child, Value group) {
        return group != Value.DENY && (child == Value.ALLOW || child == Value.INHERIT && group == Value.ALLOW);
    }

    /** Selects the first explicit flag from server forced overrides down to server defaults. */
    @HotPath
    @ZeroAlloc
    public static Value resolve(
            int id, TriStateBitSet forced, TriStateBitSet member,
            TriStateBitSet template, TriStateBitSet defaults
    ) {
        Value value = forced.value(id);
        if (value != Value.INHERIT) return value;
        value = member.value(id);
        if (value != Value.INHERIT) return value;
        value = template.value(id);
        return value == Value.INHERIT ? defaults.value(id) : value;
    }

    /** Returns the original winning layer, including the default layer if every value is inherited. */
    @HotPath
    @ZeroAlloc
    public static TriStateBitSet source(
            int id, TriStateBitSet forced, TriStateBitSet member,
            TriStateBitSet template, TriStateBitSet defaults
    ) {
        if (forced.value(id) != Value.INHERIT) return forced;
        if (member.value(id) != Value.INHERIT) return member;
        if (template.value(id) != Value.INHERIT) return template;
        return defaults;
    }

    public int encodedSize() { return words.length * Long.BYTES; }

    public byte[] encode() {
        var buffer = ByteBuffer.allocate(encodedSize());
        writeTo(buffer);
        return buffer.array();
    }

    public void writeTo(ByteBuffer buffer) {
        for (long word : words) buffer.putLong(word);
    }

    public static TriStateBitSet decode(byte[] bytes) {
        return bytes.length == 0 ? EMPTY : decode(ByteBuffer.wrap(bytes), bytes.length);
    }

    public static TriStateBitSet decode(ByteBuffer buffer, int length) {
        if (length < 0 || length > 16384 || (length & 7) != 0 || length > buffer.remaining()) {
            throw new IllegalArgumentException("Invalid permission bits");
        }
        if (length == 0) return EMPTY;
        long[] data = new long[length / Long.BYTES];
        for (int i = 0; i < data.length; i++) {
            long word = buffer.getLong();
            validateWord(word);
            data[i] = word;
        }
        return canonical(data);
    }

    private static void validateWord(long word) {
        long bothBits = word & (word >>> 1) & 0x5555_5555_5555_5555L;
        if (bothBits != 0L) throw new IllegalArgumentException("Corrupt tri-state permission bit pattern");
    }

    private static TriStateBitSet canonical(long[] next) {
        int len = next.length;
        while (len > 0 && next[len - 1] == 0L) len--;
        if (len == 0) return EMPTY;
        return new TriStateBitSet(len == next.length ? next : Arrays.copyOf(next, len));
    }

    @Override
    public boolean equals(Object obj) {
        return this == obj || (obj instanceof TriStateBitSet other && Arrays.equals(words, other.words));
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(words);
    }
}
