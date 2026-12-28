package com.aether.economy.app;

import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.gameplay.economy.TransferResult;
import com.aether.gameplay.economy.TransferResult.BalanceKey;
import com.aether.core.db.DatabasePool;
import com.aether.core.db.SqlSession;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.EconomyReportService;
import com.aether.gameplay.economy.TxChannel;
import it.unimi.dsi.fastutil.objects.Object2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * On-demand SQLite WAL reader, batched writer, persistent idempotency lookup, and async report queries
 * for {@link MemoryBackedLedger} (zero {@code java.sql.*} imports, zero full-table cold preload).
 */
final class LedgerPersistence {

    sealed interface PersistOp permits TransactionWrite, PrefWrite {}

    // The producer transfers ownership of the staged map. A transaction is never split across drains.
    record TransactionWrite(LedgerTransfer transfer, Object2LongMap<BalanceKey> staged,
                            long timestamp) implements PersistOp {}

    record BalanceWrite(AccountId account, CurrencyId currency, long balanceMinor, long updatedAtMs) {}

    record AuditWrite(
            EconomyReportService.TxMeta meta, AccountId account, CurrencyId currency,
            long deltaMinor, long balanceAfter
    ) {}

    record PrefWrite(UUID playerId, String playerName, boolean payBlocked, long updatedAtMs) implements PersistOp {}

    record IdempotencyWrite(UUID txId, long tsMs) {}

    record LoadedPref(UUID playerId, String playerName, boolean payBlocked) {}

    private final DatabasePool pool;
    // One serial writer per SQLite ledger. Keep the token if commit acknowledgement fails.
    private @Nullable String pendingToken;

    LedgerPersistence(DatabasePool pool) {
        this.pool = pool;
    }

    Object2LongMap<CurrencyId> loadBalances(AccountId account) {
        String sql = "SELECT currency_key, balance_minor FROM aethereco_accounts WHERE account_type = ? AND owner_key = ?";
        List<Map.Entry<CurrencyId, Long>> rows = pool.read(session -> session.queryList(
                sql,
                p -> p.setInt(1, account.type().code()).setString(2, account.ownerKey()),
                row -> Map.entry(CurrencyId.of(row.getString(1)), row.getLong(2))
        ));
        Object2LongLinkedOpenHashMap<CurrencyId> map = new Object2LongLinkedOpenHashMap<>(rows.size());
        for (var entry : rows) {
            map.put(entry.getKey(), entry.getValue().longValue());
        }
        return map;
    }

    @Nullable LoadedPref loadPlayerPref(UUID playerId) {
        String sql = "SELECT player_uuid, player_name, pay_blocked FROM aethereco_player_prefs WHERE player_uuid = ?";
        return pool.read(session -> session.queryOne(
                sql,
                p -> p.setString(1, playerId.toString()),
                row -> new LoadedPref(UUID.fromString(row.getString(1)), row.getString(2), row.getInt(3) != 0)
        ));
    }

    @Nullable UUID findPlayerByLowerName(String lowerName) {
        String sql = "SELECT player_uuid FROM aethereco_player_prefs WHERE LOWER(player_name) = ? LIMIT 1";
        return pool.read(session -> session.queryOne(
                sql,
                p -> p.setString(1, lowerName),
                row -> UUID.fromString(row.getString(1))
        ));
    }

    TransferResult.@Nullable Committed loadReceipt(UUID id) {
        String sql = """
                SELECT l.account_type, l.owner_key, l.currency_key, l.delta_minor, l.balance_after
                FROM aethereco_tx_idempotency t LEFT JOIN aethereco_ledger l ON l.tx_id=t.tx_id
                WHERE t.tx_id=? ORDER BY l.seq_id
                """;
        var balances = new Object2LongLinkedOpenHashMap<BalanceKey>();
        var deltas = new Object2LongLinkedOpenHashMap<BalanceKey>();
        pool.read(session -> session.queryList(sql, p -> p.setString(1, id.toString()), row -> {
            String owner = row.getString(2);
            if (owner == null) throw new IllegalStateException("Missing ledger legs for receipt " + id);
            var key = new BalanceKey(new AccountId(AccountId.Type.fromCode(row.getInt(1)), owner),
                    CurrencyId.of(row.getString(3)));
            balances.put(key, row.getLong(5));
            deltas.addTo(key, row.getLong(4));
            return key;
        }));
        return balances.isEmpty() ? null : new TransferResult.Committed(id, balances, true, deltas);
    }

    // One SQLite writer owns this namespace. Check its entire UUID range once, outside every account lock.
    long unusedPrefix() {
        while (true) {
            long prefix = UUID.randomUUID().getMostSignificantBits();
            var found = pool.read(s -> s.queryOne("SELECT tx_id FROM aethereco_tx_idempotency WHERE tx_id BETWEEN ? AND ? LIMIT 1",
                    p -> p.setString(1, new UUID(prefix, 0L).toString()).setString(2, new UUID(prefix, -1L).toString()),
                    row -> row.getString(1)));
            if (found == null) return prefix;
        }
    }

    List<UUID> recentIds(int limit) {
        return pool.read(session -> session.queryList(
                "SELECT tx_id FROM aethereco_tx_idempotency ORDER BY ts_ms DESC LIMIT ?",
                p -> p.setInt(1, limit), row -> UUID.fromString(row.getString(1))));
    }

    void flushBatch(List<PersistOp> ops) {
        List<BalanceWrite> balOps = new ArrayList<>();
        List<AuditWrite> auditOps = new ArrayList<>();
        List<PrefWrite> prefOps = new ArrayList<>();
        List<IdempotencyWrite> idemOps = new ArrayList<>();
        for (PersistOp op : ops) {
            switch (op) {
                case PrefWrite p -> prefOps.add(p);
                case TransactionWrite tx -> expand(tx, balOps, auditOps, idemOps);
            }
        }
        if (pendingToken == null) pendingToken = UUID.randomUUID().toString();
        String token = pendingToken;
        pool.writeTransactionVoid(session -> {
            if (claimFlush(session, token)) writeGroupedOps(session, balOps, auditOps, prefOps, idemOps);
        });
        pendingToken = null;
    }

    CompletableFuture<List<EconomyReportService.IslandBalance>> queryIslandBalances(CurrencyId currency) {
        String sql = """
                SELECT owner_key, balance_minor FROM aethereco_accounts
                WHERE account_type = ? AND currency_key = ? AND balance_minor > 0
                ORDER BY balance_minor DESC, owner_key ASC
                """;
        return pool.readAsync(session -> session.queryList(sql,
                p -> p.setInt(1, AccountId.Type.ISLAND.code()).setString(2, currency.code()),
                row -> new EconomyReportService.IslandBalance(UUID.fromString(row.getString(1)), row.getLong(2))));
    }

    CompletableFuture<List<EconomyReportService.BalanceRow>> queryLeaderboard(CurrencyId currency, int page, int pageSize) {
        long offset = (long) (page - 1) * pageSize;
        String sql = """
                SELECT a.owner_key, p.player_name, a.balance_minor
                FROM aethereco_accounts a
                LEFT JOIN aethereco_player_prefs p ON p.player_uuid = a.owner_key
                WHERE a.account_type = ? AND a.currency_key = ?
                ORDER BY a.balance_minor DESC
                LIMIT ? OFFSET ?
                """;
        return pool.readAsync(session -> session.queryList(
                sql,
                p -> p.setInt(1, AccountId.Type.PLAYER.code()).setString(2, currency.code()).setInt(3, pageSize).setLong(4, offset),
                row -> new EconomyReportService.BalanceRow(UUID.fromString(row.getString(1)), row.nullableString(2), row.getLong(3))
        ));
    }

    CompletableFuture<List<EconomyReportService.LedgerRecord>> queryHistory(
            AccountId account, EconomyReportService.HistoryFilter filter, int page, int pageSize
    ) {
        long offset = (long) (page - 1) * pageSize;
        String direction = switch (filter.direction()) {
            case ANY -> "";
            case CREDIT -> " AND delta_minor > 0";
            case DEBIT -> " AND delta_minor < 0";
        };
        String channels = filter.channels().isEmpty() ? "" :
                " AND channel IN (" + String.join(",", java.util.Collections.nCopies(filter.channels().size(), "?")) + ")";
        String sql = """
                SELECT seq_id, tx_id, ts_ms, channel, account_type, owner_key, currency_key,
                       delta_minor, balance_after, actor_uuid, note
                FROM aethereco_ledger
                WHERE account_type = ? AND owner_key = ?
                """ + direction + (filter.actor() == null ? "" : " AND actor_uuid = ?") + channels
                + " ORDER BY ts_ms DESC, seq_id DESC LIMIT ? OFFSET ?";
        return pool.readAsync(session -> session.queryList(
                sql, p -> {
                    p.setInt(1, account.type().code()).setString(2, account.ownerKey());
                    int index = 3;
                    if (filter.actor() != null) p.setString(index++, filter.actor().toString());
                    for (var channel : filter.channels()) p.setInt(index++, channel.code());
                    p.setInt(index, pageSize).setLong(index + 1, offset);
                },
                row -> {
                    String rawActor = row.nullableString(10);
                    EconomyReportService.TxMeta meta = new EconomyReportService.TxMeta(
                            UUID.fromString(row.getString(2)), row.getLong(3),
                            TxChannel.fromCode(row.getInt(4)),
                            rawActor != null ? UUID.fromString(rawActor) : null, row.getString(11)
                    );
                    return new EconomyReportService.LedgerRecord(
                            row.getLong(1), meta,
                            new AccountId(AccountId.Type.fromCode(row.getInt(5)), row.getString(6)),
                            CurrencyId.of(row.getString(7)), row.getLong(8), row.getLong(9)
                    );
                }
        ));
    }

    CompletableFuture<Long> queryNetSince(AccountId account, CurrencyId currency, long since) {
        String sql = "SELECT COALESCE(SUM(delta_minor),0) FROM aethereco_ledger "
                + "WHERE account_type=? AND owner_key=? AND currency_key=? AND ts_ms>=?";
        return pool.readAsync(s -> Objects.requireNonNull(s.queryOne(sql, p -> p.setInt(1, account.type().code())
                .setString(2, account.ownerKey()).setString(3, currency.code()).setLong(4, since), r -> r.getLong(1))));
    }

    CompletableFuture<Long> queryTotalSupply(CurrencyId currency) {
        String sql = "SELECT COALESCE(SUM(balance_minor), 0) FROM aethereco_accounts WHERE account_type != ? AND currency_key = ?";
        return pool.readAsync(session -> {
            Long total = session.queryOne(
                    sql,
                    p -> p.setInt(1, AccountId.Type.SYSTEM.code()).setString(2, currency.code()),
                    row -> row.getLong(1)
            );
            return Objects.requireNonNull(total, "COALESCE(SUM(...), 0) returned null");
        });
    }

    private static void writeGroupedOps(
            SqlSession session,
            List<BalanceWrite> balOps,
            List<AuditWrite> auditOps,
            List<PrefWrite> prefOps,
            List<IdempotencyWrite> idemOps
    ) {
        session.batch(EconomySchema.UPSERT_ACCOUNT_SQL, balOps, (p, item) -> p
                .setInt(1, item.account().type().code()).setString(2, item.account().ownerKey())
                .setString(3, item.currency().code()).setLong(4, item.balanceMinor()).setLong(5, item.updatedAtMs()));
        session.batch(EconomySchema.INSERT_LEDGER_SQL, auditOps, (p, item) -> {
            EconomyReportService.TxMeta meta = item.meta();
            p.setString(1, meta.txId().toString()).setLong(2, meta.timestampMs()).setInt(3, meta.channel().code())
                    .setInt(4, item.account().type().code()).setString(5, item.account().ownerKey())
                    .setString(6, item.currency().code()).setLong(7, item.deltaMinor()).setLong(8, item.balanceAfter())
                    .setString(9, meta.actorId() != null ? meta.actorId().toString() : null).setString(10, meta.note());
        });
        session.batch(EconomySchema.UPSERT_PLAYER_PREF_SQL, prefOps, (p, item) -> p
                .setString(1, item.playerId().toString()).setString(2, item.playerName())
                .setInt(3, item.payBlocked() ? 1 : 0).setLong(4, item.updatedAtMs()));
        session.batch(EconomySchema.INSERT_IDEMPOTENCY_SQL, idemOps, (p, item) -> p
                .setString(1, item.txId().toString()).setLong(2, item.tsMs()));
    }

    static boolean claimFlush(SqlSession session, String token) {
        return session.update("""
                INSERT INTO aethereco_flush (slot,token) VALUES (1,?)
                ON CONFLICT(slot) DO UPDATE SET token=excluded.token WHERE token<>excluded.token
                """, p -> p.setString(1, token)) == 1;
    }

    private static void expand(TransactionWrite tx, List<BalanceWrite> balances, List<AuditWrite> audit,
                               List<IdempotencyWrite> receipts) {
        var transfer = tx.transfer();
        var meta = new EconomyReportService.TxMeta(transfer.txId(), tx.timestamp(), transfer.channel(),
                transfer.actorId(), transfer.note());
        for (var entry : tx.staged().object2LongEntrySet()) {
            var key = entry.getKey();
            balances.add(new BalanceWrite(key.account(), key.currency(), entry.getLongValue(), tx.timestamp()));
        }
        for (var leg : transfer.legs()) {
            long after = tx.staged().getLong(new BalanceKey(leg.account(), leg.currency()));
            audit.add(new AuditWrite(meta, leg.account(), leg.currency(), leg.deltaMinor(), after));
        }
        receipts.add(new IdempotencyWrite(transfer.txId(), tx.timestamp()));
    }
}
