package com.aether.gameplay.economy;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Asynchronous read-only economy reporting SPI (leaderboards, player audit history, total supply).
 */
public interface EconomyReportService {

    /** Positive persisted island balances, ordered by balance and then stable island ID. */
    record IslandBalance(UUID island, long balanceMinor) {}

    CompletableFuture<List<IslandBalance>> islandBalances(CurrencyId currency);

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
        return accountHistory(AccountId.player(playerId), HistoryFilter.ALL, page, pageSize);
    }

    /** Direction is relative to the queried account. */
    enum Direction { ANY, CREDIT, DEBIT }

    /** Predicates apply before pagination. An empty channel set accepts all channels. */
    record HistoryFilter(Direction direction, @Nullable UUID actor, Set<TxChannel> channels) {
        public static final HistoryFilter ALL = new HistoryFilter(Direction.ANY, null, Set.of());

        public HistoryFilter {
            Objects.requireNonNull(direction);
            channels = Set.copyOf(channels);
        }
    }

    CompletableFuture<List<LedgerRecord>> accountHistory(AccountId account, HistoryFilter filter, int page, int pageSize);

    /** Net posted delta for one currency, from the inclusive epoch-millisecond cutoff. */
    CompletableFuture<Long> netSince(AccountId account, CurrencyId currency, long since);

    CompletableFuture<Long> totalSupply(CurrencyId currency);
}
