package com.aether.gameplay.cooldown;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.registry.AetherRegistry;
import com.aether.core.registry.AssetKey;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.github.benmanes.caffeine.cache.RemovalCause;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/** Host-owned cross-session deadlines. Bind named keys once during component assembly. */
@ThreadSafe
public final class CooldownStore implements AutoCloseable {
    public static final int DEFAULT_MAX_OWNERS = 16_384;
    private static final long LEASE = TimeUnit.MINUTES.toNanos(1);
    static final long MAX_SPAN = Long.MAX_VALUE / 4;

    private final AetherRegistry<Cooldown> timers = AetherRegistry.create("cooldown");
    private final AetherRegistry<Charges> charges = AetherRegistry.create("charges");
    private final Cache<UUID, Deadlines> owners;
    private final Semaphore capacity;
    private final LongSupplier clock;
    private final AtomicLong maintenanceTime;
    private int nextSlot;

    public CooldownStore(int maxOwners) {
        this(maxOwners, System::nanoTime);
    }

    CooldownStore(int maxOwners, LongSupplier clock) {
        if (maxOwners < 1) throw new IllegalArgumentException("maxOwners must be positive");
        this.clock = clock;
        maintenanceTime = new AtomicLong(now());
        capacity = new Semaphore(maxOwners);
        // Reserve before insertion. A size eviction must never turn an active cooldown into a hit.
        owners = Caffeine.newBuilder().ticker(maintenanceTime::get).executor(Runnable::run)
                .expireAfter(new Retention())
                .removalListener((UUID id, Deadlines value, RemovalCause cause) -> capacity.release())
                .build();
    }

    public synchronized Cooldown timer(String id) {
        var key = AssetKey.parse(id);
        var found = timers.find(key);
        if (found != null) return found;
        var timer = new Cooldown(this, nextSlot++);
        timers.register(key, timer);
        return timer;
    }

    /** Rebinding the same name preserves the ledger. Policy changes require explicit migration. */
    public synchronized Charges charges(String id, int capacity, Duration interval) {
        var key = AssetKey.parse(id);
        var plan = new Charges.Plan(capacity, interval);
        var found = charges.find(key);
        if (found != null) {
            found.requirePlan(plan);
            return found;
        }
        var counter = new Charges(this, nextSlot++, plan);
        charges.register(key, counter);
        return counter;
    }

    long now() { return clock.getAsLong(); }

    @Nullable Deadlines find(UUID owner) {
        return owners.policy().getIfPresentQuietly(owner);
    }

    long remaining(UUID owner, int slot) {
        var row = find(owner);
        return row == null ? 0L : row.remaining(slot, clock);
    }

    // Caffeine reclaims storage on writes. Reads and CAS always check the exact live deadline.
    private void advanceMaintenance() {
        maintenanceTime.accumulateAndGet(now(), (last, next) -> next - last > 0 ? next : last);
    }

    // Only admission, page growth and extending the time covered by Caffeine require a remap.
    @Nullable Deadlines reserve(UUID owner, int slot, long span) {
        advanceMaintenance();
        if (capacity.availablePermits() == 0) owners.cleanUp();
        return owners.asMap().compute(owner, (_, state) -> {
            long now = now();
            if (state == null) {
                if (!capacity.tryAcquire()) return null;
                state = new Deadlines(now);
            }
            state.reserve(slot, now, span + LEASE);
            return state;
        });
    }

    void migrate(int slot, Charges.Plan previous, Charges.Plan next) {
        advanceMaintenance();
        owners.asMap().forEach((id, row) -> {
            if (row.remaining(slot, clock) == 0) return;
            owners.asMap().computeIfPresent(id, (_, current) -> {
                var page = current.page(slot);
                if (page == null) return current;
                long now = now();
                long debt = page.get(Deadlines.index(slot)) - now;
                if (debt > 0) {
                    long updated = previous.convert(debt, next);
                    current.reserve(slot, now, updated + LEASE);
                    page.set(Deadlines.index(slot), now + updated);
                }
                return current;
            });
        });
    }

    @Override public void close() {
        owners.invalidateAll();
    }

    private static final class Retention implements Expiry<UUID, Deadlines> {
        @Override public long expireAfterCreate(UUID id, Deadlines state, long now) {
            return state.until - now;
        }

        @Override public long expireAfterUpdate(UUID id, Deadlines state, long now, long current) {
            return state.until - now;
        }

        @Override public long expireAfterRead(UUID id, Deadlines state, long now, long current) {
            return current;
        }
    }
}
