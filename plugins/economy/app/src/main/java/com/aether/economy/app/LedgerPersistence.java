package com.aether.economy.app;

import com.aether.economy.app.LedgerPersistence.AuditWrite;
import com.aether.economy.app.LedgerPersistence.BalanceWrite;
import com.aether.economy.app.LedgerPersistence.IdempotencyWrite;
import com.aether.economy.app.LedgerPersistence.LoadedPref;
import com.aether.economy.app.LedgerPersistence.PersistOp;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.gameplay.economy.TransferResult;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * On-demand SQLite WAL reader, batched writer, persistent idempotency lookup, and async report queries
 * for {@link MemoryBackedLedger} (zero {@code java.sql.*} imports, zero full-table cold preload).
 */
final class LedgerPersistence {

    sealed interface PersistOp permits TransactionWrite, PrefWrite {}

    record BalanceKey(AccountId account, CurrencyId currency) {}

    // The producer transfers ownership of the staged map. A transaction is never split across drains.
    record TransactionWrite(LedgerTransfer transfer, Object2LongMap<BalanceKey> staged,
                            TransferResult.Committed result, long timestamp) implements PersistOp {}

    record BalanceWrite(AccountId account, CurrencyId currency, long balanceMinor, long updatedAtMs) {}

    record AuditWrite(
            EconomyReportService.TxMeta meta, AccountId account, CurrencyId currency,
            long deltaMinor, long balanceAfter
    ) {}

    record PrefWrite(UUID playerId, String playerName, boolean payBlocked, long updatedAtMs) implements PersistOp {}

    record IdempotencyWrite(UUID txId, Map<AccountId, Long> postBalances, long tsMs) {}

    record LoadedPref(UUID playerId, String playerName, boolean payBlocked) {}

    private final DatabasePool pool;
    // One serial writer per SQLite ledger. Keep the token if commit acknowledgement fails.
    private @Nullable String pendingToken;

    LedgerPersistence(DatabasePool pool) {
        this.pool = pool;
    }

    @Nullable Long loadAccountBalance(AccountId account, CurrencyId currency) {
        String sql = "SELECT balance_minor FROM aethereco_accounts WHERE account_type = ? AND owner_key = ? AND currency_key = ?";
        return pool.read(session -> session.queryOne(
                sql,
                p -> p.setInt(1, account.type().code()).setString(2, account.ownerKey()).setString(3, currency.code()),
                row -> row.getLong(1)
        ));
    }

    Object2LongMap<CurrencyId> loadPlayerBalances(UUID playerId) {
        String sql = "SELECT currency_key, balance_minor FROM aethereco_accounts WHERE account_type = ? AND owner_key = ?";
        List<Map.Entry<CurrencyId, Long>> rows = pool.read(session -> session.queryList(
                sql,
                p -> p.setInt(1, AccountId.Type.PLAYER.code()).setString(2, playerId.toString()),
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
                p -> p.setString(1, lowerName.toLowerCase(Locale.ROOT)),
                row -> UUID.fromString(row.getString(1))
        ));
    }

    @Nullable Map<AccountId, Long> loadIdempotentPostBalances(UUID txId) {
        String sql = "SELECT post_balances FROM aethereco_tx_idempotency WHERE tx_id = ?";
        String encoded = pool.read(session -> session.queryOne(
                sql,
                p -> p.setString(1, txId.toString()),
                row -> row.getString(1)
        ));
        return encoded != null ? decodePostBalances(encoded) : null;
    }

    Map<UUID, Map<AccountId, Long>> loadRecentIdempotency(long sinceMs, int limit) {
        String sql = "SELECT tx_id, post_balances FROM aethereco_tx_idempotency WHERE ts_ms >= ? ORDER BY ts_ms DESC LIMIT ?";
        List<Map.Entry<UUID, Map<AccountId, Long>>> rows = pool.read(session -> session.queryList(
                sql,
                p -> p.setLong(1, sinceMs).setInt(2, limit),
                row -> Map.entry(UUID.fromString(row.getString(1)), decodePostBalances(row.getString(2)))
        ));
        Map<UUID, Map<AccountId, Long>> map = new LinkedHashMap<>(rows.size());
        for (var entry : rows) {
            map.put(entry.getKey(), entry.getValue());
        }
        return map;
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

    CompletableFuture<List<EconomyReportService.BalanceRow>> queryLeaderboard(CurrencyId currency, int page, int pageSize) {
        int safeSize = Math.max(1, Math.min(pageSize, 50));
        int offset = Math.max(0, page - 1) * safeSize;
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
                p -> p.setInt(1, AccountId.Type.PLAYER.code()).setString(2, currency.code()).setInt(3, safeSize).setInt(4, offset),
                row -> new EconomyReportService.BalanceRow(UUID.fromString(row.getString(1)), row.nullableString(2), row.getLong(3))
        ));
    }

    CompletableFuture<List<EconomyReportService.LedgerRecord>> queryHistory(UUID playerId, int page, int pageSize) {
        int safeSize = Math.max(1, Math.min(pageSize, 50));
        int offset = Math.max(0, page - 1) * safeSize;
        String sql = """
                SELECT seq_id, tx_id, ts_ms, channel, account_type, owner_key, currency_key,
                       delta_minor, balance_after, actor_uuid, note
                FROM aethereco_ledger
                WHERE account_type = ? AND owner_key = ?
                ORDER BY ts_ms DESC, seq_id DESC
                LIMIT ? OFFSET ?
                """;
        return pool.readAsync(session -> session.queryList(
                sql,
                p -> p.setInt(1, AccountId.Type.PLAYER.code()).setString(2, playerId.toString()).setInt(3, safeSize).setInt(4, offset),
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

    CompletableFuture<Long> queryTotalSupply(CurrencyId currency) {
        String sql = "SELECT COALESCE(SUM(balance_minor), 0) FROM aethereco_accounts WHERE account_type != ? AND currency_key = ?";
        return pool.readAsync(session -> {
            Long total = session.queryOne(
                    sql,
                    p -> p.setInt(1, AccountId.Type.SYSTEM.code()).setString(2, currency.code()),
                    row -> row.getLong(1)
            );
            return total != null ? total : 0L;
        });
    }

    private static void writeGroupedOps(
            SqlSession session,
            List<BalanceWrite> balOps,
            List<AuditWrite> auditOps,
            List<PrefWrite> prefOps,
            List<IdempotencyWrite> idemOps
    ) {
        session.batch(EconomyMigrations.UPSERT_ACCOUNT_SQL, balOps, (p, item) -> p
                .setInt(1, item.account().type().code()).setString(2, item.account().ownerKey())
                .setString(3, item.currency().code()).setLong(4, item.balanceMinor()).setLong(5, item.updatedAtMs()));
        session.batch(EconomyMigrations.INSERT_LEDGER_SQL, auditOps, (p, item) -> {
            EconomyReportService.TxMeta meta = item.meta();
            p.setString(1, meta.txId().toString()).setLong(2, meta.timestampMs()).setInt(3, meta.channel().code())
                    .setInt(4, item.account().type().code()).setString(5, item.account().ownerKey())
                    .setString(6, item.currency().code()).setLong(7, item.deltaMinor()).setLong(8, item.balanceAfter())
                    .setString(9, meta.actorId() != null ? meta.actorId().toString() : null).setString(10, meta.note());
        });
        session.batch(EconomyMigrations.UPSERT_PLAYER_PREF_SQL, prefOps, (p, item) -> p
                .setString(1, item.playerId().toString()).setString(2, item.playerName())
                .setInt(3, item.payBlocked() ? 1 : 0).setLong(4, item.updatedAtMs()));
        session.batch(EconomyMigrations.INSERT_IDEMPOTENCY_SQL, idemOps, (p, item) -> p
                .setString(1, item.txId().toString()).setString(2, encodePostBalances(item.postBalances()))
                .setLong(3, item.tsMs()));
    }

    private static String encodePostBalances(Map<AccountId, Long> postBalances) {
        StringBuilder sb = new StringBuilder();
        for (var entry : postBalances.entrySet()) {
            if (!sb.isEmpty()) sb.append(';');
            sb.append(entry.getKey().type().code()).append('|')
                    .append(entry.getKey().ownerKey()).append('=')
                    .append(entry.getValue());
        }
        return sb.toString();
    }

    private static Map<AccountId, Long> decodePostBalances(String encoded) {
        if (encoded.isEmpty()) return Map.of();
        Object2LongLinkedOpenHashMap<AccountId> out = new Object2LongLinkedOpenHashMap<>();
        int start = 0;
        while (start < encoded.length()) {
            int sep = encoded.indexOf(';', start);
            String token = sep < 0 ? encoded.substring(start) : encoded.substring(start, sep);
            int pipe = token.indexOf('|');
            int eq = token.indexOf('=');
            if (pipe > 0 && eq > pipe) {
                AccountId.Type type = AccountId.Type.fromCode(Integer.parseInt(token.substring(0, pipe)));
                String owner = token.substring(pipe + 1, eq);
                long balance = Long.parseLong(token.substring(eq + 1));
                out.put(new AccountId(type, owner), balance);
            }
            if (sep < 0) break;
            start = sep + 1;
        }
        return out;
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
        receipts.add(new IdempotencyWrite(transfer.txId(), tx.result().postBalances(), tx.timestamp()));
    }
}
