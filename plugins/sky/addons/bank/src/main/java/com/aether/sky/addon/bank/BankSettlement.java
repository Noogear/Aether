package com.aether.sky.addon.bank;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.gameplay.economy.EconomyReportService.IslandBalance;
import com.aether.sky.api.SkyService;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/** Independent interest and upkeep clocks. Persist a cursor only after every receipt in the cycle. */
record BankSettlement(SkyService sky, BackgroundIoExecutor io, Treasury bank, BankConfig config) {
    CompletableFuture<Void> run(long now, List<IslandBalance> all) {
        long day = config.policy().day(now);
        long hour = Math.floorDiv(now, 3_600_000L);
        long previous = bank.books.interestHour();
        boolean earn = config.interest().enabled() && (previous == Long.MIN_VALUE || hour - previous >= config.interest().hours());
        boolean charge = day > bank.books.lastSettledDay();
        if (!earn && !charge) return CompletableFuture.completedFuture(null);
        var task = CompletableFuture.<Void>completedFuture(null);
        if (earn) {
            String cycle = "interest/" + (previous == Long.MIN_VALUE ? "first" : previous);
            task = sweep(all, cycle, now, true).thenCompose(v -> bank.books.markInterestHour(hour));
        }
        if (charge) task = BackgroundIoExecutor.continueAfter(task, () -> sweep(all, "upkeep/" + day, now, false)
                .thenCompose(v -> bank.books.markSettledDay(day)));
        return task;
    }

    private CompletableFuture<Void> sweep(List<IslandBalance> all, String cycle, long now, boolean interest) {
        return BackgroundIoExecutor.forEachAsync(all, 16, row -> settle(row.island(), cycle, now, interest));
    }

    private CompletableFuture<Void> settle(java.util.UUID id, String cycle, long now, boolean interest) {
        var island = sky.island(id);
        if (!bank.ready || !sky.ready()) return CompletableFuture.failedFuture(new IllegalStateException("Bank stopped"));
        if (island == null || interest && !config.interest().eligible(sky.lastActiveAt(id), now)) {
            return CompletableFuture.completedFuture(null);
        }
        return sky.exclusiveSystem(island, () -> bank.balanceAsync(id).thenComposeAsync(funds -> {
            if (funds <= 0) return CompletableFuture.completedFuture(null);
            if (!interest) return bank.settle(island, cycle, -config.upkeep().charge(funds, island.area().sizeChunks()));
            long earned = config.interest().yieldMinor(funds);
            if (earned == 0) return CompletableFuture.completedFuture(null);
            long room = Math.max(0L, bank.capacity(island, false) - funds);
            if (earned <= room || config.vipBonus() == 0) return bank.settle(island, cycle, Math.min(earned, room));
            return bank.isVipAsync(island.owner()).thenCompose(vip -> {
                long effective = vip ? Math.max(0L, bank.capacity(island, true) - funds) : room;
                return bank.settle(island, cycle, Math.min(earned, effective));
            });
        }, io));
    }
}
