package com.aether.sky.domain;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.contract.ZeroAlloc;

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
            TriStateBitSet role, TriStateBitSet template, TriStateBitSet defaults
    ) {
        return source(id, forced, member, role, template, defaults).value(id);
    }

    /** Returns the original winning layer, including the default layer if every value is inherited. */
    @HotPath
    @ZeroAlloc
    public static TriStateBitSet source(
            int id, TriStateBitSet forced, TriStateBitSet member,
            TriStateBitSet role, TriStateBitSet template, TriStateBitSet defaults
    ) {
        if (forced.value(id) != Value.INHERIT) return forced;
        if (member.value(id) != Value.INHERIT) return member;
        if (role.value(id) != Value.INHERIT) return role;
        if (template.value(id) != Value.INHERIT) return template;
        return defaults;
    }

    public byte[] encode() {
        byte[] out = new byte[words.length * Long.BYTES];
        for (int i = 0; i < words.length; i++) {
            long w = words[i];
            int base = i << 3;
            out[base] = (byte) (w >>> 56);
            out[base + 1] = (byte) (w >>> 48);
            out[base + 2] = (byte) (w >>> 40);
            out[base + 3] = (byte) (w >>> 32);
            out[base + 4] = (byte) (w >>> 24);
            out[base + 5] = (byte) (w >>> 16);
            out[base + 6] = (byte) (w >>> 8);
            out[base + 7] = (byte) w;
        }
        return out;
    }

    public static TriStateBitSet decode(byte[] bytes) {
        if ((bytes.length & 7) != 0 || bytes.length > 16384) throw new IllegalArgumentException("Invalid permission bits");
        if (bytes.length == 0) return EMPTY;
        long[] data = new long[bytes.length >>> 3];
        for (int i = 0; i < data.length; i++) {
            int base = i << 3;
            long w = ((long) (bytes[base] & 0xFF) << 56)
                    | ((long) (bytes[base + 1] & 0xFF) << 48)
                    | ((long) (bytes[base + 2] & 0xFF) << 40)
                    | ((long) (bytes[base + 3] & 0xFF) << 32)
                    | ((long) (bytes[base + 4] & 0xFF) << 24)
                    | ((long) (bytes[base + 5] & 0xFF) << 16)
                    | ((long) (bytes[base + 6] & 0xFF) << 8)
                    | (bytes[base + 7] & 0xFF);
            validateWord(w);
            data[i] = w;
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
