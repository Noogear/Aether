package com.aether.sky.domain;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.UUID;

/** Reverse membership directory with lazy invalidation of superseded expiry entries. */
public final class CoopExpirations {
    /** A single time-limited collaboration on one island. */
    public record Grant(UUID island, UUID player, long expiresAt, boolean untilLogout) {}
    private final PriorityQueue<Grant> times = new PriorityQueue<>(Comparator.comparingLong(Grant::expiresAt));
    private final PriorityQueue<Grant> reminders = new PriorityQueue<>(times.comparator());
    private final Map<UUID, Map<UUID, Grant>> byPlayer = new HashMap<>();

    public synchronized void add(Grant grant) {
        var grants = byPlayer.computeIfAbsent(grant.player, ignored -> new HashMap<>());
        if (!grant.equals(grants.get(grant.island))) {
            grants.put(grant.island, grant);
            times.add(grant);
            reminders.add(grant);
        }
    }

    public synchronized void remove(UUID island, UUID player) {
        Map<UUID, Grant> grants = byPlayer.get(player);
        if (grants == null) return;
        grants.remove(island);
        if (grants.isEmpty()) byPlayer.remove(player);
    }

    public synchronized List<Grant> logout(UUID player) {
        var grants = byPlayer.get(player);
        if (grants == null) return List.of();
        return grants.values().stream().filter(Grant::untilLogout).toList();
    }

    public synchronized List<Grant> expiring(long now, long leadMillis) {
        List<Grant> result = new ArrayList<>();
        while (!reminders.isEmpty() && reminders.element().expiresAt <= now + leadMillis) {
            Grant grant = reminders.remove();
            var grants = byPlayer.get(grant.player);
            if (grant.expiresAt > now && grants != null && grants.get(grant.island) == grant) result.add(grant);
        }
        return result;
    }

    public synchronized List<Grant> due(long now) {
        List<Grant> expired = new ArrayList<>();
        while (!times.isEmpty() && times.element().expiresAt <= now) {
            Grant grant = times.remove();
            Map<UUID, Grant> grants = byPlayer.get(grant.player);
            if (grants != null && grants.get(grant.island) == grant) {
                remove(grant.island, grant.player);
                expired.add(grant);
            }
        }
        return expired;
    }
}
