package com.aether.sky.domain;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** Immutable two-bit permission vector with explicit parent denials and member-first resolution. */
public final class TriStateBitSet {
    /** Inherit falls through to the next lower priority layer. */
    public enum Value { INHERIT, ALLOW, DENY }

    public static final TriStateBitSet EMPTY = new TriStateBitSet(new long[0]);
    private final long[] words;

    private TriStateBitSet(long[] words) {
        this.words = words;
    }

    public Value value(int id) {
        if (id < 0 || id / 32 >= words.length) return Value.INHERIT;
        return switch ((int) (words[id / 32] >>> (id * 2)) & 3) {
            case 0 -> Value.INHERIT;
            case 1 -> Value.ALLOW;
            default -> Value.DENY;
        };
    }

    public TriStateBitSet with(int id, Value value) {
        if (id < 0 || id > 65535) throw new IllegalArgumentException("Permission id outside registry");
        if (value(id) == value) return this;
        int index = id / 32;
        long[] next = Arrays.copyOf(words, Math.max(words.length, index + 1));
        next[index] = (next[index] & ~(3L << (id * 2))) | ((long) value.ordinal() << (id * 2));
        return new TriStateBitSet(next);
    }

    public static boolean allows(int id, int parent, TriStateBitSet member, TriStateBitSet role, TriStateBitSet template) {
        Value group = resolve(parent, member, role, template);
        if (group == Value.DENY) return false;
        Value child = resolve(id, member, role, template);
        return allows(child, group);
    }

    public static boolean allows(Value child, Value group) {
        return group != Value.DENY && (child == Value.ALLOW || child == Value.INHERIT && group == Value.ALLOW);
    }

    /** Selects the first explicit flag, from personal overrides through the role and linked template. */
    public static Value resolve(int id, TriStateBitSet member, TriStateBitSet role, TriStateBitSet template) {
        Value value = member.value(id);
        if (value == Value.INHERIT) value = role.value(id);
        return value == Value.INHERIT ? template.value(id) : value;
    }

    public byte[] encode() {
        ByteBuffer buffer = ByteBuffer.allocate(words.length * Long.BYTES);
        buffer.asLongBuffer().put(words);
        return buffer.array();
    }

    public static TriStateBitSet decode(byte[] bytes) {
        if (bytes.length % 8 != 0 || bytes.length > 16384) throw new IllegalArgumentException("Invalid permission bits");
        long[] data = new long[bytes.length / 8];
        ByteBuffer.wrap(bytes).asLongBuffer().get(data);
        return new TriStateBitSet(data);
    }
}
