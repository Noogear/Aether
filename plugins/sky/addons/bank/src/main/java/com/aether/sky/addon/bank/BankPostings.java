package com.aether.sky.addon.bank;

import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.db.SqlSession;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.core.math.MoneyMath128;
import com.aether.gameplay.economy.TransferResult.BalanceKey;
import com.aether.gameplay.economy.TransferResult.Committed;
import org.jspecify.annotations.Nullable;

import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/** Records quota and contribution work before a ledger debit. Only a confirmed receipt can apply it. */
final class BankPostings {
    enum Kind {
        DEPOSIT, WITHDRAW, EXPENSE, WEIGHTED;

        @Nullable String counterPermission() {
            return switch (this) {
                case DEPOSIT -> "sky_bank:deposit";
                case WITHDRAW -> "sky_bank:withdraw";
                default -> null;
            };
        }
    }

    private record Intent(UUID island, UUID actor, CurrencyId coin, Kind kind, long day, long amount, boolean recovered) {
        void verifyRequest(UUID tx, UUID island, UUID actor, CurrencyId coin, Kind kind, long amount) {
            if (this.kind != kind || !this.island.equals(island) || !this.actor.equals(actor)
                    || !this.coin.equals(coin) || this.amount != amount) {
                throw new IllegalArgumentException("Conflicting bank posting " + tx);
            }
        }

        void verify(UUID tx, Committed receipt) {
            var legs = receipt.deltas();
            long delta = kind == Kind.DEPOSIT ? amount : -amount;
            if (!tx.equals(receipt.txId()) || legs.getOrDefault(new BalanceKey(AccountId.island(island), coin), 0L) != delta) {
                throw new IllegalStateException("Mismatched island posting " + tx);
            }
            if (kind == Kind.EXPENSE) {
                verifyExpense(tx, legs);
            } else if (kind == Kind.WEIGHTED) {
                verifyDividend(tx, legs);
            } else {
                var other = AccountId.player(actor);
                if (legs.size() != 2 || legs.getOrDefault(new BalanceKey(other, coin), 0L) != -delta) {
                    throw new IllegalStateException("Mismatched counterparty " + tx);
                }
            }
        }

        // The island debit was checked above. Other currencies must come from this actor’s wallet.
        private void verifyExpense(UUID tx, Map<BalanceKey, Long> legs) {
            var totals = new Object2LongOpenHashMap<CurrencyId>();
            for (var leg : legs.entrySet()) {
                var account = leg.getKey().account();
                var currency = leg.getKey().currency();
                long delta = leg.getValue();
                boolean payer = account.equals(AccountId.player(actor))
                        || currency.equals(coin) && account.equals(AccountId.island(island));
                if (payer ? delta >= 0 : !account.equals(AccountId.SYSTEM_SINK) || delta <= 0) {
                    throw new IllegalStateException("Invalid expense posting " + tx);
                }
                totals.put(currency, Math.addExact(totals.getLong(currency), delta));
            }
            for (long total : totals.values()) {
                if (total != 0) throw new IllegalStateException("Unbalanced expense " + tx);
            }
        }

        private void verifyDividend(UUID tx, Map<BalanceKey, Long> legs) {
            long remaining = amount;
            for (var leg : legs.entrySet()) {
                var account = leg.getKey().account();
                if (account.equals(AccountId.island(island)) && coin.equals(leg.getKey().currency())) continue;
                if (account.type() != AccountId.Type.PLAYER || !coin.equals(leg.getKey().currency())
                        || leg.getValue() <= 0 || leg.getValue() > remaining) {
                    throw new IllegalStateException("Invalid dividend posting " + tx);
                }
                UUID.fromString(account.ownerKey());
                remaining -= leg.getValue();
            }
            if (remaining != 0) throw new IllegalStateException("Unbalanced dividend " + tx);
        }
    }

    private final SharedDatabaseRegistry.Handle db;
    private final String table;
    private final Map<UUID, Intent> pending = new ConcurrentHashMap<>();

    BankPostings(SharedDatabaseRegistry.Handle db) {
        this.db = db;
        table = db.table("sky_bank_pending");
    }

    String schema() {
        String ordinal = switch (db.pool().dialect()) {
            case SQLITE -> "INTEGER PRIMARY KEY";
            case MARIADB -> "BIGINT AUTO_INCREMENT PRIMARY KEY";
            case POSTGRESQL -> "BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY";
        };
        return "CREATE TABLE " + table + " (posting_order " + ordinal
                + ",tx VARCHAR(36) NOT NULL UNIQUE,island_id VARCHAR(36) NOT NULL,"
                + "actor VARCHAR(36) NOT NULL,coin VARCHAR(64) NOT NULL,kind VARCHAR(16) NOT NULL,"
                + "period BIGINT NOT NULL,amount BIGINT NOT NULL)";
    }

    boolean prepare(UUID tx, UUID island, UUID actor, CurrencyId coin, Kind kind, long amount,
                    BankMember.@Nullable Reservation reservation) {
        long day = reservation == null ? MoneyMath128.utcEpochDay(System.currentTimeMillis()) : reservation.dayEpoch();
        var intent = new Intent(island, actor, coin, kind, day, amount, false);
        Intent existing = pending.putIfAbsent(tx, intent);
        if (existing != null) {
            existing.verifyRequest(tx, island, actor, coin, kind, amount);
            return false;
        }
        try {
            db.pool().writeTransactionVoid(s -> s.update("INSERT INTO " + table
                            + "(tx,island_id,actor,coin,kind,period,amount) VALUES(?,?,?,?,?,?,?)",
                    p -> p.setString(1, tx.toString()).setString(2, island.toString()).setString(3, actor.toString())
                            .setString(4, coin.code()).setString(5, kind.name()).setLong(6, day).setLong(7, amount)));
            return true;
        } catch (RuntimeException failure) {
            pending.remove(tx, intent);
            throw failure;
        }
    }

    boolean pending(UUID tx) { return pending.containsKey(tx); }

    boolean unsettled(UUID island) {
        return pending.values().stream().anyMatch(intent -> intent.island.equals(island));
    }

    boolean pendingExpense(UUID tx, UUID island, UUID actor, CurrencyId coin, long amount) {
        var current = pending.get(tx);
        if (current == null) return false;
        current.verifyRequest(tx, island, actor, coin, Kind.EXPENSE, amount);
        return true;
    }

    List<UUID> load(SqlSession s) {
        return s.queryList("SELECT tx,island_id,actor,coin,kind,period,amount FROM " + table + " ORDER BY posting_order",
                SqlSession.ParamBinder.NONE, r -> {
                    UUID tx = UUID.fromString(r.getString(1));
                    pending.putIfAbsent(tx, new Intent(UUID.fromString(r.getString(2)), UUID.fromString(r.getString(3)),
                            CurrencyId.of(r.getString(4)), Kind.valueOf(r.getString(5)), r.getLong(6), r.getLong(7), true));
                    return tx;
                });
    }

    /** Returns all member keys needed to apply {@code tx}, or {@code null} if {@code tx} is not pending. */
    @Nullable List<BankMemberCache.Key> affectedKeys(UUID tx, @Nullable Committed paid) {
        var intent = pending.get(tx);
        if (intent == null) return null;
        if (paid == null) {
            if (intent.recovered() || (intent.kind() != Kind.EXPENSE && intent.kind() != Kind.WITHDRAW)) {
                return List.of();
            }
            return List.of(new BankMemberCache.Key(intent.island(), intent.actor()));
        }
        if (intent.kind() != Kind.WEIGHTED) {
            return List.of(new BankMemberCache.Key(intent.island(), intent.actor()));
        }
        intent.verify(tx, paid);
        Set<BankMemberCache.Key> keys = new LinkedHashSet<>();
        paid.deltas().forEach((key, share) -> {
            if (share > 0L) keys.add(new BankMemberCache.Key(intent.island(), UUID.fromString(key.account().ownerKey())));
        });
        return List.copyOf(keys);
    }

    void verify(UUID tx, @Nullable Committed paid) {
        if (paid == null) return;
        var intent = pending.get(tx);
        if (intent != null) intent.verify(tx, paid);
    }

    /** Only startup may scan every pending intent. A live retry must never release an in-flight reservation. */
    CompletableFuture<Void> recover(BankBooks books, EconomyLedgerService ledger, @Nullable UUID failedTx) {
        if (failedTx != null) {
            return ledger.flush().thenCompose(ignored -> ledger.durableReceipt(failedTx))
                    .thenCompose(paid -> books.completeAndFlush(failedTx, paid)).thenApply(count -> null);
        }
        return ledger.flush().thenCompose(ignored -> db.pool().readAsync(this::load)).thenCompose(ids -> {
            CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
            for (UUID tx : ids) {
                chain = chain.thenCompose(v -> ledger.durableReceipt(tx).thenCompose(paid -> books.completeAsync(tx, paid)));
            }
            return chain;
        }).thenCompose(v -> books.flush()).thenApply(count -> null);
    }

    boolean apply(UUID tx, @Nullable Committed paid, Function<BankMemberCache.Key, BankMember> members) {
        var intent = pending.get(tx);
        if (intent == null) return false;
        var ownerKey = new BankMemberCache.Key(intent.island(), intent.actor());
        var reservation = new BankMember.Reservation(intent.day(), intent.amount(), intent.kind() == Kind.WITHDRAW);
        boolean expense = intent.kind() == Kind.EXPENSE;
        if (paid == null) {
            if (!intent.recovered() && (expense || intent.kind() == Kind.WITHDRAW)) {
                members.apply(ownerKey).release(reservation);
            }
            return true;
        }
        intent.verify(tx, paid);
        switch (intent.kind()) {
            case DEPOSIT -> members.apply(ownerKey).recordDeposit(intent.amount());
            case EXPENSE, WITHDRAW -> members.apply(ownerKey).charge(tx, reservation, intent.recovered(), expense);
            case WEIGHTED -> paid.deltas().forEach((key, share) -> {
                if (share > 0L) {
                    var target = new BankMemberCache.Key(intent.island(), UUID.fromString(key.account().ownerKey()));
                    members.apply(target).deductContribution(share);
                }
            });
        }
        return true;
    }

    void consume(SqlSession s, Set<UUID> ids) {
        if (!ids.isEmpty()) s.batch("DELETE FROM " + table + " WHERE tx=?", List.copyOf(ids),
                (p, tx) -> p.setString(1, tx.toString()));
    }

    /** Forgets consumed intents and returns the owner keys of live-prepared intents whose pin count must drop. */
    List<BankMemberCache.Key> forget(Set<UUID> ids) {
        List<BankMemberCache.Key> liveOwners = new ArrayList<>();
        for (UUID tx : ids) {
            Intent removed = pending.remove(tx);
            if (removed != null && !removed.recovered()) {
                liveOwners.add(new BankMemberCache.Key(removed.island(), removed.actor()));
            }
        }
        return liveOwners;
    }
}
