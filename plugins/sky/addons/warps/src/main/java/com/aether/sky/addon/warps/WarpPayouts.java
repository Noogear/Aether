package com.aether.sky.addon.warps;

import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.db.SqlSession;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.gameplay.economy.TransferResult.BalanceKey;
import com.aether.gameplay.economy.TransferResult;
import com.aether.sky.api.IslandBankService.VisitorFee;
import com.aether.sky.api.IslandBankService;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import org.slf4j.Logger;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

final class WarpPayouts {
    record Payment(UUID tx, UUID island, UUID owner, UUID actor, CurrencyId coin, long fee, int tax, boolean bank) {
        VisitorFee terms() { return VisitorFee.of(tx, actor, coin, fee, tax); }

        boolean matches(TransferResult.Committed paid) {
            if (!tx.equals(paid.txId())) return false;
            var legs = paid.deltas();
            long net = terms().net();
            long credit = legs.getOrDefault(new BalanceKey(AccountId.island(island), coin), 0L);
            if (credit < 0 || credit > net || (!bank && credit != 0)) return false;
            if (legs.getOrDefault(new BalanceKey(AccountId.SYSTEM_SINK, coin), 0L) != -fee) return false;
            if (legs.getOrDefault(new BalanceKey(AccountId.SYSTEM_TAX, coin), 0L) != fee - net) return false;
            if (legs.getOrDefault(new BalanceKey(AccountId.player(owner), coin), 0L) != net - credit) return false;
            return legs.size() == 1 + (fee != net ? 1 : 0) + (credit > 0 ? 1 : 0) + (credit < net ? 1 : 0);
        }
    }

    private static final int RETRY_PAGE = 64;
    private final SkyService sky;
    private final SharedDatabaseRegistry.Handle db;
    private final Logger log;
    private final String table;
    private final Set<CurrencyId> unavailable = ConcurrentHashMap.newKeySet();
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
        if (!sky.ready() || scans.busy(this) || AetherServiceHub.find(EconomyLedgerService.class) == null) {
            return CompletableFuture.completedFuture(null);
        }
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
            if (!recovery) return pay(p);
            var ledger = AetherServiceHub.require(EconomyLedgerService.class);
            // A restart may have lost the acknowledgement after a durable payout. Never recompute its routing.
            return ledger.durableReceipt(p.tx).thenCompose(receipt -> {
                if (receipt == null) return pay(p);
                if (!p.matches(receipt)) throw new IllegalStateException("Mismatched warp receipt " + p.tx);
                return acknowledge(p).thenAccept(ignored -> {});
            });
        }).exceptionally(ex -> {
            log.error("Warp payout or notification failed for {}", p.tx, ex);
            return null;
        });
    }

    private CompletableFuture<Void> pay(Payment p) {
        var fee = p.terms();
        var bank = AetherServiceHub.find(IslandBankService.class);
        var island = p.bank && bank != null && p.coin.equals(bank.currency()) ? sky.island(p.island) : null;
        if (island != null && island.owner().equals(p.owner)) {
            return sky.exclusiveSystem(island, () -> bank.creditPrepaid(island, fee)).thenCompose(result -> complete(p, fee, result));
        }
        return payOwner(p, fee);
    }

    private CompletableFuture<Void> complete(Payment p, VisitorFee fee, TransferResult result) {
        if (!(result instanceof TransferResult.Committed paid) || !p.matches(paid)) {
            throw new IllegalStateException("Warp payout not committed or inconsistent: " + result);
        }
        return acknowledge(p).thenAccept(removed -> {
            if (removed && !paid.idempotentReplay()) sky.notifyPlayer(p.owner, "addons.warped", sky.formatMoney(fee.net(), p.coin));
        });
    }

    private CompletableFuture<Void> payOwner(Payment p, VisitorFee fee) {
        var ledger = AetherServiceHub.find(EconomyLedgerService.class);
        if (ledger == null) throw new SkyProblem("errors.economy");
        var coin = ledger.currencies().find(p.coin);
        if (coin == null) {
            if (unavailable.add(p.coin)) log.warn("Warp payouts in {} are pending until that currency returns", p.coin);
            return CompletableFuture.completedFuture(null);
        }
        unavailable.remove(p.coin);
        var payout = fee.payout(List.of(new LedgerTransfer.Leg(AccountId.player(p.owner), p.coin, fee.net(),
                true, coin.rules().maxBalanceMinor())));
        // Pin the wallet route before submitting. A restart cannot switch the same id back to the bank.
        var route = p.bank ? db.pool().writeVoidAsync(s -> {
            int changed = s.update("UPDATE " + table + " SET pay_bank=0 WHERE tx=? AND arrived=1 AND pay_bank=1",
                    b -> b.setString(1, p.tx.toString()));
            if (changed != 1) throw new IllegalStateException("Stale payout " + p.tx);
        }) : CompletableFuture.<Void>completedFuture(null);
        return route.thenCompose(ignored -> ledger.submit(payout)).thenCompose(result -> complete(p, fee, result));
    }
}
