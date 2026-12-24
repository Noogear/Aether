package com.aether.economy.app;

import com.aether.core.db.WriteBehindBatcher;
import com.aether.economy.app.LedgerPersistence.LoadedPref;
import com.aether.economy.app.LedgerPersistence.PersistOp;
import com.aether.economy.app.LedgerPersistence.PrefWrite;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.EconomyReportService;
import com.aether.gameplay.economy.TransferResult;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Bounded Caffeine caches for player preferences, name resolution, startup-preloaded idempotency window,
 * and short-TTL asynchronous reports, keeping {@link MemoryBackedLedger} focused on ACID balance transfers.
 */
final class LedgerCaches {

    private static final int IDEMPOTENCY_PRELOAD_LIMIT = 100_000;
    private static final long IDEMPOTENCY_WINDOW_MS = Duration.ofHours(6).toMillis();

    private record BoardKey(CurrencyId currency, int page, int pageSize) {}

    private final LedgerPersistence persistence;
    private final WriteBehindBatcher<PersistOp> batcher;
    private volatile boolean idempotencyWindowComplete;
    private final Map<UUID, TransferResult.Committed> pending = new java.util.concurrent.ConcurrentHashMap<>();

    private final Cache<UUID, String> namesByUuid = Caffeine.newBuilder().maximumSize(50_000).expireAfterAccess(Duration.ofHours(6)).build();
    private final Cache<String, UUID> uuidsByLowerName = Caffeine.newBuilder().maximumSize(50_000).expireAfterAccess(Duration.ofHours(6)).build();
    private final Cache<UUID, Boolean> payBlocked = Caffeine.newBuilder().maximumSize(50_000).expireAfterAccess(Duration.ofHours(6)).build();
    private final Cache<UUID, TransferResult> idempotency = Caffeine.newBuilder()
            .maximumSize(IDEMPOTENCY_PRELOAD_LIMIT).expireAfterWrite(Duration.ofHours(6))
            .evictionListener((key, value, cause) -> {
                if (cause == com.github.benmanes.caffeine.cache.RemovalCause.SIZE
                        || cause == com.github.benmanes.caffeine.cache.RemovalCause.EXPIRED) {
                    idempotencyWindowComplete = false;
                }
            }).build();
    private final Cache<BoardKey, List<EconomyReportService.BalanceRow>> leaderboards = Caffeine.newBuilder().maximumSize(256).expireAfterWrite(Duration.ofSeconds(3)).build();
    private final Cache<CurrencyId, Long> supplies = Caffeine.newBuilder().maximumSize(64).expireAfterWrite(Duration.ofSeconds(3)).build();

    LedgerCaches(LedgerPersistence persistence, WriteBehindBatcher<PersistOp> batcher) {
        this.persistence = persistence;
        this.batcher = batcher;
        this.idempotencyWindowComplete = preloadRecentIdempotency();
    }

    void cachePref(UUID playerId, boolean blocked) {
        payBlocked.asMap().putIfAbsent(playerId, blocked);
    }

    boolean isPayBlocked(UUID playerId) {
        return payBlocked.get(playerId, this::loadBlocked);
    }

    private boolean loadBlocked(UUID id) {
        LoadedPref pref = persistence.loadPlayerPref(id);
        return pref != null && pref.payBlocked();
    }

    boolean togglePayBlocked(UUID playerId, String playerName) {
        return writePref(playerId, playerName, true);
    }

    void recordPlayerName(UUID playerId, String playerName) {
        if (!playerName.equals(namesByUuid.getIfPresent(playerId))) writePref(playerId, playerName, false);
    }

    private boolean writePref(UUID playerId, String playerName, boolean toggle) {
        return payBlocked.asMap().compute(playerId, (id, cached) -> {
            boolean previous = cached == null ? loadBlocked(id) : cached;
            boolean next = previous != toggle;
            batcher.enqueue(new PrefWrite(id, playerName, next, System.currentTimeMillis()));
            cachePlayerName(id, playerName);
            return next;
        });
    }

    @Nullable UUID findPlayerByName(String playerName) {
        String lower = playerName.toLowerCase(Locale.ROOT);
        UUID cached = uuidsByLowerName.getIfPresent(lower);
        if (cached != null) return cached;
        UUID fromDb = persistence.findPlayerByLowerName(lower);
        if (fromDb != null) uuidsByLowerName.put(lower, fromDb);
        return fromDb;
    }

    @Nullable TransferResult lookupIdempotency(UUID txId) {
        TransferResult mem = pending.get(txId);
        if (mem == null) mem = idempotency.getIfPresent(txId);
        if (mem instanceof TransferResult.Committed ok) {
            return new TransferResult.Committed(ok.txId(), ok.postBalances(), true);
        }
        if (mem != null || idempotencyWindowComplete) return mem;
        Map<AccountId, Long> persisted = persistence.loadIdempotentPostBalances(txId);
        if (persisted == null) return null;
        TransferResult.Committed replayed = new TransferResult.Committed(txId, persisted, true);
        idempotency.put(txId, replayed);
        return replayed;
    }

    void rememberCommitted(UUID txId, TransferResult.Committed committed) {
        pending.put(txId, committed);
    }

    void persisted(UUID txId) {
        var value = pending.get(txId);
        if (value != null) {
            idempotency.put(txId, value);
            pending.remove(txId, value);
        }
    }

    CompletableFuture<List<EconomyReportService.BalanceRow>> leaderboard(CurrencyId currency, int page, int pageSize) {
        BoardKey key = new BoardKey(currency, page, pageSize);
        List<EconomyReportService.BalanceRow> cached = leaderboards.getIfPresent(key);
        if (cached != null) return CompletableFuture.completedFuture(cached);
        return persistence.queryLeaderboard(currency, page, pageSize).thenApply(rows -> {
            leaderboards.put(key, rows);
            return rows;
        });
    }

    CompletableFuture<Long> totalSupply(CurrencyId currency) {
        Long cached = supplies.getIfPresent(currency);
        if (cached != null) return CompletableFuture.completedFuture(cached);
        return persistence.queryTotalSupply(currency).thenApply(total -> {
            supplies.put(currency, total);
            return total;
        });
    }

    private boolean preloadRecentIdempotency() {
        long sinceMs = System.currentTimeMillis() - IDEMPOTENCY_WINDOW_MS;
        Map<UUID, Map<AccountId, Long>> recent = persistence.loadRecentIdempotency(sinceMs, IDEMPOTENCY_PRELOAD_LIMIT);
        for (var entry : recent.entrySet()) {
            idempotency.put(entry.getKey(), new TransferResult.Committed(entry.getKey(), entry.getValue(), false));
        }
        return recent.size() < IDEMPOTENCY_PRELOAD_LIMIT;
    }

    private void cachePlayerName(UUID playerId, String playerName) {
        namesByUuid.put(playerId, playerName);
        uuidsByLowerName.put(playerName.toLowerCase(Locale.ROOT), playerId);
    }
}
