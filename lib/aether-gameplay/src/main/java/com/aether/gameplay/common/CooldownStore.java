package com.aether.gameplay.common;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;

import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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

    private record ExpiryEntry(long expiresAtNanos) {}
    private record ChargeBucket(int charges, long lastRefillNanos) {}

    private static final class OwnerBuckets {
        final ConcurrentHashMap<String, ExpiryEntry> cooldowns = new ConcurrentHashMap<>(4);
        final ConcurrentHashMap<String, ChargeBucket> charges = new ConcurrentHashMap<>(4);
        volatile long retainUntilNanos;

        void extendRetention(long targetNanos) {
            long cur = retainUntilNanos;
            if ((targetNanos - cur) > 0L) {
                retainUntilNanos = targetNanos;
            }
        }
    }

    private final Cache<UUID, OwnerBuckets> owners;
    private final LongSupplier nanoClock;

    public CooldownStore() {
        this(DEFAULT_MAX_OWNERS, System::nanoTime);
    }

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
                .expireAfter(new DynamicOwnerExpiry(this.nanoClock))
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
        if (durationNanos == 0L) {
            return true;
        }
        long now = nanoClock.getAsLong();
        OwnerBuckets existing = owners.getIfPresent(owner);
        if (existing != null) {
            ExpiryEntry active = existing.cooldowns.get(key);
            if (active != null && (active.expiresAtNanos - now) > 0L) {
                return false;
            }
        }
        OwnerBuckets bucket = existing != null ? existing : owners.get(owner, ignored -> new OwnerBuckets());
        AtomicBoolean acquired = new AtomicBoolean(false);
        long target = now + durationNanos;
        bucket.cooldowns.compute(key, (ignored, current) -> {
            if (current != null && (current.expiresAtNanos - now) > 0L) {
                return current;
            }
            acquired.set(true);
            return new ExpiryEntry(target);
        });
        if (acquired.get()) {
            bucket.extendRetention(target);
            owners.put(owner, bucket);
        }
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
        long target = nanoClock.getAsLong() + durationNanos;
        OwnerBuckets bucket = owners.get(owner, ignored -> new OwnerBuckets());
        bucket.cooldowns.put(key, new ExpiryEntry(target));
        bucket.extendRetention(target);
        owners.put(owner, bucket);
    }

    /** Zero-allocation read check returning whether {@code (owner, key)} is currently on cooldown. */
    @HotPath
    public boolean isOnCooldown(UUID owner, String key) {
        return remainingNanos(owner, key) > 0L;
    }

    /** Returns remaining cooldown duration in nanoseconds ({@code 0L} when ready). */
    @HotPath
    public long remainingNanos(UUID owner, String key) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(key, "key");
        OwnerBuckets bucket = owners.getIfPresent(owner);
        if (bucket == null) {
            return 0L;
        }
        ExpiryEntry expiry = bucket.cooldowns.get(key);
        if (expiry == null) {
            return 0L;
        }
        return Math.max(0L, expiry.expiresAtNanos - nanoClock.getAsLong());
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
        OwnerBuckets existing = owners.getIfPresent(owner);
        if (existing != null) {
            ChargeBucket cur = existing.charges.get(key);
            if (cur != null && cur.charges <= 0 && (now - cur.lastRefillNanos) < periodNanos) {
                return new ChargeResult(false, 0, nanosToMillisCeil(periodNanos - Math.max(0L, now - cur.lastRefillNanos)));
            }
        }
        OwnerBuckets bucket = existing != null ? existing : owners.get(owner, ignored -> new OwnerBuckets());
        AtomicReference<ChargeResult> resultRef = new AtomicReference<>();
        bucket.charges.compute(key, (ignored, current) -> computeChargeStep(current, maxCharges, periodNanos, now, resultRef));
        ChargeResult result = Objects.requireNonNull(resultRef.get(), "chargeResult");
        if (result.acquired()) {
            long fullRechargeNanos = safeMul(maxCharges - result.remainingCharges(), periodNanos);
            bucket.extendRetention(now + fullRechargeNanos);
            owners.put(owner, bucket);
        }
        return result;
    }

    /** Computes current available charges without consuming a token or allocating an owner bucket on miss. */
    @HotPath
    public int availableCharges(UUID owner, String key, int maxCharges, Duration rechargePeriod) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(key, "key");
        long periodNanos = validateChargeArgs(maxCharges, rechargePeriod);
        OwnerBuckets bucket = owners.getIfPresent(owner);
        if (bucket == null) {
            return maxCharges;
        }
        ChargeBucket current = bucket.charges.get(key);
        if (current == null) {
            return maxCharges;
        }
        return refill(current, maxCharges, periodNanos, nanoClock.getAsLong()).charges;
    }

    public void reset(UUID owner, String key) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(key, "key");
        OwnerBuckets bucket = owners.getIfPresent(owner);
        if (bucket != null) {
            bucket.cooldowns.remove(key);
            bucket.charges.remove(key);
        }
    }

    public void clearOwner(UUID owner) {
        owners.invalidate(Objects.requireNonNull(owner, "owner"));
    }

    public void clearAll() {
        owners.invalidateAll();
    }

    private static ChargeBucket computeChargeStep(
            @org.jspecify.annotations.Nullable ChargeBucket current,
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
            @org.jspecify.annotations.Nullable ChargeBucket current,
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
        if (duration.isNegative() || duration.isZero()) return 0L;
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

    private record DynamicOwnerExpiry(LongSupplier clock) implements Expiry<UUID, OwnerBuckets> {
        @Override public long expireAfterCreate(UUID k, OwnerBuckets v, long now) { return retainNanos(v); }
        @Override public long expireAfterUpdate(UUID k, OwnerBuckets v, long now, long cur) { return Math.max(cur, retainNanos(v)); }
        @Override public long expireAfterRead(UUID k, OwnerBuckets v, long now, long cur) { return Math.max(cur, retainNanos(v)); }

        private long retainNanos(OwnerBuckets value) {
            long active = Math.max(0L, value.retainUntilNanos - clock.getAsLong());
            return Math.max(MIN_IDLE_EVICT_NANOS, active + TimeUnit.MINUTES.toNanos(1));
        }
    }
}
