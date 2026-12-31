package com.aether.sky.addon.oneblock.storage;

import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.pack.OneBlockContract;
import com.aether.sky.addon.oneblock.rules.OneBlockPack;
import com.aether.sky.addon.oneblock.rules.OneBlockServices;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.db.DatabasePool;
import com.aether.core.db.SqlSession;
import com.aether.core.db.WriteBehindBatcher;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionListener;
import com.aether.engine.session.SessionRegistry;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions.Action;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions.Choice;
import com.aether.sky.addon.oneblock.game.OneBlockGame.Role;
import com.aether.sky.addon.oneblock.game.OneBlockGame.Stat;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/** Session-local aggregate. One ordered writer drains ordinary changes before any durable decision. */
@ThreadSafe
public final class OneBlockProgressStore implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(OneBlockProgressStore.class);
    private final DatabasePool pool;
    private final SessionRegistry sessions;
    private final Supplier<OneBlockPack> rules;
    private final SessionKey<SessionCache> sessionKey;
    private final WriteBehindBatcher<OneBlockRun> batcher;
    private final KeyedCoalescer.Ordered<UUID> order = new KeyedCoalescer.Ordered<>();
    private final ResourceScope.Registration listener;
    private final AtomicLong totalSqlBatches = new AtomicLong();
    private final AtomicLong totalSqlRows = new AtomicLong();
    public final OneBlockLedger ledger;
    private final OneBlockContract contracts = new OneBlockContract();

    private record Stored(byte[] state, byte[] anchors, @Nullable OneBlockPack pinned) {}

    private final class Journey {
        private final OneBlockGame.Account account = new OneBlockGame.Account();
        private final Map<UUID, OneBlockRun> byIsland = new ConcurrentHashMap<>();
        private final Map<UUID, Stored> pending = new ConcurrentHashMap<>();

        public OneBlockRun create(UUID id, UUID player, OneBlockPack plan) {
            OneBlockRun current = byIsland.get(id);
            if (current != null) return current;
            return byIsland.computeIfAbsent(id, key -> {
                var row = pending.get(key);
                var pinned = row == null || row.pinned == null ? plan : row.pinned;
                if (!plan.storage.equals(pinned.storage)) throw new IllegalStateException("OneBlock contract board mismatch");
                var run = new OneBlockRun(new OneBlockGame(key, player, pinned, account));
                if (row != null) {
                    run.load(row.state, row.anchors);
                    pending.remove(key);
                }
                return run;
            });
        }

        public void forget(UUID island) {
            pending.remove(island);
            OneBlockRun run = byIsland.remove(island);
            if (run != null) {
                run.retired = true;
                run.leave();
            }
        }

        public void close() {
            for (OneBlockRun run : byIsland.values()) run.leave();
            byIsland.clear();
            pending.clear();
        }
    }

    private final class SessionCache {
        private final UUID player;
        private final Map<String, Journey> boards = new ConcurrentHashMap<>();
        private volatile String selected = "";
        private volatile boolean ready;
        private @Nullable CompletableFuture<Void> loading;

        public SessionCache(UUID player) { this.player = player; }

        public Journey journey(String space) {
            return boards.computeIfAbsent(space, ignored -> new Journey());
        }

        public OneBlockPack active() {
            var root = rules.get();
            return root.boards.getOrDefault(selected, root);
        }

        public void close() {
            ready = false;
            for (var journey : boards.values()) journey.close();
            boards.clear();
        }
    }

    public OneBlockProgressStore(DatabasePool pool, UnaryOperator<String> names, Supplier<OneBlockPack> rules,
                          BackgroundIoExecutor dbIo, SessionRegistry sessions, Consumer<AetherSession> loaded) {
        this.pool = pool;
        this.rules = rules;
        this.sessions = sessions;
        ledger = new OneBlockLedger(pool, names);
        sessionKey = sessions.keys().register("oneblock:journey", s -> new SessionCache(s.playerId()), SessionCache::close, false);
        batcher = new WriteBehindBatcher<>(dbIo, 64, 16, this::flushBatch,
                err -> LOG.error("Failed to persist OneBlock progress", err));
        listener = sessions.addListener(new SessionListener() {
            @Override public void onJoin(AetherSession session, Player player) {
                preloadSessionAsync(session).thenRun(() -> loaded.accept(session));
            }
            @Override public void onQuit(AetherSession session) {
                SessionCache cache = session.get(sessionKey);
                if (cache != null) cache.close();
                batcher.flushIfPending();
            }
        });
        for (AetherSession online : sessions.onlineSnapshot()) {
            preloadSessionAsync(online).thenRun(() -> loaded.accept(online));
        }
    }

    private CompletableFuture<Integer> barrier() {
        return batcher.pendingEstimate() == 0 ? CompletableFuture.completedFuture(0) : batcher.flushAsync();
    }

    public CompletableFuture<Void> preloadSessionAsync(AetherSession session) {
        SessionCache cache = session.getOrCreate(sessionKey);
        synchronized (cache) {
            if (cache.loading != null) return cache.loading;
            cache.loading = order.submit(session.playerId(), () -> barrier().thenCompose(count ->
                    pool.<Void>readAsync(sql -> {
                        load(sql, cache);
                        cache.ready = sessions.find(session.playerId()) == session && session.get(sessionKey) == cache;
                        return null;
                    }))).whenComplete((ignored, error) -> {
                        if (error != null) LOG.error("Failed to load OneBlock profile for {}", session.playerId(), error);
                    });
            return cache.loading;
        }
    }

    private void load(SqlSession sql, SessionCache cache) {
        String id = cache.player.toString();
        var root = rules.get();
        var plans = new java.util.HashMap<String, OneBlockPack>();
        for (var plan : root.boards.values()) plans.put(plan.storage, plan);
        sql.forEachRow("SELECT board_id,profile FROM " + ledger.players + " WHERE player_id=?",
                q -> q.setString(1, id), row -> OneBlockGame.restore(cache.journey(row.getString(1)).account,
                        Objects.requireNonNull(row.getBytes(2))));
        sql.forEachRow("SELECT board_id,island_id,run_data,anchors,contract FROM " + ledger.runs + " WHERE player_id=?",
                q -> q.setString(1, id), row -> {
                    String space = row.getString(1);
                    var journey = cache.boards.get(space);
                    if (journey == null) throw new IllegalStateException("Run without OneBlock account");
                    var island = UUID.fromString(row.getString(2));
                    var plan = plans.get(space);
                    byte[] contract = row.getBytes(5);
                    var pinned = contract == null ? null : contracts.resolve(contract, plan == null ? root : plan);
                    journey.pending.put(island, new Stored(Objects.requireNonNull(row.getBytes(3)),
                            Objects.requireNonNull(row.getBytes(4)), pinned));
                    if (plan != null) journey.create(island, cache.player, plan);
                });
    }

    private @Nullable SessionCache cache(UUID playerId) {
        AetherSession session = sessions.find(playerId);
        SessionCache cache = session == null ? null : session.get(sessionKey);
        return cache != null && cache.ready ? cache : null;
    }

    public OneBlockPack rules(UUID player) {
        var cache = cache(player);
        return cache == null ? rules.get() : cache.active();
    }

    public boolean select(UUID player, String board) {
        var session = cache(player);
        var root = rules.get();
        if (session == null || !root.boards.containsKey(board)) return false;
        var active = session.journey(session.active().storage);
        synchronized (active.account) {
            if (active.account.busy) return false;
            for (var run : active.byIsland.values()) {
                if (run.game.expedition != null || run.hasCargo()) return false;
            }
            for (var run : active.byIsland.values()) {
                run.leave();
                run.assisting = false;
                if (run.game.stopFuel()) markDirty(run.anchor(Role.OVERWORLD));
            }
            session.selected = board;
            return true;
        }
    }

    public @Nullable OneBlockRun find(UUID island, UUID player) {
        var cache = cache(player);
        if (cache == null) return null;
        var journey = cache.boards.get(cache.active().storage);
        return journey == null ? null : journey.byIsland.get(island);
    }

    public @Nullable OneBlockRun acquire(UUID island, UUID player) {
        var cache = cache(player);
        if (cache == null) return null;
        var plan = cache.active();
        var journey = cache.journey(plan.storage);
        if (journey.account.busy) return null;
        OneBlockRun run = journey.create(island, player, plan);
        if (!run.game.account.state.bound(run.game.rules.symbols.player)) {
            synchronized (run.game.account) { run.game.account.state.bind(run.game.rules.symbols.player); }
        }
        if (run.game.get(Stat.CYCLE) != run.game.rank()) {
            journey.forget(island);
            run = journey.create(island, player, plan);
        }
        boolean open = ledger.gate(island, plan).open();
        if (run.game.gateOpen != open) {
            run.game.gate(open);
            run.refreshAnchors();
        }
        if (run.align(plan)) markDirty(run.anchor(Role.OVERWORLD));
        return run;
    }

    public OneBlockPack rules() { return rules.get(); }

    public void markDirty(OneBlockLiveProgress live) {
        OneBlockRun run = live.run;
        if (run.retired) return;
        if (run.queued.compareAndSet(false, true)) {
            try {
                batcher.enqueue(run);
            } catch (RuntimeException failure) {
                run.queued.set(false);
                throw failure;
            }
        }
        if (run.urgent) {
            run.urgent = false;
            batcher.flushIfPending();
        }
    }

    public void flushPendingNonBlocking() { batcher.flushIfPending(); }
    public long totalSqlBatches() { return totalSqlBatches.get(); }
    public long totalSqlRows() { return totalSqlRows.get(); }

    public void resetIslandInTransaction(SqlSession sql, UUID islandId) {
        ledger.reset(sql, islandId);
    }

    public void evictIslandFromSessions(UUID islandId) {
        ledger.forget(islandId);
        for (AetherSession session : sessions.onlineSnapshot()) {
            SessionCache cache = session.get(sessionKey);
            if (cache != null) for (var journey : cache.boards.values()) journey.forget(islandId);
        }
    }

    public CompletableFuture<Void> setProgressAdmin(UUID island, UUID player, long mined) {
        if (mined < 0 || mined > Integer.MAX_VALUE - 1 || rules(player).tracks.enabled) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Raw progress edits require the vanilla preset"));
        }
        return order.submit(player, () -> barrier().thenCompose(count -> pool.writeVoidAsync(sql -> {
            SessionCache cache = cache(player);
            if (cache == null) {
                cache = new SessionCache(player);
                load(sql, cache);
            }
            var plan = cache.active();
            if (plan.tracks.enabled) throw new IllegalStateException("Cannot override a cycle");
            OneBlockRun run = cache.journey(plan.storage).create(island, player, plan);
            OneBlockRun.Snapshot snap;
            synchronized (run.game.account) {
                if (run.hasCargo()) throw new IllegalStateException("Cannot replace a non-empty container");
                run.freeze();
                run.anchor(Role.OVERWORLD).setProgress(mined, (int) mined);
                snap = run.snapshot(run.game);
            }
            ledger.save(sql, List.of(snap));
        })));
    }

    public CompletableFuture<List<OneBlockLedger.Listing>> listings(long after, UUID viewer) {
        var current = rules(viewer);
        return listings(after, viewer, current.on(OneBlockServices.Kind.MARKET));
    }

    public CompletableFuture<List<OneBlockLedger.Listing>> listings(long after, UUID viewer, boolean open) {
        var current = rules(viewer);
        UUID seller = open ? null : viewer;
        return pool.readAsync(sql -> ledger.listings(sql, after, current, seller));
    }

    public CompletableFuture<Boolean> decide(OneBlockRun run, Choice choice) {
        OneBlockGame game = run.game;
        if (run.retired || game.account.busy || !run.accepts(rules(run.game.player), choice.action()) || find(game.island, game.player) != run) {
            return CompletableFuture.completedFuture(false);
        }
        if (choice.action() == Action.REBIRTH && run.hasCargo()) return CompletableFuture.completedFuture(false);
        synchronized (game.account) {
            if (game.account.busy) return CompletableFuture.completedFuture(false);
            game.account.busy = true;
        }
        return order.submit(game.player, () -> barrier().thenCompose(count -> settle(run, choice)))
                .whenComplete((ok, error) -> game.account.busy = false);
    }

    private CompletableFuture<Boolean> settle(OneBlockRun run, Choice choice) {
        if (run.retired || !run.accepts(rules(run.game.player), choice.action())) return CompletableFuture.completedFuture(false);
        OneBlockGame draft = run.game.copy();
        return pool.writeAsync(sql -> ledger.apply(sql, run, draft, choice)).thenApply(receipt -> {
            if (receipt.accepted()) {
                run.publish(draft);
                if (receipt.gate() != null && !run.retired) ledger.publish(draft.island, draft.rules, receipt.gate());
            }
            return receipt.accepted();
        });
    }

    private void flushBatch(List<OneBlockRun> batch) {
        List<OneBlockRun.Snapshot> rows = new ArrayList<>(batch.size());
        for (OneBlockRun run : batch) {
            run.queued.set(false);
            rows.add(run.snapshot(run.game));
        }
        if (rows.isEmpty()) return;
        pool.writeTransactionVoid(sql -> ledger.save(sql, rows));
        totalSqlBatches.incrementAndGet();
        totalSqlRows.addAndGet(rows.size());
    }

    @Override
    public void close() {
        listener.close();
        for (AetherSession online : sessions.onlineSnapshot()) {
            SessionCache cache = online.get(sessionKey);
            if (cache != null) cache.close();
        }
        try {
            batcher.close();
        } finally {
            sessions.keys().unregister(sessionKey);
        }
    }
}
