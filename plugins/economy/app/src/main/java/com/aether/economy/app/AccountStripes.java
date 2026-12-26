package com.aether.economy.app;

import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.LedgerTransfer;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Deadlock-free ordered 64-way account stripe lock array for {@link MemoryBackedLedger}.
 * Retained over Guava {@code Striped.lock(64).bulkGet(...)} because sorting a primitive {@code int[]}
 * directly from {@code List<Leg>} avoids intermediate {@code List}/{@code Object[]}/{@code Lock[]}
 * allocations on the hot multi-leg transfer path.
 */
final class AccountStripes {

    private static final int MASK = 63;
    private final ReentrantLock[] locks = new ReentrantLock[MASK + 1];

    private final java.util.concurrent.atomic.AtomicLongArray versions =
            new java.util.concurrent.atomic.AtomicLongArray(MASK + 1);

    long version(int stripe) { return versions.get(stripe); }

    void changed(int stripe) { versions.incrementAndGet(stripe); }

    int stripeOf(java.util.UUID transaction) { return transaction.hashCode() & MASK; }

    AccountStripes() {
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new ReentrantLock();
        }
    }

    int stripeOf(AccountId account) {
        int h = account.hashCode();
        return (h ^ (h >>> 16)) & MASK;
    }

    int[] orderFor(java.util.UUID transaction, AccountId account) {
        int a = stripeOf(transaction);
        int b = stripeOf(account);
        return a == b ? new int[]{a} : new int[]{Math.min(a, b), Math.max(a, b)};
    }

    int[] orderFor(java.util.UUID transaction, List<LedgerTransfer.Leg> legs) {
        int[] raw = new int[legs.size() + 1];
        raw[legs.size()] = stripeOf(transaction);
        for (int i = 0; i < legs.size(); i++) {
            raw[i] = stripeOf(legs.get(i).account());
        }
        Arrays.sort(raw);
        int unique = 0;
        for (int i = 0; i < raw.length; i++) {
            if (i == 0 || raw[i] != raw[i - 1]) {
                raw[unique++] = raw[i];
            }
        }
        return unique == raw.length ? raw : Arrays.copyOf(raw, unique);
    }

    void lockSingle(int stripe) {
        locks[stripe].lock();
    }

    void unlockSingle(int stripe) {
        locks[stripe].unlock();
    }

    boolean tryLockAll(int[] order) {
        for (int i = 0; i < order.length; i++) {
            if (locks[order[i]].tryLock()) continue;
            while (i > 0) locks[order[--i]].unlock();
            return false;
        }
        return true;
    }

    void lockAll(int[] order) {
        for (int idx : order) {
            locks[idx].lock();
        }
    }

    void unlockAll(int[] order) {
        for (int i = order.length - 1; i >= 0; i--) {
            locks[order[i]].unlock();
        }
    }
}
