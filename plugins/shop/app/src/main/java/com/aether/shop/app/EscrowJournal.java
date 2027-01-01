package com.aether.shop.app;

import com.aether.core.db.SqlRow;
import com.aether.core.db.SqlSession;
import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.EconomyError;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.gameplay.economy.TransferResult;
import com.aether.gameplay.economy.TxChannel;
import com.aether.shop.api.ShopEscrow;

import java.util.ArrayList;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static java.util.concurrent.CompletableFuture.completedFuture;

/** 总账余额只能约束全体订单。单个订单的可用金额与版本在写事务内独立检查。 */
final class EscrowJournal implements ShopEscrow {
    private record Posting(Entry entry, UUID tx, String state) {}
    private static final String SELECT = """
            SELECT op_id,ledger_tx_id,escrow_account,order_id,order_seq,currency_code,delta_minor,state,kind,party,tax_minor,prior_bidder,prior_bid,seller,gross
            FROM shop_escrow_journal
            """;
    private final KeyedCoalescer.Ordered<UUID> ordered = new KeyedCoalescer.Ordered<>();
    private final ShopSettlement shop;
    private final Set<Account> blocked = java.util.concurrent.ConcurrentHashMap.newKeySet();

    EscrowJournal(ShopSettlement shop) { this.shop = shop; }

    boolean available(Account account) { return !blocked.contains(account); }

    private long generation;
    private int busy;

    @Override public CompletableFuture<Result> post(Entry entry) {
        return post(entry, s -> {});
    }

    CompletableFuture<Result> post(Entry entry, java.util.function.Consumer<SqlSession> stage) {
        return ordered.submit(entry.order().id(), () -> {
            synchronized (this) {
                generation++;
                busy++;
            }
            return completedFuture(entry).thenCompose(e -> execute(e, stage)).whenComplete((result, failure) -> completed());
        });
    }

    private synchronized void completed() { busy--; }

    private CompletableFuture<Result> execute(Entry entry, java.util.function.Consumer<SqlSession> stage) {
        return shop.io().supply(() -> reserve(entry, stage)).thenCompose(posting -> {
            if (!posting.state().equals("RESERVED")) return completedFuture(result(posting));
            if (blocked.contains(entry.order().account())) {
                return shop.ledger().durableReceipt(posting.tx()).thenApplyAsync(receipt -> {
                    if (receipt == null) throw new IllegalStateException("Unresolved posting " + posting.tx());
                    return finish(posting, receipt);
                }, shop.io());
            }
            return completedFuture(posting).thenCompose(p -> shop.ledger().submit(transfer(p,
                    shop.ledger().currencies().require(p.entry().order().currency()).rules().maxBalanceMinor())))
                    .thenApplyAsync(outcome -> {
                if (outcome instanceof TransferResult.Rejected rejected && rejected.error() == EconomyError.IDEMPOTENCY_CONFLICT) {
                    throw new IllegalStateException("Conflicting posting " + posting.tx());
                }
                return finish(posting, outcome);
            }, shop.io()).whenComplete((v, error) -> {
                if (error != null) blocked.add(entry.order().account());
            });
        });
    }

    private Posting reserve(Entry entry, java.util.function.Consumer<SqlSession> stage) {
        return shop.journal().pool().writeTransaction(s -> {
            var existing = s.queryOne(SELECT + " WHERE op_id=?",
                    p -> p.setString(1, entry.operation().toString()), EscrowJournal::read);
            if (existing != null) {
                if (!entry.equals(existing.entry())) throw new IllegalArgumentException("Conflicting escrow request");
                if (!existing.state().equals("RESERVED")) return existing;
            }
            var order = entry.order();
            if (existing != null) return existing;
            if (blocked.contains(order.account())) throw new IllegalStateException("Escrow account suspended");
            stage.accept(s);
            shop.ledger().currencies().require(order.currency());
            check(s, entry);
            var bid = entry.auction();
            UUID tx = UUID.randomUUID();
            s.update("""
                    INSERT INTO shop_escrow_journal(op_id,ledger_tx_id,escrow_account,order_id,order_seq,currency_code,
                      delta_minor,state,created_ms,kind,party,tax_minor,prior_bidder,prior_bid,seller,gross)
                      VALUES (?,?,?,?,?,?,?,'RESERVED',?,?,?,?,?,?,?,?)
                    """, p -> p.setString(1, entry.operation().toString()).setString(2, tx.toString())
                    .setString(3, order.account().key()).setString(4, order.id().toString())
                    .setLong(5, order.sequence()).setString(6, order.currency().code())
                    .setLong(7, entry.delta())
                    .setLong(8, System.currentTimeMillis()).setString(9, entry.kind().name())
                    .setString(10, entry.party().toString()).setLong(11, entry.tax())
                    .setString(12, bid == null || bid.previous() == null ? null : bid.previous().toString())
                    .setLong(13, bid == null ? 0 : bid.reserved()).setString(14, bid == null ? null : bid.seller().toString())
                    .setLong(15, entry.gross()));
            return new Posting(entry, tx, "RESERVED");
        });
    }

    private static void check(SqlSession s, Entry entry) {
        var order = entry.order();
        var valid = s.queryOne("""
                SELECT COUNT(*),SUM(delta_minor),(SELECT party FROM shop_escrow_journal j
                      WHERE j.order_id=t.order_id AND j.escrow_account=t.escrow_account AND j.state='SETTLED'
                        AND j.kind IN ('FUND','BID') ORDER BY order_seq DESC LIMIT 1),
                       MAX(currency_code),SUM(CASE WHEN state='RESERVED' THEN 1 ELSE 0 END)
                FROM shop_escrow_journal t WHERE escrow_account=? AND order_id=? AND state<>'REJECTED'
                """, p -> p.setString(1, order.account().key()).setString(2, order.id().toString()), r -> {
            if (r.getLong(1) != order.sequence()) return false;
            if (entry.kind() == Kind.FUND) return true;
            if (order.sequence() == 0) return entry.auction() != null && entry.auction().reserved() == 0;
            long remaining = r.getLong(2);
            if (r.getLong(5) != 0 || !order.currency().code().equals(r.getString(4))) return false;
            if (entry.auction() != null) return remaining == entry.auction().reserved()
                    && r.getString(3).equals(String.valueOf(entry.auction().previous()));
            return entry.kind() == Kind.CANCEL
                    ? entry.gross() == remaining && entry.party().toString().equals(r.getString(3))
                    : entry.gross() <= remaining;
        });
        if (!Boolean.TRUE.equals(valid)) throw new IllegalStateException("Invalid escrow balance or sequence " + order);
    }

    private static LedgerTransfer transfer(Posting posting, long limit) {
        var entry = posting.entry();
        var order = entry.order();
        var coin = order.currency();
        boolean fund = entry.kind() == Kind.FUND;
        var escrow = AccountId.system(order.account().key());
        var legs = new ArrayList<LedgerTransfer.Leg>();
        if (entry.delta() != 0) legs.add(new LedgerTransfer.Leg(escrow, coin, entry.delta(), true, Long.MAX_VALUE));
        var bid = entry.auction();
        if (bid == null) {
            legs.add(new LedgerTransfer.Leg(AccountId.player(entry.party()), coin,
                    fund ? -entry.gross() : entry.gross() - entry.tax(), true, limit));
        } else {
            boolean repeat = entry.party().equals(bid.previous());
            if (bid.previous() != null && !repeat) {
                legs.add(new LedgerTransfer.Leg(AccountId.player(bid.previous()), coin, bid.reserved(), true, limit));
            }
            long debit = repeat ? entry.gross() - bid.reserved() : entry.gross();
            legs.add(new LedgerTransfer.Leg(AccountId.player(entry.party()), coin, -debit, true, limit));
            if (entry.kind() == Kind.BUYOUT) {
                legs.add(new LedgerTransfer.Leg(AccountId.player(bid.seller()), coin, entry.gross() - entry.tax(), true, limit));
            }
        }
        if (entry.tax() > 0) legs.add(new LedgerTransfer.Leg(AccountId.SYSTEM_TAX, coin, entry.tax(), false, Long.MAX_VALUE));
        var channel = entry.kind() == Kind.CANCEL ? TxChannel.REFUND : order.account().channel();
        return new LedgerTransfer(posting.tx(), channel, "AetherShop", entry.party(), legs, entry.operation().toString());
    }

    private Result finish(Posting posting, TransferResult outcome) {
        if (!posting.tx().equals(outcome.txId())) throw new IllegalStateException("Different ledger transaction");
        String state = "REJECTED";
        if (outcome instanceof TransferResult.Committed paid) {
            if (!transfer(posting, Long.MAX_VALUE).deltas().equals(paid.deltas())) throw new IllegalStateException("Escrow receipt mismatch");
            state = posting.entry().kind() == Kind.CANCEL ? "REFUNDED" : "SETTLED";
        }
        var done = new Posting(posting.entry(), posting.tx(), state);
        shop.journal().pool().writeTransactionVoid(s -> {
            int count = s.update("UPDATE shop_escrow_journal SET state=? WHERE op_id=? AND state='RESERVED'",
                    p -> p.setString(1, done.state()).setString(2, done.entry().operation().toString()));
            if (count != 1) throw new IllegalStateException("Concurrent escrow change");
            OrderJournal.finish(s, shop.journal().items(), done.entry().operation(), result(done).committed());
        });
        return result(done);
    }

    private static Result result(Posting posting) {
        return new Result(posting.tx(), !posting.state().equals("REJECTED"));
    }

    /** 运行中只认持久化回执。没有回执不能判失败，也不能重发扣款。 */
    CompletableFuture<Boolean> reconcile(UUID op) {
        return shop.journal().pool().readAsync(s -> s.queryOne(SELECT + " WHERE op_id=? AND state='RESERVED'",
                p -> p.setString(1, op.toString()), EscrowJournal::read)).thenCompose(row -> {
            if (row == null) return shop.reconcile(op);
            var account = row.entry().order().account();
            if (account == Account.CONTAINER) return completedFuture(false);
            return ordered.submit(row.entry().order().id(), () -> shop.ledger().durableReceipt(row.tx())
                    .thenApplyAsync(receipt -> {
                        if (receipt == null) return false;
                        finish(row, receipt);
                        return true;
                    }, shop.io()));
        });
    }

    CompletableFuture<ShopAudit.Report> recover() {
        return page("").thenApplyAsync(v -> audit(), shop.io());
    }

    ShopAudit.Report audit() {
        long before;
        synchronized (this) {
            if (busy != 0) throw new IllegalStateException("Escrow transactions in progress");
            before = generation;
        }
        var report = ShopAudit.check(shop);
        synchronized (this) {
            if (generation != before) throw new IllegalStateException("Escrow changed during inspection");
            blocked.clear();
            blocked.addAll(report.blocked());
            return new ShopAudit.Report(report.issues(), Set.copyOf(blocked));
        }
    }

    private CompletableFuture<Void> page(String after) {
        return shop.journal().pool().readAsync(s -> s.queryList(
                SELECT + " WHERE state='RESERVED' AND op_id>? ORDER BY op_id LIMIT 64",
                p -> p.setString(1, after), EscrowJournal::read)).thenCompose(rows -> {
            if (rows.isEmpty()) return completedFuture(null);
            CompletableFuture<Void> chain = completedFuture(null);
            for (var row : rows) {
                chain = chain.thenCompose(v -> shop.ledger().durableReceipt(row.tx()).thenAcceptAsync(paid -> {
                    if (paid != null) finish(row, paid);
                    else finish(row, new TransferResult.Rejected(row.tx(), EconomyError.STORAGE_BUSY, "No durable posting"));
                }, shop.io()).exceptionally(error -> {
                    blocked.add(row.entry().order().account());
                    org.slf4j.LoggerFactory.getLogger(EscrowJournal.class).error("Escrow recovery failed {}", row.tx(), error);
                    return null;
                }));
            }
            return chain.thenCompose(v -> page(rows.getLast().entry().operation().toString()));
        });
    }

    private static Posting read(SqlRow row) {
        var order = new Order(Account.fromKey(row.getString(3)), UUID.fromString(row.getString(4)),
                row.getLong(5), CurrencyId.of(row.getString(6)));
        var kind = Kind.valueOf(row.getString(9));
        String previous = row.nullableString(12);
        var bid = row.nullableString(14) == null ? null : new Auction(
                previous == null ? null : UUID.fromString(previous), row.getLong(13), UUID.fromString(row.getString(14)));
        var entry = new Entry(UUID.fromString(row.getString(1)), order, kind, UUID.fromString(row.getString(10)),
                row.getLong(15), row.getLong(11), bid);
        if (entry.delta() != row.getLong(7)) throw new IllegalStateException("Broken escrow delta");
        return new Posting(entry, UUID.fromString(row.getString(2)), row.getString(8));
    }
}
