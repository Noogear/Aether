package com.aether.economy.app;

import com.aether.core.db.WriteBehindBatcher;
import com.aether.economy.app.LedgerPersistence.LoadedPref;
import com.aether.economy.app.LedgerPersistence.PersistOp;
import com.aether.economy.app.LedgerPersistence.PrefWrite;
import com.github.benmanes.caffeine.cache.AsyncCache;
import java.util.Set;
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

    private record BoardKey(CurrencyId currency, int page, int pageSize) {}

    private final LedgerPersistence persistence;
    private final WriteBehindBatcher<PersistOp> batcher;
    private final Set<UUID> startupIds;
    private volatile boolean idempotencyWindowComplete;
    private final Map<UUID, TransferResult.Committed> pending = new java.util.concurrent.ConcurrentHashMap<>();

    private final Cache<UUID, String> namesByUuid = Caffeine.newBuilder().maximumSize(50_000).expireAfterAccess(Duration.ofHours(6)).build();
    private final Cache<String, UUID> uuidsByLowerName = Caffeine.newBuilder().maximumSize(50_000).expireAfterAccess(Duration.ofHours(6)).build();
    private final Cache<UUID, Boolean> payBlocked = Caffeine.newBuilder().maximumSize(50_000).expireAfterAccess(Duration.ofHours(6)).build();
    private final Cache<UUID, TransferResult.Committed> idempotency = Caffeine.newBuilder()
            .maximumSize(IDEMPOTENCY_PRELOAD_LIMIT)
            .evictionListener((key, value, cause) -> {
                if (cause.wasEvicted()) {
                    idempotencyWindowComplete = false;
                }
            }).build();
    private final AsyncCache<BoardKey, List<EconomyReportService.BalanceRow>> leaderboards = Caffeine.newBuilder().maximumSize(256).expireAfterWrite(Duration.ofSeconds(3)).buildAsync();
    private final AsyncCache<CurrencyId, Long> supplies = Caffeine.newBuilder().maximumSize(64).expireAfterWrite(Duration.ofSeconds(3)).buildAsync();

    LedgerCaches(LedgerPersistence persistence, WriteBehindBatcher<PersistOp> batcher) {
        this.persistence = persistence;
        this.batcher = batcher;
        var ids = persistence.recentIds(IDEMPOTENCY_PRELOAD_LIMIT);
        idempotencyWindowComplete = ids.size() < IDEMPOTENCY_PRELOAD_LIMIT;
        startupIds = idempotencyWindowComplete ? Set.copyOf(ids) : Set.of();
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
        UUID found = uuidsByLowerName.get(lower, persistence::findPlayerByLowerName);
        if (found == null) return null;
        String current = namesByUuid.getIfPresent(found);
        if (current == null || current.equalsIgnoreCase(playerName)) return found;
        uuidsByLowerName.asMap().remove(lower, found);
        return null;
    }

    @Nullable TransferResult lookupIdempotency(UUID txId) {
        TransferResult.Committed mem = pending.get(txId);
        if (mem == null) mem = idempotency.getIfPresent(txId);
        if (mem != null) {
            return new TransferResult.Committed(mem.txId(), mem.postBalances(), true, mem.deltas());
        }
        if (idempotencyWindowComplete && !startupIds.contains(txId)) return null;
        return idempotency.get(txId, persistence::loadReceipt);
    }

    void rememberCommitted(UUID txId, TransferResult.Committed committed) {
        pending.put(txId, committed);
    }

    boolean pending(UUID txId) { return pending.containsKey(txId); }

    void persisted(UUID txId) {
        var value = pending.get(txId);
        if (value != null) {
            idempotency.put(txId, value);
            pending.remove(txId, value);
        }
    }

    CompletableFuture<List<EconomyReportService.BalanceRow>> leaderboard(CurrencyId currency, int page, int pageSize) {
        BoardKey key = new BoardKey(currency, page, pageSize);
        return leaderboards.get(key, (ignored, executor) ->
                persistence.queryLeaderboard(currency, page, pageSize)).copy();
    }

    CompletableFuture<Long> totalSupply(CurrencyId currency) {
        return supplies.get(currency, (key, executor) -> persistence.queryTotalSupply(key)).copy();
    }

    private void cachePlayerName(UUID playerId, String playerName) {
        String old = namesByUuid.asMap().put(playerId, playerName);
        if (old != null && !old.equalsIgnoreCase(playerName)) {
            uuidsByLowerName.asMap().remove(old.toLowerCase(Locale.ROOT), playerId);
        }
        uuidsByLowerName.put(playerName.toLowerCase(Locale.ROOT), playerId);
    }
}
