package com.aether.sky.addon.bank;

import com.aether.gameplay.economy.MoneyMath128;
import org.jspecify.annotations.Nullable;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/** Pure in-memory per-member daily budget, contribution, and expense-refund state machine. */
final class BankMember {
    record Reservation(long dayEpoch, long amount, boolean withdrawal) {
        Reservation {
            if (amount <= 0L) throw new IllegalArgumentException("Reservation amount must be positive: " + amount);
        }
    }

    interface StateListener {
        void onReservation(boolean hasReservation);
        void onDirty(long day, long spent, long withdrawn, long net, String refunds, boolean hasReservation);
    }

    private final StateListener listener;
    private long day;
    private long spent;
    private long reserved;
    private long withdrawn;
    private long pendingCash;
    private volatile long net;
    private final Set<String> refunds = new HashSet<>();

    BankMember(long day, long spent, long withdrawn, long net, @Nullable String refundsCsv, StateListener listener) {
        this.day = day;
        this.spent = spent;
        this.withdrawn = withdrawn;
        this.net = net;
        this.listener = listener;
        parseRefunds(refundsCsv);
    }

    private void parseRefunds(@Nullable String csv) {
        if (csv == null || csv.isEmpty()) return;
        int start = 0;
        int len = csv.length();
        while (start < len) {
            int comma = csv.indexOf(',', start);
            int end = comma < 0 ? len : comma;
            if (end > start) refunds.add(csv.substring(start, end));
            start = end + 1;
        }
    }

    long contribution() { return net; }
    synchronized long currentDay() { return day; }
    synchronized long currentSpent() { return MoneyMath128.saturatingAdd(spent, withdrawn); }

    synchronized long remainingDaily(long limit, long period) {
        if (limit <= 0L) return 0L;
        if (period > day) return limit;
        if (limit <= spent) return 0L;
        long left = limit - spent;
        return left <= reserved ? 0L : left - reserved;
    }

    synchronized @Nullable Reservation reserve(long amount, long limit, long period, boolean withdrawal) {
        if (amount <= 0L) throw new IllegalArgumentException("Reservation amount must be positive: " + amount);
        rollover(period);
        if (period < day) return null;
        if (withdrawal) {
            if (limit < withdrawn || limit - withdrawn - pendingCash < amount) return null;
            pendingCash += amount;
        } else {
            if (amount > remainingDaily(limit, period)) return null;
            reserved += amount;
        }
        listener.onReservation(true);
        return new Reservation(period, amount, withdrawal);
    }

    synchronized void release(Reservation reservation) {
        if (reservation.dayEpoch != day) return;
        unreserve(reservation);
        listener.onReservation(reserved > 0L || pendingCash > 0L);
    }

    private void unreserve(Reservation reservation) {
        if ((reservation.withdrawal ? pendingCash : reserved) < reservation.amount) {
            throw new IllegalStateException("Reservation underflow");
        }
        if (reservation.withdrawal) pendingCash -= reservation.amount;
        else reserved -= reservation.amount;
    }

    synchronized void refund(UUID charge, long amount) {
        if (amount <= 0L) throw new IllegalArgumentException("Refund amount must be positive: " + amount);
        if (!refunds.remove(charge + "=" + amount)) return;
        spent = Math.subtractExact(spent, amount);
        emitDirty();
    }

    synchronized void charge(UUID tx, Reservation reservation, boolean recovering, boolean expense) {
        if (recovering) {
            rollover(reservation.dayEpoch);
            if (day == reservation.dayEpoch) {
                if (reservation.withdrawal) pendingCash = Math.addExact(pendingCash, reservation.amount);
                else reserved = Math.addExact(reserved, reservation.amount);
            }
        }
        if (expense && day == reservation.dayEpoch) refunds.add(tx + "=" + reservation.amount);
        commitWithdrawal(reservation, reservation.amount, expense ? 0L : -reservation.amount);
    }

    synchronized void recordDeposit(long amount) {
        if (amount <= 0L) throw new IllegalArgumentException("Deposit amount must be positive: " + amount);
        net = MoneyMath128.saturatingAdd(net, amount);
        emitDirty();
    }

    synchronized void commitWithdrawal(Reservation reservation, long cost, long netDelta) {
        if (cost < 0L) throw new IllegalArgumentException("Negative withdrawal cost: " + cost);
        rollover(reservation.dayEpoch);
        if (reservation.dayEpoch == day) {
            unreserve(reservation);
            if (reservation.withdrawal) withdrawn = Math.addExact(withdrawn, cost);
            else spent = Math.addExact(spent, cost);
        }
        if (netDelta != 0L) net = MoneyMath128.saturatingAdd(net, netDelta);
        emitDirty();
    }

    synchronized void deductContribution(long delta) {
        if (delta <= 0L) throw new IllegalArgumentException("Deduction must be positive: " + delta);
        if (net <= 0L) return;
        net = Math.max(0L, net - delta);
        emitDirty();
    }

    private void emitDirty() {
        listener.onDirty(day, spent, withdrawn, net, String.join(",", refunds), pendingCash > 0L || reserved > 0L);
    }

    private void rollover(long period) {
        if (period <= day) return;
        refunds.clear();
        day = period;
        spent = reserved = withdrawn = pendingCash = 0L;
    }
}
