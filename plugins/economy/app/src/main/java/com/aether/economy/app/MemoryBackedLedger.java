package com.aether.economy.app;

import com.aether.core.db.DatabasePool;
import com.aether.core.db.WriteBehindBatcher;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.economy.app.LedgerPersistence.AuditWrite;
import com.aether.economy.app.LedgerPersistence.BalanceWrite;
import com.aether.economy.app.LedgerPersistence.IdempotencyWrite;
import com.aether.economy.app.LedgerPersistence.LoadedPref;
import com.aether.economy.app.LedgerPersistence.PersistOp;
import com.aether.economy.app.LedgerPersistence.PrefWrite;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.CurrencyRegistry;
import com.aether.gameplay.economy.CurrencySpec;
import com.aether.gameplay.economy.EconomyError;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.EconomyReportService;
import com.aether.gameplay.economy.LedgerRoutingPolicy;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.gameplay.economy.TransferResult;
import com.aether.gameplay.economy.TxChannel;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Striped-lock ACID multi-currency ledger with tiered caching:
 * online players stay hot in memory while offline accounts load lazily into a bounded Caffeine LRU.
 * Supports durable cross-restart idempotency, periodic write-behind batching, and cached reports.
 */
final class MemoryBackedLedger implements EconomyLedgerService, EconomyReportService, AutoCloseable {

    private record BalanceKey(AccountId account, CurrencyId currency) {}
    private record BoardKey(CurrencyId currency, int page, int pageSize) {}

    private final Supplier<CurrencyRegistry> currencySupplier;
    private final LedgerPersistence persistence;
    private final WriteBehindBatcher<PersistOp> batcher;
    private final AccountStripes stripes = new AccountStripes();
    private final AtomicReference<@Nullable LedgerRoutingPolicy> routingPolicy = new AtomicReference<>();

    private final Set<UUID> onlinePlayers = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<BalanceKey, Long> onlineBalances = new ConcurrentHashMap<>();
    private final Cache<BalanceKey, Long> coldBalances = Caffeine.newBuilder()
            .maximumSize(50_000).expireAfterAccess(Duration.ofMinutes(30)).build();
    private final Cache<UUID, String> namesByUuid = Caffeine.newBuilder()
            .maximumSize(50_000).expireAfterAccess(Duration.ofHours(6)).build();
    private final Cache<String, UUID> uuidsByLowerName = Caffeine.newBuilder()
            .maximumSize(50_000).expireAfterAccess(Duration.ofHours(6)).build();
    private final Cache<UUID, Boolean> payBlocked = Caffeine.newBuilder()
            .maximumSize(50_000).expireAfterAccess(Duration.ofHours(6)).build();
    private final Cache<UUID, TransferResult> idempotencyCache = Caffeine.newBuilder()
            .maximumSize(100_000).expireAfterWrite(Duration.ofHours(6)).build();
    private final Cache<BoardKey, List<BalanceRow>> leaderboardCache = Caffeine.newBuilder()
            .maximumSize(256).expireAfterWrite(Duration.ofSeconds(3)).build();
    private final Cache<CurrencyId, Long> supplyCache = Caffeine.newBuilder()
            .maximumSize(64).expireAfterWrite(Duration.ofSeconds(3)).build();

    MemoryBackedLedger(
            Supplier<CurrencyRegistry> currencySupplier,
            DatabasePool pool,
            BackgroundIoExecutor io,
            Consumer<Throwable> errorHandler
    ) {
        this.currencySupplier = Objects.requireNonNull(currencySupplier, "currencySupplier");
        this.persistence = new LedgerPersistence(Objects.requireNonNull(pool, "pool"));
        this.batcher = new WriteBehindBatcher<>(io, 256, 32, persistence::flushBatch, errorHandler);
    }

    @Override public CurrencyRegistry currencies() { return currencySupplier.get(); }
    @Override public void setRoutingPolicy(@Nullable LedgerRoutingPolicy policy) { routingPolicy.set(policy); }
    @Override public @Nullable LedgerRoutingPolicy routingPolicy() { return routingPolicy.get(); }
    @Override public void close() { batcher.close(); }

    void flushPending() {
        batcher.flushNow();
    }

    /** Preloads an online player's balances and preferences into the hot map (called asynchronously on join). */
    void onPlayerJoin(UUID playerId, String playerName) {
        onlinePlayers.add(playerId);
        AccountId account = AccountId.player(playerId);
        Map<CurrencyId, Long> loaded = persistence.loadPlayerBalances(playerId);
        for (CurrencySpec spec : currencies().all()) {
            BalanceKey key = new BalanceKey(account, spec.id());
            Long cold = coldBalances.getIfPresent(key);
            long value = cold != null ? cold : loaded.getOrDefault(spec.id(), spec.defaultBalanceMinor());
            onlineBalances.putIfAbsent(key, value);
        }
        LoadedPref pref = persistence.loadPlayerPref(playerId);
        if (pref != null) {
            payBlocked.put(playerId, pref.payBlocked());
        }
        recordPlayerName(playerId, playerName);
    }

    /** Evicts a quitting player from the permanent hot map back into the bounded cold LRU cache. */
    void onPlayerQuit(UUID playerId) {
        onlinePlayers.remove(playerId);
        AccountId account = AccountId.player(playerId);
        for (CurrencySpec spec : currencies().all()) {
            BalanceKey key = new BalanceKey(account, spec.id());
            Long value = onlineBalances.remove(key);
            if (value != null) {
                coldBalances.put(key, value);
            }
        }
    }

    @Override
    public long balanceMinor(AccountId account, CurrencyId currency) {
        BalanceKey key = new BalanceKey(account, currency);
        Long hot = onlineBalances.get(key);
        if (hot != null) return hot;
        Long cold = coldBalances.getIfPresent(key);
        if (cold != null) return cold;
        Long dbVal = persistence.loadAccountBalance(account, currency);
        long resolved = dbVal != null
                ? dbVal
                : (account.isSystem() ? 0L : currencies().find(currency).map(CurrencySpec::defaultBalanceMinor).orElse(0L));
        coldBalances.put(key, resolved);
        return resolved;
    }

    @Override
    public TransferResult executeAtomic(LedgerTransfer transfer) {
        TransferResult replay = lookupIdempotency(transfer.txId());
        if (replay != null) return replay;
        int[] lockOrder = stripes.orderFor(transfer.legs());
        stripes.lockAll(lockOrder);
        try {
            TransferResult inside = lookupIdempotency(transfer.txId());
            return inside != null ? inside : applyLockedTransfer(transfer);
        } finally {
            stripes.unlockAll(lockOrder);
        }
    }

    @Override
    public CompletableFuture<TransferResult> submit(LedgerTransfer transfer) {
        TransferResult immediate = executeAtomic(transfer);
        return immediate.isCommitted()
                ? batcher.flushAsync().thenApply(ignored -> immediate)
                : CompletableFuture.completedFuture(immediate);
    }

    @Override
    public TransferResult setBalance(
            UUID txId, String sourcePlugin, @Nullable UUID actorId,
            AccountId account, CurrencyId currency, long targetMinor, String note
    ) {
        if (targetMinor < 0L) return new TransferResult.Rejected(txId, EconomyError.INVALID_AMOUNT, "Negative target");
        CurrencySpec spec = currencies().find(currency).orElse(null);
        if (spec == null) return new TransferResult.Rejected(txId, EconomyError.UNKNOWN_CURRENCY, currency.code());
        if (targetMinor > spec.maxBalanceMinor()) return new TransferResult.Rejected(txId, EconomyError.BALANCE_CAP_EXCEEDED, "Cap exceeded");
        int stripe = stripes.stripeOf(account);
        stripes.lockSingle(stripe);
        try {
            long delta = targetMinor - balanceMinor(account, currency);
            if (delta == 0L) return new TransferResult.Committed(txId, Map.of(account, targetMinor), false);
            LedgerTransfer tx = new LedgerTransfer(
                    txId, TxChannel.ADMIN, sourcePlugin, actorId,
                    List.of(new LedgerTransfer.Leg(account, currency, delta, true, spec.maxBalanceMinor())), note
            );
            return applyLockedTransfer(tx);
        } finally {
            stripes.unlockSingle(stripe);
        }
    }

    @Override
    public boolean isPayBlocked(UUID playerId) {
        Boolean cached = payBlocked.getIfPresent(playerId);
        if (cached != null) return cached;
        LoadedPref pref = persistence.loadPlayerPref(playerId);
        boolean blocked = pref != null && pref.payBlocked();
        payBlocked.put(playerId, blocked);
        return blocked;
    }

    @Override
    public boolean togglePayBlocked(UUID playerId, String playerName) {
        boolean next = !isPayBlocked(playerId);
        payBlocked.put(playerId, next);
        cachePlayerName(playerId, playerName);
        batcher.enqueue(new PrefWrite(playerId, playerName, next, System.currentTimeMillis()));
        return next;
    }

    @Override
    public void recordPlayerName(UUID playerId, String playerName) {
        if (playerName.equals(namesByUuid.getIfPresent(playerId))) return;
        cachePlayerName(playerId, playerName);
        batcher.enqueue(new PrefWrite(playerId, playerName, isPayBlocked(playerId), System.currentTimeMillis()));
    }

    @Override
    public @Nullable UUID findPlayerByName(String playerName) {
        String lower = playerName.toLowerCase(Locale.ROOT);
        UUID cached = uuidsByLowerName.getIfPresent(lower);
        if (cached != null) return cached;
        UUID fromDb = persistence.findPlayerByLowerName(lower);
        if (fromDb != null) uuidsByLowerName.put(lower, fromDb);
        return fromDb;
    }

    @Override
    public CompletableFuture<List<BalanceRow>> leaderboard(CurrencyId currency, int page, int pageSize) {
        BoardKey key = new BoardKey(currency, page, pageSize);
        List<BalanceRow> cached = leaderboardCache.getIfPresent(key);
        if (cached != null) return CompletableFuture.completedFuture(cached);
        return persistence.queryLeaderboard(currency, page, pageSize).thenApply(rows -> {
            leaderboardCache.put(key, rows);
            return rows;
        });
    }

    @Override
    public CompletableFuture<List<LedgerRecord>> playerHistory(UUID playerId, int page, int pageSize) {
        return persistence.queryHistory(playerId, page, pageSize);
    }

    @Override
    public CompletableFuture<Long> totalSupply(CurrencyId currency) {
        Long cached = supplyCache.getIfPresent(currency);
        if (cached != null) return CompletableFuture.completedFuture(cached);
        return persistence.queryTotalSupply(currency).thenApply(total -> {
            supplyCache.put(currency, total);
            return total;
        });
    }

    private TransferResult applyLockedTransfer(LedgerTransfer transfer) {
        Map<BalanceKey, Long> staged = new LinkedHashMap<>(transfer.legs().size());
        for (LedgerTransfer.Leg leg : transfer.legs()) {
            TransferResult.Rejected err = stageLeg(transfer.txId(), leg, staged);
            if (err != null) return err;
        }
        return commitStagedTransfer(transfer, staged);
    }

    private TransferResult.@Nullable Rejected stageLeg(UUID txId, LedgerTransfer.Leg leg, Map<BalanceKey, Long> staged) {
        if (currencies().find(leg.currency()).isEmpty()) {
            return new TransferResult.Rejected(txId, EconomyError.UNKNOWN_CURRENCY, leg.currency().code());
        }
        BalanceKey key = new BalanceKey(leg.account(), leg.currency());
        long base = staged.containsKey(key) ? staged.get(key) : balanceMinor(leg.account(), leg.currency());
        long next;
        try {
            next = Math.addExact(base, leg.deltaMinor());
        } catch (ArithmeticException overflow) {
            return new TransferResult.Rejected(txId, EconomyError.BALANCE_CAP_EXCEEDED, "Balance overflow");
        }
        if (leg.requireNonNegative() && next < 0L) {
            return new TransferResult.Rejected(txId, EconomyError.INSUFFICIENT_FUNDS, leg.account().ownerKey());
        }
        if (!leg.account().isSystem() && next > leg.maxBalanceMinor()) {
            return new TransferResult.Rejected(txId, EconomyError.BALANCE_CAP_EXCEEDED, leg.account().ownerKey());
        }
        staged.put(key, next);
        return null;
    }

    private TransferResult commitStagedTransfer(LedgerTransfer transfer, Map<BalanceKey, Long> staged) {
        long now = System.currentTimeMillis();
        Map<AccountId, Long> postBalances = new LinkedHashMap<>(staged.size());
        for (var entry : staged.entrySet()) {
            storeBalance(entry.getKey(), entry.getValue());
            postBalances.put(entry.getKey().account(), entry.getValue());
            batcher.enqueue(new BalanceWrite(entry.getKey().account(), entry.getKey().currency(), entry.getValue(), now));
        }
        for (LedgerTransfer.Leg leg : transfer.legs()) {
            long after = staged.get(new BalanceKey(leg.account(), leg.currency()));
            batcher.enqueue(new AuditWrite(transfer.txId(), now, transfer.channel(), leg.account(), leg.currency(),
                    leg.deltaMinor(), after, transfer.actorId(), transfer.note()));
        }
        batcher.enqueue(new IdempotencyWrite(transfer.txId(), postBalances, now));
        TransferResult.Committed committed = new TransferResult.Committed(transfer.txId(), postBalances, false);
        idempotencyCache.put(transfer.txId(), committed);
        return committed;
    }

    private void storeBalance(BalanceKey key, long value) {
        if (key.account().type() == AccountId.Type.PLAYER && onlinePlayers.contains(UUID.fromString(key.account().ownerKey()))) {
            onlineBalances.put(key, value);
        } else {
            coldBalances.put(key, value);
        }
    }

    private @Nullable TransferResult lookupIdempotency(UUID txId) {
        TransferResult mem = idempotencyCache.getIfPresent(txId);
        if (mem instanceof TransferResult.Committed ok) {
            return new TransferResult.Committed(ok.txId(), ok.postBalances(), true);
        }
        if (mem != null) return mem;
        Map<AccountId, Long> persisted = persistence.loadIdempotentPostBalances(txId);
        if (persisted == null) return null;
        TransferResult.Committed replayed = new TransferResult.Committed(txId, persisted, true);
        idempotencyCache.put(txId, replayed);
        return replayed;
    }

    private void cachePlayerName(UUID playerId, String playerName) {
        namesByUuid.put(playerId, playerName);
        uuidsByLowerName.put(playerName.toLowerCase(Locale.ROOT), playerId);
    }
}
