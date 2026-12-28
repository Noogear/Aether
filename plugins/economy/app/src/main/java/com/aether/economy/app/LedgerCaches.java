package com.aether.economy.app;

import com.aether.core.db.WriteBehindBatcher;
import com.aether.economy.app.LedgerPersistence.LoadedPref;
import com.aether.economy.app.LedgerPersistence.PersistOp;
import com.aether.economy.app.LedgerPersistence.PrefWrite;
import com.github.benmanes.caffeine.cache.AsyncCache;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.EconomyError;
import com.aether.gameplay.economy.EconomyReportService;
import com.aether.gameplay.economy.TransferResult;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Bounded Caffeine caches for player preferences, name resolution, startup-preloaded idempotency window,
 * and short-TTL asynchronous reports, keeping {@link MemoryBackedLedger} focused on ACID balance transfers.
 */
final class LedgerCaches implements EconomyReportService {

    private static final int IDEMPOTENCY_PRELOAD_LIMIT = 100_000;

    private record BoardKey(CurrencyId currency, int page, int pageSize) {}

    private final LedgerPersistence persistence;
    private final WriteBehindBatcher<PersistOp> batcher;
    private final Set<UUID> startupIds;
    private final AccountStripes stripes;
    private final long issuedPrefix;
    private final AtomicLong issued = new AtomicLong();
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
    private final AsyncCache<BoardKey, List<BalanceRow>> leaderboards = Caffeine.newBuilder().maximumSize(256).expireAfterWrite(Duration.ofSeconds(3)).buildAsync();
    private final AsyncCache<CurrencyId, Long> supplies = Caffeine.newBuilder().maximumSize(64).expireAfterWrite(Duration.ofSeconds(3)).buildAsync();

    LedgerCaches(LedgerPersistence persistence, WriteBehindBatcher<PersistOp> batcher, AccountStripes stripes) {
        this.stripes = stripes;
        issuedPrefix = persistence.unusedPrefix();
        this.persistence = persistence;
        this.batcher = batcher;
        var ids = persistence.recentIds(IDEMPOTENCY_PRELOAD_LIMIT);
        idempotencyWindowComplete = ids.size() < IDEMPOTENCY_PRELOAD_LIMIT;
        startupIds = idempotencyWindowComplete ? Set.copyOf(ids) : Set.of();
    }

    boolean isPayBlocked(UUID playerId) {
        return payBlocked.get(playerId, this::loadBlocked);
    }

    private boolean loadBlocked(UUID id) {
        LoadedPref pref = persistence.loadPlayerPref(id);
        return pref != null && pref.payBlocked();
    }

    boolean togglePayBlocked(UUID playerId, String playerName) {
        return writePref(playerId, playerName, true, isPayBlocked(playerId));
    }

    void recordPlayerName(UUID playerId, String playerName, boolean blocked) {
        if (!playerName.equals(namesByUuid.getIfPresent(playerId))) writePref(playerId, playerName, false, blocked);
    }

    private boolean writePref(UUID playerId, String playerName, boolean toggle, boolean loaded) {
        return payBlocked.asMap().compute(playerId, (id, cached) -> {
            boolean next = (cached == null ? loaded : cached) != toggle;
            batcher.enqueue(new PrefWrite(id, playerName, next, System.currentTimeMillis()));
            cachePlayerName(id, playerName);
            return next;
        });
    }

    @Nullable UUID cachedPlayer(String name) {
        UUID found = uuidsByLowerName.getIfPresent(name.toLowerCase(Locale.ROOT));
        if (found == null) return null;
        String current = namesByUuid.getIfPresent(found);
        return current == null || current.equalsIgnoreCase(name) ? found : null;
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

    private @Nullable TransferResult cachedReceipt(UUID txId) {
        TransferResult.Committed mem = pending.get(txId);
        if (mem == null) mem = idempotency.getIfPresent(txId);
        if (mem != null) {
            return new TransferResult.Committed(mem.txId(), mem.postBalances(), true, mem.deltas());
        }
        return null;
    }

    UUID issueId() { return new UUID(issuedPrefix, issued.incrementAndGet()); }

    TransferResult transact(UUID id, int[] order, Supplier<TransferResult> operation) {
        int stripe = stripes.stripeOf(id);
        while (true) {
            long version = stripes.version(stripe);
            var replay = lookupIdempotency(id);
            if (replay != null) return replay;
            if (id.getMostSignificantBits() == issuedPrefix) {
                return new TransferResult.Rejected(id, EconomyError.IDEMPOTENCY_CONFLICT, "Reserved ledger transaction ID");
            }
            stripes.lockAll(order);
            try {
                // A concurrent commit may have moved from pending through the bounded cache to disk.
                if (version != stripes.version(stripe)) continue;
                return operation.get();
            } finally {
                stripes.unlockAll(order);
            }
        }
    }

    private @Nullable TransferResult lookupIdempotency(UUID txId) {
        var cached = cachedReceipt(txId);
        if (cached != null) return cached;
        if (idempotencyWindowComplete && !startupIds.contains(txId)) return null;
        var loaded = persistence.loadReceipt(txId);
        if (loaded != null) idempotency.put(txId, loaded);
        return loaded;
    }

    void rememberCommitted(UUID txId, TransferResult.Committed committed) {
        pending.put(txId, committed);
        stripes.changed(stripes.stripeOf(txId));
    }

    boolean pending(UUID txId) { return pending.containsKey(txId); }

    void persisted(UUID txId) {
        var value = pending.get(txId);
        if (value != null) {
            idempotency.put(txId, value);
            pending.remove(txId, value);
        }
    }

    private static void validatePageArgs(int page, int pageSize) {
        if (page < 1) throw new IllegalArgumentException("page must be >= 1: " + page);
        if (pageSize < 1 || pageSize > 50) throw new IllegalArgumentException("pageSize must be in [1, 50]: " + pageSize);
    }

    @Override public CompletableFuture<List<LedgerRecord>> accountHistory(AccountId account, HistoryFilter filter, int page, int pageSize) {
        validatePageArgs(page, pageSize);
        return persistence.queryHistory(account, filter, page, pageSize);
    }

    @Override public CompletableFuture<List<IslandBalance>> islandBalances(CurrencyId currency) {
        return persistence.queryIslandBalances(currency);
    }

    @Override public CompletableFuture<List<BalanceRow>> leaderboard(CurrencyId currency, int page, int pageSize) {
        validatePageArgs(page, pageSize);
        BoardKey key = new BoardKey(currency, page, pageSize);
        return leaderboards.get(key, (ignored, executor) ->
                persistence.queryLeaderboard(currency, page, pageSize)).copy();
    }

    @Override public CompletableFuture<Long> netSince(AccountId account, CurrencyId currency, long since) {
        return persistence.queryNetSince(account, currency, since);
    }

    @Override public CompletableFuture<Long> totalSupply(CurrencyId currency) {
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
