package com.aether.sky.addon.warps;

import com.aether.sky.api.SkyProblem;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Locks only the small set of advertised and pending warps. Payment never runs in this monitor. */
final class WarpSponsors {
    private final Object2LongOpenHashMap<UUID> booked = new Object2LongOpenHashMap<>();
    private final Set<UUID> pending = new HashSet<>();

    synchronized void updated(UUID id, long until) {
        if (until > System.currentTimeMillis()) booked.put(id, until);
        else booked.removeLong(id);
    }

    synchronized void clear() {
        booked.clear();
        pending.clear();
    }

    synchronized List<UUID> advertised(long now) {
        expire(now);
        return booked.keySet().stream().sorted().toList();
    }

    private void expire(long now) {
        booked.object2LongEntrySet().removeIf(entry -> entry.getLongValue() <= now);
    }

    synchronized long earliestWaitSeconds(UUID id, int slots, long now) {
        expire(now);
        if (booked.containsKey(id)) return 0;
        int used = booked.size();
        for (UUID key : pending) if (!booked.containsKey(key)) used++;
        if (used < slots) return 0;
        int required = used - slots;
        if (booked.size() <= required) return -1;
        // A reload can reduce the slot limit below the number already sold.
        long[] expirations = booked.values().toLongArray();
        java.util.Arrays.sort(expirations);
        return 1 + (expirations[required] - now - 1) / 1000;
    }

    synchronized void reserve(UUID id, int slots, long now) {
        if (slots == 0) throw new SkyProblem("addons.promo-full");
        if (pending.contains(id)) throw new SkyProblem("addons.stale");
        long seconds = earliestWaitSeconds(id, slots, now);
        if (seconds < 0) throw new SkyProblem("addons.promo-full");
        if (seconds > 0) throw new SkyProblem("addons.warp-sponsor-wait", seconds);
        pending.add(id);
    }

    synchronized void release(UUID id) { pending.remove(id); }
}
