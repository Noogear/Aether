package com.aether.sky.domain;

import com.aether.core.contract.ThreadContracts.ThreadSafe;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.UUID;

/** Reverse membership directory with monotonic generations and periodic heap compaction. */
@ThreadSafe
public final class CoopExpirations {
    /** A single time-limited collaboration on one island. */
    public record Grant(UUID island, UUID player, long expiresAt, boolean untilLogout, long grantedAt) {
        public Grant {
            Objects.requireNonNull(island, "island");
            Objects.requireNonNull(player, "player");
        }
    }

    private static final class Entry {
        final Grant grant;
        final long generation;
        boolean reminded;

        Entry(Grant grant, long generation) {
            this.grant = grant;
            this.generation = generation;
        }
    }

    private final PriorityQueue<Entry> times = new PriorityQueue<>(Comparator.comparingLong(e -> e.grant.expiresAt()));
    private final PriorityQueue<Entry> reminders = new PriorityQueue<>(times.comparator());
    private final Map<UUID, Map<UUID, Entry>> byPlayer = new HashMap<>();
    private long nextGeneration;
    private int activeCount;

    public synchronized void add(Grant grant) {
        Objects.requireNonNull(grant, "grant");
        var grants = byPlayer.computeIfAbsent(grant.player(), ignored -> new HashMap<>());
        Entry existing = grants.get(grant.island());
        if (existing != null && existing.grant.equals(grant)) return;
        Entry entry = new Entry(grant, ++nextGeneration);
        if (existing == null) activeCount++;
        grants.put(grant.island(), entry);
        if (grant.expiresAt() != Long.MAX_VALUE) {
            times.add(entry);
            reminders.add(entry);
        }
        maybeCompact();
    }

    public synchronized void remove(UUID island, UUID player) {
        Map<UUID, Entry> grants = byPlayer.get(player);
        if (grants == null || grants.remove(island) == null) return;
        activeCount--;
        if (grants.isEmpty()) byPlayer.remove(player);
        maybeCompact();
    }

    public synchronized List<Grant> logout(UUID player) {
        var grants = byPlayer.get(player);
        if (grants == null) return List.of();
        List<Grant> result = new ArrayList<>();
        for (Entry entry : grants.values()) {
            if (entry.grant.untilLogout()) result.add(entry.grant);
        }
        return result;
    }

    public synchronized List<Grant> expiring(long now, long leadMillis) {
        List<Grant> result = new ArrayList<>();
        while (!reminders.isEmpty() && reminders.element().grant.expiresAt() - now <= leadMillis) {
            Entry entry = reminders.remove();
            entry.reminded = true;
            if (isCurrent(entry) && entry.grant.expiresAt() > now) result.add(entry.grant);
        }
        return result;
    }

    public synchronized List<Grant> due(long now) {
        List<Grant> expired = new ArrayList<>();
        while (!times.isEmpty() && times.element().grant.expiresAt() <= now) {
            Entry entry = times.remove();
            if (isCurrent(entry)) {
                remove(entry.grant.island(), entry.grant.player());
                expired.add(entry.grant);
            }
        }
        return expired;
    }

    private boolean isCurrent(Entry entry) {
        Map<UUID, Entry> grants = byPlayer.get(entry.grant.player());
        if (grants == null) return false;
        Entry current = grants.get(entry.grant.island());
        return current != null && current.generation == entry.generation;
    }

    private void maybeCompact() {
        int threshold = activeCount * 2 + 64;
        if (times.size() <= threshold && reminders.size() <= threshold) return;
        times.clear();
        reminders.clear();
        for (Map<UUID, Entry> grants : byPlayer.values()) {
            for (Entry entry : grants.values()) {
                if (entry.grant.expiresAt() == Long.MAX_VALUE) continue;
                times.add(entry);
                if (!entry.reminded) reminders.add(entry);
            }
        }
    }
}
