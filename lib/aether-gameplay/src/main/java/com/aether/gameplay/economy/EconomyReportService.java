package com.aether.gameplay.economy;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Asynchronous read-only economy reporting SPI (leaderboards, player audit history, total supply).
 */
public interface EconomyReportService {

    record BalanceRow(UUID playerId, @Nullable String playerName, long balanceMinor) {}

    record TxMeta(UUID txId, long timestampMs, TxChannel channel, @Nullable UUID actorId, String note) {}

    record LedgerRecord(
            long seqId,
            TxMeta meta,
            AccountId account,
            CurrencyId currency,
            long deltaMinor,
            long balanceAfterMinor
    ) {}

    CompletableFuture<List<BalanceRow>> leaderboard(CurrencyId currency, int page, int pageSize);

    default CompletableFuture<List<LedgerRecord>> playerHistory(UUID playerId, int page, int pageSize) {
        return accountHistory(AccountId.player(playerId), page, pageSize);
    }

    CompletableFuture<List<LedgerRecord>> accountHistory(AccountId account, int page, int pageSize);

    CompletableFuture<Long> totalSupply(CurrencyId currency);
}
