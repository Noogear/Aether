package com.aether.sky.app.permission;

import com.aether.sky.domain.TriStateBitSet;
import com.aether.sky.domain.TriStateBitSet.Value;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;

/** Stages only local permission changes against the island revision seen on the first edit. */
public final class PermissionDraft {
    private final Int2ObjectOpenHashMap<Value> changes = new Int2ObjectOpenHashMap<>();
    private long version;

    public void cycle(TriStateBitSet original, int id, long revision) {
        if (stale(revision)) throw new IllegalStateException("Stale permission draft");
        version = revision;
        Value prior = original.value(id);
        Value next = switch (changes.getOrDefault(id, prior)) {
            case INHERIT -> Value.ALLOW;
            case ALLOW -> Value.DENY;
            case DENY -> Value.INHERIT;
        };
        if (prior == next) changes.remove(id);
        else changes.put(id, next);
    }

    public boolean stale(long revision) { return !changes.isEmpty() && version != revision; }
    public boolean changed(int id) { return changes.containsKey(id); }
    public int size() { return changes.size(); }
    public void clear() { changes.clear(); }

    public TriStateBitSet preview(TriStateBitSet original) {
        var bits = original;
        for (var change : changes.int2ObjectEntrySet()) bits = bits.with(change.getIntKey(), change.getValue());
        return bits;
    }
}
