package com.aether.sky.addon.warps;

import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.db.SqlSession;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.gameplay.economy.TransferResult;
import com.aether.sky.api.IslandBankService.VisitorFee;
import com.aether.sky.api.IslandBankService;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import org.slf4j.Logger;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

final class WarpPayouts {
    record Payment(UUID tx, UUID island, UUID owner, UUID actor, CurrencyId coin, long fee, int tax, boolean bank) {}

    private static final int RETRY_PAGE = 64;
    private final SkyService sky;
    private final SharedDatabaseRegistry.Handle db;
    private final Logger log;
    private final String table;
    private final KeyedCoalescer.SingleFlight<WarpPayouts> scans = new KeyedCoalescer.SingleFlight<>();
    private final KeyedCoalescer.SingleFlight<UUID> payments = new KeyedCoalescer.SingleFlight<>();

    WarpPayouts(SkyService sky, SharedDatabaseRegistry.Handle db, Logger log) {
        this.sky = sky;
        this.db = db;
        this.log = log;
        table = db.table("sky_warp_payouts");
    }

    static boolean depositToBank(WarpConfig.VisitFee policy, CurrencyId coin) {
        if (!policy.bank()) return false;
        var bank = AetherServiceHub.find(IslandBankService.class);
        return bank != null && bank.currency().equals(coin);
    }

    CompletableFuture<Void> prepare(Payment p, UUID chargeId) {
        return db.pool().writeVoidAsync(s -> s.update("INSERT INTO " + table
                + "(tx,island,owner_id,actor,coin,fee,tax,arrived,charge_id,pay_bank) VALUES(?,?,?,?,?,?,?,0,?,?)",
                b -> b.setString(1, p.tx.toString()).setString(2, p.island.toString()).setString(3, p.owner.toString())
                        .setString(4, p.actor.toString()).setString(5, p.coin.code()).setLong(6, p.fee).setInt(7, p.tax)
                        .setString(8, chargeId.toString()).setInt(9, p.bank ? 1 : 0)));
    }

    CompletableFuture<Void> cancel(Payment p) {
        return db.pool().writeVoidAsync(s -> s.update("DELETE FROM " + table + " WHERE tx=? AND arrived=0",
                b -> b.setString(1, p.tx.toString())));
    }

    private CompletableFuture<Boolean> acknowledge(Payment p) {
        return db.pool().writeAsync(s -> s.update("DELETE FROM " + table + " WHERE tx=? AND arrived=1",
                b -> b.setString(1, p.tx.toString())) == 1);
    }

    void arrived(SqlSession s, Payment p) {
        int updated = s.update("UPDATE " + table + " SET arrived=1 WHERE tx=? AND arrived=0",
                b -> b.setString(1, p.tx.toString()));
        if (updated != 1) throw new IllegalStateException("Missing payout " + p.tx);
    }

    void checkInterrupted(SqlSession s) {
        s.forEachRow("SELECT tx,charge_id FROM " + table + " WHERE arrived=0", SqlSession.ParamBinder.NONE,
                r -> log.warn("Warp payout {} interrupted. Reconcile charge {} before payout", r.getString(1), r.getString(2)));
    }

    CompletableFuture<Void> retry() {
        if (!sky.ready() || scans.busy(this)) return CompletableFuture.completedFuture(null);
        return scans.run(this, () -> retryPage("")).exceptionally(ex -> {
            log.error("Cannot load warp payouts", ex);
            return null;
        });
    }

    private CompletableFuture<Void> retryPage(String after) {
        return db.pool().readAsync(s -> s.queryList("SELECT tx,island,owner_id,actor,coin,fee,tax,pay_bank FROM " + table
                + " WHERE arrived=1 AND tx>? ORDER BY tx LIMIT " + RETRY_PAGE, b -> b.setString(1, after),
                r -> new Payment(UUID.fromString(r.getString(1)), UUID.fromString(r.getString(2)),
                        UUID.fromString(r.getString(3)), UUID.fromString(r.getString(4)), CurrencyId.of(r.getString(5)),
                        r.getLong(6), r.getInt(7), r.getInt(8) == 1))).thenCompose(rows -> {
            var batch = CompletableFuture.allOf(rows.stream().map(p -> process(p, true)).toArray(CompletableFuture[]::new));
            if (rows.size() < RETRY_PAGE) return batch;
            return batch.thenCompose(ignored -> retryPage(rows.getLast().tx.toString()));
        });
    }

    CompletableFuture<Void> send(Payment p) { return process(p, false); }

    private CompletableFuture<Void> process(Payment p, boolean recovery) {
        if (payments.busy(p.tx)) return CompletableFuture.completedFuture(null);
        return payments.run(p.tx, () -> {
            var ledger = recovery ? AetherServiceHub.find(EconomyLedgerService.class) : null;
            if (ledger == null) return pay(p);
            // A restart may have lost the acknowledgement after a durable payout. Never recompute its routing.
            return ledger.durableReceipt(p.tx).thenCompose(receipt -> {
                if (receipt == null) return pay(p);
                if (!p.tx.equals(receipt.txId())) throw new IllegalStateException("Mismatched warp receipt " + p.tx);
                return acknowledge(p).thenAccept(ignored -> {});
            });
        }).exceptionally(ex -> {
            log.error("Warp payout or notification failed for {}", p.tx, ex);
            return null;
        });
    }

    private CompletableFuture<Void> pay(Payment p) {
        var fee = VisitorFee.of(p.tx, p.actor, p.coin, p.fee, p.tax);
        return credit(p, fee).thenCompose(result -> {
            if (!(result instanceof TransferResult.Committed paid) || !p.tx.equals(paid.txId())) {
                throw new IllegalStateException("Warp payout not committed: " + result);
            }
            return acknowledge(p).thenAccept(removed -> {
                if (removed && !paid.idempotentReplay()) sky.notifyPlayer(p.owner, "addons.warped", sky.formatMoney(fee.net(), p.coin));
            });
        });
    }

    private CompletableFuture<TransferResult> credit(Payment p, VisitorFee fee) {
        var bank = AetherServiceHub.find(IslandBankService.class);
        var island = sky.island(p.island);
        if (p.bank && island != null && island.owner().equals(p.owner)) {
            if (bank == null || !bank.currency().equals(p.coin)) throw new SkyProblem("errors.economy");
            return sky.exclusiveSystem(island, () -> bank.creditPrepaid(island, fee));
        }
        var ledger = AetherServiceHub.find(EconomyLedgerService.class);
        if (ledger == null) throw new SkyProblem("errors.economy");
        long max = ledger.currencies().require(p.coin).rules().maxBalanceMinor();
        return ledger.submit(fee.payout(List.of(new LedgerTransfer.Leg(AccountId.player(p.owner), p.coin, fee.net(), true, max))));
    }
}
