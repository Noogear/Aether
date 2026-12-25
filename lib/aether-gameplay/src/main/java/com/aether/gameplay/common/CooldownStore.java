package com.aether.gameplay.common;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * Thread-safe, monotonic-clock cooldown and multi-charge token-bucket store backed by a bounded
 * Caffeine cache with dynamic {@link Expiry} ({@code PERF-08}). Never evicts an owner before their
 * longest active cooldown/recharge finishes (preventing long-cooldown relog bypasses) while quickly
 * reclaiming idle owners.
 */
@ThreadSafe
public final class CooldownStore {

    public static final int DEFAULT_MAX_OWNERS = 16_384;
    private static final long MIN_IDLE_EVICT_NANOS = TimeUnit.MINUTES.toNanos(10);

    /** Result of a multi-charge token consumption attempt. */
    public record ChargeResult(boolean acquired, int remainingCharges, long nextRechargeMillis) {}

    private record ChargeBucket(int charges, long lastRefillNanos) {}

    private static final long INITIAL_SAFE_RETAIN_NANOS = MIN_IDLE_EVICT_NANOS - TimeUnit.MINUTES.toNanos(1);

    private static final class OwnerBuckets {
        final ConcurrentHashMap<String, AtomicLong> cooldowns = new ConcurrentHashMap<>(4);
        final ConcurrentHashMap<String, ChargeBucket> charges = new ConcurrentHashMap<>(4);
        final AtomicLong retainUntilNanos;
        volatile boolean evicted;

        OwnerBuckets(long now) {
            this.retainUntilNanos = new AtomicLong(now + INITIAL_SAFE_RETAIN_NANOS);
        }

        void extendRetention(long targetNanos) {
            retainUntilNanos.accumulateAndGet(targetNanos, (cur, next) -> (next - cur) > 0L ? next : cur);
        }

        void pruneExpiredIfLarge(long now) {
            if (cooldowns.size() > 16) {
                cooldowns.entrySet().removeIf(e -> (e.getValue().get() - now) <= 0L);
            }
        }
    }

    private final Cache<UUID, OwnerBuckets> owners;
    private final LongSupplier nanoClock;

    public CooldownStore(int maxOwners) {
        this(maxOwners, System::nanoTime);
    }

    CooldownStore(int maxOwners, LongSupplier nanoClock) {
        if (maxOwners < 16) {
            throw new IllegalArgumentException("maxOwners must be >= 16: " + maxOwners);
        }
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
        this.owners = Caffeine.newBuilder()
                .maximumSize(maxOwners)
                .ticker(this.nanoClock::getAsLong)
                .expireAfter(new DynamicOwnerExpiry())
                .removalListener((UUID k, OwnerBuckets v, com.github.benmanes.caffeine.cache.RemovalCause c) ->
                        v.evicted = true)
                .build();
    }

    /**
     * Atomically acquires {@code key} for {@code owner} if not currently on cooldown.
     * Fast-rejects already cooling-down keys without locking or allocating.
     */
    @HotPath
    public boolean tryAcquire(UUID owner, String key, Duration cooldown) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(key, "key");
        long durationNanos = safeNanos(Objects.requireNonNull(cooldown, "cooldown"));
        if (durationNanos == 0L) return true;
        long now = nanoClock.getAsLong();
        long target = now + durationNanos;
        OwnerBuckets existing = owners.policy().getIfPresentQuietly(owner);
        if (existing != null && !existing.evicted) {
            AtomicLong slot = existing.cooldowns.get(key);
            if (slot != null) {
                long cur = slot.get();
                if ((cur - now) > 0L) return false;
                if ((existing.retainUntilNanos.get() - target) >= 0L
                        && !existing.evicted
                        && slot.compareAndSet(cur, target)
                        && isStillLive(existing, owner)) {
                    return true;
                }
            }
        }
        return tryAcquireSlow(owner, key, now, target);
    }

    private boolean isStillLive(OwnerBuckets existing, UUID owner) {
        return !existing.evicted && owners.policy().getIfPresentQuietly(owner) == existing;
    }

    private boolean tryAcquireSlow(UUID owner, String key, long now, long target) {
        AtomicBoolean acquired = new AtomicBoolean(false);
        owners.asMap().compute(owner, (ignoredOwner, curBucket) -> {
            OwnerBuckets bucket = curBucket != null ? curBucket : new OwnerBuckets(now);
            AtomicLong active = bucket.cooldowns.get(key);
            if (active != null && (active.get() - now) > 0L) return bucket;
            acquired.set(true);
            if (active != null) active.set(target);
            else bucket.cooldowns.put(key, new AtomicLong(target));
            bucket.extendRetention(target);
            bucket.pruneExpiredIfLarge(now);
            return bucket;
        });
        return acquired.get();
    }

    /** Unconditionally applies (or extends) a cooldown for {@code (owner, key)}. */
    public void setCooldown(UUID owner, String key, Duration cooldown) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(key, "key");
        long durationNanos = safeNanos(Objects.requireNonNull(cooldown, "cooldown"));
        if (durationNanos == 0L) {
            reset(owner, key);
            return;
        }
        long now = nanoClock.getAsLong();
        long target = now + durationNanos;
        owners.asMap().compute(owner, (ignoredOwner, curBucket) -> {
            OwnerBuckets bucket = curBucket != null ? curBucket : new OwnerBuckets(now);
            AtomicLong active = bucket.cooldowns.get(key);
            if (active != null) active.set(target);
            else bucket.cooldowns.put(key, new AtomicLong(target));
            bucket.extendRetention(target);
            bucket.pruneExpiredIfLarge(now);
            return bucket;
        });
    }

    /** Returns remaining cooldown duration in nanoseconds ({@code 0L} when ready). */
    @HotPath
    public long remainingNanos(UUID owner, String key) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(key, "key");
        // Rendering a countdown must not refresh idle retention or enqueue cache maintenance.
        OwnerBuckets bucket = owners.policy().getIfPresentQuietly(owner);
        if (bucket == null) return 0L;
        AtomicLong expiry = bucket.cooldowns.get(key);
        return expiry == null ? 0L : Math.max(0L, expiry.get() - nanoClock.getAsLong());
    }

    /** Returns remaining cooldown duration in whole milliseconds rounded up ({@code 0L} when ready). */
    @HotPath
    public long remainingMillis(UUID owner, String key) {
        return nanosToMillisCeil(remainingNanos(owner, key));
    }

    /**
     * Atomically consumes one charge from a recharging token bucket (preserving fractional recharge progress).
     * Fast-rejects empty buckets without locking when no recharge is due yet.
     */
    @HotPath
    public ChargeResult tryConsumeCharge(UUID owner, String key, int maxCharges, Duration rechargePeriod) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(key, "key");
        long periodNanos = validateChargeArgs(maxCharges, rechargePeriod);
        long now = nanoClock.getAsLong();
        OwnerBuckets existing = owners.policy().getIfPresentQuietly(owner);
        if (existing != null) {
            ChargeBucket cur = existing.charges.get(key);
            if (cur != null && cur.charges <= 0 && (now - cur.lastRefillNanos) < periodNanos) {
                return new ChargeResult(false, 0, nanosToMillisCeil(periodNanos - Math.max(0L, now - cur.lastRefillNanos)));
            }
        }
        AtomicReference<ChargeResult> resultRef = new AtomicReference<>();
        owners.asMap().compute(owner, (ignoredOwner, curBucket) -> {
            OwnerBuckets bucket = curBucket != null ? curBucket : new OwnerBuckets(now);
            bucket.charges.compute(key, (ignored, current) -> computeChargeStep(current, maxCharges, periodNanos, now, resultRef));
            ChargeResult res = Objects.requireNonNull(resultRef.get(), "chargeResult");
            if (res.acquired()) {
                long fullRechargeNanos = safeMul(maxCharges - res.remainingCharges(), periodNanos);
                bucket.extendRetention(now + fullRechargeNanos);
            }
            return bucket;
        });
        return Objects.requireNonNull(resultRef.get(), "chargeResult");
    }

    /** Computes current available charges without consuming a token or allocating on hit or miss. */
    @HotPath
    public int availableCharges(UUID owner, String key, int maxCharges, Duration rechargePeriod) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(key, "key");
        long periodNanos = validateChargeArgs(maxCharges, rechargePeriod);
        OwnerBuckets bucket = owners.policy().getIfPresentQuietly(owner);
        if (bucket == null) return maxCharges;
        ChargeBucket current = bucket.charges.get(key);
        if (current == null) return maxCharges;
        int clamped = Math.min(current.charges, maxCharges);
        if (clamped >= maxCharges) return maxCharges;
        long elapsed = Math.max(0L, nanoClock.getAsLong() - current.lastRefillNanos);
        long gained = elapsed / periodNanos;
        return gained <= 0L ? clamped : (int) Math.min(maxCharges, clamped + gained);
    }

    public void reset(UUID owner, String key) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(key, "key");
        OwnerBuckets bucket = owners.policy().getIfPresentQuietly(owner);
        if (bucket != null) {
            bucket.cooldowns.remove(key);
            bucket.charges.remove(key);
        }
    }

    public void clearOwner(UUID owner) {
        UUID key = Objects.requireNonNull(owner, "owner");
        OwnerBuckets bucket = owners.policy().getIfPresentQuietly(key);
        if (bucket != null) bucket.evicted = true;
        owners.invalidate(key);
    }

    public void clearAll() {
        for (OwnerBuckets bucket : owners.asMap().values()) bucket.evicted = true;
        owners.invalidateAll();
    }

    private static ChargeBucket computeChargeStep(
            @Nullable ChargeBucket current,
            int maxCharges,
            long periodNanos,
            long now,
            AtomicReference<ChargeResult> resultRef
    ) {
        ChargeBucket refilled = refill(current, maxCharges, periodNanos, now);
        if (refilled.charges <= 0) {
            long nextMs = nanosToMillisCeil(Math.max(0L, periodNanos - Math.max(0L, now - refilled.lastRefillNanos)));
            resultRef.set(new ChargeResult(false, 0, nextMs));
            return refilled;
        }
        int remaining = refilled.charges - 1;
        long anchor = (refilled.charges == maxCharges) ? now : refilled.lastRefillNanos;
        long nextMs = nanosToMillisCeil(Math.max(0L, periodNanos - Math.max(0L, now - anchor)));
        resultRef.set(new ChargeResult(true, remaining, nextMs));
        return new ChargeBucket(remaining, anchor);
    }

    private static ChargeBucket refill(
            @Nullable ChargeBucket current,
            int maxCharges,
            long periodNanos,
            long now
    ) {
        if (current == null) {
            return new ChargeBucket(maxCharges, now);
        }
        int clamped = Math.min(current.charges, maxCharges);
        if (clamped >= maxCharges) {
            return new ChargeBucket(maxCharges, now);
        }
        long elapsed = Math.max(0L, now - current.lastRefillNanos);
        long gained = elapsed / periodNanos;
        if (gained <= 0L) {
            return clamped == current.charges ? current : new ChargeBucket(clamped, current.lastRefillNanos);
        }
        int updated = (int) Math.min(maxCharges, clamped + gained);
        long anchor = updated >= maxCharges ? now : current.lastRefillNanos + gained * periodNanos;
        return new ChargeBucket(updated, anchor);
    }

    private static long validateChargeArgs(int maxCharges, Duration rechargePeriod) {
        if (maxCharges < 1) throw new IllegalArgumentException("maxCharges must be >= 1: " + maxCharges);
        long nanos = safeNanos(Objects.requireNonNull(rechargePeriod, "rechargePeriod"));
        if (nanos <= 0L) throw new IllegalArgumentException("rechargePeriod must be positive: " + rechargePeriod);
        return nanos;
    }

    private static long safeNanos(Duration duration) {
        if (duration.isNegative()) {
            throw new IllegalArgumentException("cooldown must not be negative: " + duration);
        }
        if (duration.isZero()) return 0L;
        long seconds = duration.getSeconds();
        return seconds >= Long.MAX_VALUE / 1_000_000_000L
                ? Long.MAX_VALUE / 2L
                : seconds * 1_000_000_000L + duration.getNano();
    }

    private static long safeMul(long a, long b) {
        if (a <= 0L || b <= 0L) return 0L;
        return a > (Long.MAX_VALUE / 2L) / b ? Long.MAX_VALUE / 2L : a * b;
    }

    private static long nanosToMillisCeil(long nanos) {
        if (nanos <= 0L) return 0L;
        return TimeUnit.NANOSECONDS.toMillis(Math.min(nanos, Long.MAX_VALUE - 999_999L) + 999_999L);
    }

    private static final class DynamicOwnerExpiry implements Expiry<UUID, OwnerBuckets> {
        @Override public long expireAfterCreate(UUID k, OwnerBuckets v, long now) { return retainNanos(v, now); }
        @Override public long expireAfterUpdate(UUID k, OwnerBuckets v, long now, long cur) { return Math.max(cur, retainNanos(v, now)); }
        @Override public long expireAfterRead(UUID k, OwnerBuckets v, long now, long cur) { return Math.max(cur, retainNanos(v, now)); }

        private static long retainNanos(OwnerBuckets value, long now) {
            long active = Math.max(0L, value.retainUntilNanos.get() - now);
            return Math.max(MIN_IDLE_EVICT_NANOS, active + TimeUnit.MINUTES.toNanos(1));
        }
    }
}
