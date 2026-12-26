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
import java.util.concurrent.ConcurrentHashMap;

final class WarpPayouts {
    record Payment(UUID tx, UUID island, UUID owner, UUID actor, CurrencyId coin, long fee, int tax) {}

    private final SkyService sky;
    private final SharedDatabaseRegistry.Handle db;
    private final Logger log;
    private final String table;
    private final KeyedCoalescer.SingleFlight<UUID> payments = new KeyedCoalescer.SingleFlight<>();
    private final ConcurrentHashMap<UUID, Payment> arrivals = new ConcurrentHashMap<>();

    WarpPayouts(SkyService sky, SharedDatabaseRegistry.Handle db, Logger log) {
        this.sky = sky;
        this.db = db;
        this.log = log;
        table = db.table("sky_warp_payouts");
    }

    CompletableFuture<Void> prepare(Payment p, UUID chargeId) {
        return db.pool().writeVoidAsync(s -> s.update("INSERT INTO " + table
                + "(tx,island,owner_id,actor,coin,fee,tax,arrived,charge_id) VALUES(?,?,?,?,?,?,?,0,?)",
                b -> b.setString(1, p.tx.toString()).setString(2, p.island.toString()).setString(3, p.owner.toString())
                        .setString(4, p.actor.toString()).setString(5, p.coin.code()).setLong(6, p.fee).setInt(7, p.tax)
                        .setString(8, chargeId.toString())));
    }

    CompletableFuture<Void> remove(Payment p) {
        return db.pool().writeVoidAsync(s -> s.update("DELETE FROM " + table + " WHERE tx=?",
                b -> b.setString(1, p.tx.toString())));
    }

    CompletableFuture<Void> arrived(Payment p) {
        arrivals.put(p.tx, p);
        return send(p);
    }

    void checkInterrupted(SqlSession s) {
        s.forEachRow("SELECT tx,charge_id FROM " + table + " WHERE arrived=0", SqlSession.ParamBinder.NONE,
                r -> log.warn("Warp payout {} interrupted. Reconcile charge {} before payout", r.getString(1), r.getString(2)));
    }

    CompletableFuture<Void> retry() {
        if (!sky.ready()) return CompletableFuture.completedFuture(null);
        return db.pool().readAsync(s -> s.queryList("SELECT tx,island,owner_id,actor,coin,fee,tax FROM " + table
                + " WHERE arrived=1", SqlSession.ParamBinder.NONE,
                r -> new Payment(UUID.fromString(r.getString(1)), UUID.fromString(r.getString(2)),
                        UUID.fromString(r.getString(3)), UUID.fromString(r.getString(4)), CurrencyId.of(r.getString(5)),
                        r.getLong(6), r.getInt(7)))).thenCompose(rows -> {
            var pending = new java.util.HashMap<>(arrivals);
            for (Payment row : rows) pending.putIfAbsent(row.tx, row);
            return CompletableFuture.allOf(pending.values().stream().map(this::send).toArray(CompletableFuture[]::new));
        }).exceptionally(ex -> {
            log.error("Cannot load warp payouts", ex);
            return null;
        });
    }

    private CompletableFuture<Void> send(Payment p) {
        return payments.run(p.tx, () -> {
            var fee = VisitorFee.of(p.tx, p.actor, p.coin, p.fee, p.tax);
            var marked = arrivals.containsKey(p.tx)
                    ? db.pool().writeVoidAsync(s -> {
                        int updated = s.update("UPDATE " + table + " SET arrived=1 WHERE tx=?",
                                b -> b.setString(1, p.tx.toString()));
                        if (updated != 1) throw new IllegalStateException("Missing payout " + p.tx);
                    }) : CompletableFuture.completedFuture(null);
            return marked.thenCompose(v -> {
                arrivals.remove(p.tx);
                return credit(p, fee);
            }).thenCompose(result -> {
                if (!(result instanceof TransferResult.Committed paid) || !p.tx.equals(paid.txId())) {
                    throw new IllegalStateException("Warp payout not committed: " + result);
                }
                return remove(p).thenRun(() -> {
                    if (!paid.idempotentReplay()) sky.notifyPlayer(p.owner, "addons.warped", sky.formatMoney(fee.net(), p.coin));
                });
            });
        }).exceptionally(ex -> {
            log.error("Warp payout or notification failed for {}", p.tx, ex);
            return null;
        });
    }

    private CompletableFuture<TransferResult> credit(Payment p, VisitorFee fee) {
        var bank = AetherServiceHub.find(IslandBankService.class);
        var island = sky.island(p.island);
        if (bank != null && bank.currency().equals(p.coin) && island != null && island.owner().equals(p.owner)) {
            return bank.creditPrepaid(island, fee);
        }
        var ledger = AetherServiceHub.find(EconomyLedgerService.class);
        if (ledger == null) throw new SkyProblem("errors.economy");
        long max = ledger.currencies().require(p.coin).rules().maxBalanceMinor();
        return ledger.submit(fee.payout(List.of(new LedgerTransfer.Leg(AccountId.player(p.owner), p.coin, fee.net(), true, max))));
    }
}
