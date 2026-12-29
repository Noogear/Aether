package com.aether.sky.addon.oneblock;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.db.DatabasePool;
import com.aether.core.db.SchemaMigration;
import com.aether.core.db.SqlDialect;
import com.aether.core.db.SqlParams;
import com.aether.core.db.SqlSession;
import com.aether.core.db.WriteBehindBatcher;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionListener;
import com.aether.engine.session.SessionRegistry;
import com.aether.sky.addon.oneblock.OneBlockProgress.ProgressRecord;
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

/**
 * Per-(islandId, playerId) progress store backed by {@link SessionKey} in-memory caches, keyed
 * dirty-flag coalescing, lazy container serialization, and single-statement dialect batch UPSERTs.
 */
@ThreadSafe
final class OneBlockProgressStore implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(OneBlockProgressStore.class);
    private static final int BATCH_MAX = 64;
    private static final int BATCH_TRIGGER = 16;

    static final class SessionCache {
        private final UUID playerId;
        private final Map<UUID, OneBlockLiveProgress> byIsland = new ConcurrentHashMap<>();

        SessionCache(UUID playerId) {
            this.playerId = playerId;
        }

        OneBlockLiveProgress getOrCreate(UUID islandId) {
            return byIsland.computeIfAbsent(islandId, id -> new OneBlockLiveProgress(id, playerId));
        }

        @Nullable OneBlockLiveProgress find(UUID islandId) {
            return byIsland.get(islandId);
        }

        void forgetIsland(UUID islandId) {
            OneBlockLiveProgress removed = byIsland.remove(islandId);
            if (removed != null) removed.freezeContainer();
        }

        void syncAndFreezeAll(@Nullable OneBlockProgressStore store) {
            for (OneBlockLiveProgress live : byIsland.values()) {
                live.syncContainerBlobIfDirty();
                live.freezeContainer();
                if (store != null && live.mutatedLocally()) {
                    store.markDirty(live);
                }
            }
            byIsland.clear();
        }
    }

    private final DatabasePool pool;
    private final String table;
    private final String upsertSql;
    private final SessionRegistry sessions;
    private final SessionKey<SessionCache> sessionKey;
    private final WriteBehindBatcher<OneBlockLiveProgress> batcher;
    private final Map<UUID, AtomicLong> islandResetEpochs = new ConcurrentHashMap<>();
    private final ResourceScope.Registration sessionListenerReg;
    private final AtomicLong totalSqlBatches = new AtomicLong();
    private final AtomicLong totalSqlRows = new AtomicLong();

    OneBlockProgressStore(
            DatabasePool pool, String table, String islandsTable,
            BackgroundIoExecutor dbIo, SessionRegistry sessions
    ) {
        this.pool = Objects.requireNonNull(pool, "pool");
        this.table = Objects.requireNonNull(table, "table");
        this.upsertSql = buildUpsertSql(pool.dialect(), table);
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        migrate(pool, table, islandsTable);
        this.sessionKey = sessions.keys().register(
                "oneblock:player_progress",
                session -> new SessionCache(session.playerId()),
                cache -> cache.syncAndFreezeAll(null),
                false
        );
        this.batcher = new WriteBehindBatcher<>(
                dbIo, BATCH_MAX, BATCH_TRIGGER,
                this::flushBatch,
                err -> LOG.error("Failed to persist OneBlock progress batch", err)
        );
        this.sessionListenerReg = sessions.addListener(new SessionListener() {
            @Override
            public void onJoin(AetherSession session, Player player) {
                preloadSessionAsync(session);
            }

            @Override
            public void onQuit(AetherSession session) {
                SessionCache cache = session.get(sessionKey);
                if (cache != null) {
                    cache.syncAndFreezeAll(OneBlockProgressStore.this);
                    batcher.flushIfPending();
                }
            }
        });
        for (AetherSession online : sessions.onlineSnapshot()) {
            preloadSessionAsync(online);
        }
    }

    private static String buildUpsertSql(SqlDialect dialect, String table) {
        if (dialect == SqlDialect.MARIADB) {
            return "INSERT INTO " + table
                    + "(island_id,player_id,mined_count,stage,container_stage,container_blob) VALUES(?,?,?,?,?,?)"
                    + " ON DUPLICATE KEY UPDATE mined_count=VALUES(mined_count),stage=VALUES(stage),"
                    + "container_stage=VALUES(container_stage),container_blob=VALUES(container_blob)";
        }
        return "INSERT INTO " + table
                + "(island_id,player_id,mined_count,stage,container_stage,container_blob) VALUES(?,?,?,?,?,?)"
                + " ON CONFLICT(island_id,player_id) DO UPDATE SET mined_count=excluded.mined_count,"
                + "stage=excluded.stage,container_stage=excluded.container_stage,"
                + "container_blob=excluded.container_blob";
    }

    private static void migrate(DatabasePool pool, String table, String islandsTable) {
        pool.migrate("sky_oneblock", List.of(new SchemaMigration(1, "Per-player OneBlock progress", List.of(
                "CREATE TABLE " + table + "("
                        + "island_id VARCHAR(36) NOT NULL,"
                        + "player_id VARCHAR(36) NOT NULL,"
                        + "mined_count BIGINT NOT NULL DEFAULT 0,"
                        + "stage INT NOT NULL DEFAULT 0,"
                        + "container_stage INT NOT NULL DEFAULT -1,"
                        + "container_blob BLOB,"
                        + "PRIMARY KEY(island_id, player_id),"
                        + "FOREIGN KEY(island_id) REFERENCES " + islandsTable + "(id) ON DELETE CASCADE)",
                "CREATE INDEX idx_sky_oneblock_player ON " + table + "(player_id)"))));
    }

    OneBlockLiveProgress getOrCreateLive(UUID islandId, UUID playerId) {
        AetherSession session = sessions.find(playerId);
        if (session == null) return new OneBlockLiveProgress(islandId, playerId);
        return session.getOrCreate(sessionKey).getOrCreate(islandId);
    }

    @Nullable OneBlockLiveProgress findLive(UUID islandId, UUID playerId) {
        AetherSession session = sessions.find(playerId);
        if (session == null) return null;
        SessionCache cache = session.get(sessionKey);
        return cache == null ? null : cache.find(islandId);
    }

    /** Coalesces repeated mutations for the same {@code (islandId, playerId)} into one queued flush. */
    void markDirty(OneBlockLiveProgress live) {
        live.stampMutationEpoch(currentEpoch(live.islandId()));
        if (live.claimDirtyEnqueue()) {
            batcher.enqueue(live);
        }
    }

    void flushPendingNonBlocking() {
        batcher.flushIfPending();
    }

    long totalSqlBatches() { return totalSqlBatches.get(); }
    long totalSqlRows() { return totalSqlRows.get(); }

    void resetIslandInTransaction(SqlSession sql, UUID islandId) {
        bumpEpoch(islandId);
        sql.update("DELETE FROM " + table + " WHERE island_id=?", q -> q.setString(1, islandId.toString()));
    }

    void evictIslandFromSessions(UUID islandId) {
        for (AetherSession session : sessions.onlineSnapshot()) {
            SessionCache cache = session.get(sessionKey);
            if (cache != null) cache.forgetIsland(islandId);
        }
    }

    CompletableFuture<Void> setProgressAdmin(UUID islandId, UUID playerId, long minedCount) {
        long clamped = Math.max(0L, minedCount);
        int nextStage = (int) Math.min(Integer.MAX_VALUE, clamped);
        AetherSession session = sessions.find(playerId);
        ProgressRecord updated;
        if (session != null) {
            OneBlockLiveProgress live = session.getOrCreate(sessionKey).getOrCreate(islandId);
            live.freezeContainer();
            updated = live.setProgress(clamped, nextStage);
        } else {
            updated = new ProgressRecord(islandId, playerId, clamped, nextStage, -1, null);
        }
        return pool.writeVoidAsync(sql -> sql.batch(upsertSql, List.of(updated), OneBlockProgressStore::bindUpsert));
    }

    CompletableFuture<Void> preloadSessionAsync(AetherSession session) {
        UUID playerId = session.playerId();
        return pool.readAsync(sql -> {
            SessionCache cache = session.getOrCreate(sessionKey);
            sql.forEachRow(
                    "SELECT island_id,mined_count,stage,container_stage,container_blob FROM " + table
                            + " WHERE player_id=?",
                    q -> q.setString(1, playerId.toString()),
                    row -> {
                        UUID islandId = UUID.fromString(row.getString(1));
                        ProgressRecord loaded = new ProgressRecord(
                                islandId, playerId, row.getLong(2), row.getInt(3), row.getInt(4), row.getBytes(5)
                        );
                        cache.getOrCreate(islandId).applyLoadedIfUntouched(loaded);
                    }
            );
            return (Void) null;
        }).exceptionally(error -> {
            LOG.warn("Failed to preload OneBlock progress for {}", playerId, error);
            return null;
        });
    }

    private void flushBatch(List<OneBlockLiveProgress> batch) {
        List<ProgressRecord> records = new ArrayList<>(batch.size());
        for (int i = 0, n = batch.size(); i < n; i++) {
            OneBlockLiveProgress live = batch.get(i);
            live.releaseDirtyEnqueue();
            if (live.mutationEpoch() < currentEpoch(live.islandId())) continue;
            live.syncContainerBlobIfDirty();
            records.add(live.snapshotDirect());
        }
        if (records.isEmpty()) return;
        pool.writeTransactionVoid(sql -> sql.batch(upsertSql, records, OneBlockProgressStore::bindUpsert));
        totalSqlBatches.incrementAndGet();
        totalSqlRows.addAndGet(records.size());
    }

    private static void bindUpsert(SqlParams q, ProgressRecord rec) {
        q.setString(1, rec.islandId().toString())
                .setString(2, rec.playerId().toString())
                .setLong(3, rec.minedCount())
                .setInt(4, rec.stage())
                .setInt(5, rec.containerStage())
                .setBytes(6, rec.containerBlob());
    }

    private long currentEpoch(UUID islandId) {
        AtomicLong counter = islandResetEpochs.get(islandId);
        return counter == null ? 0L : counter.get();
    }

    private void bumpEpoch(UUID islandId) {
        islandResetEpochs.computeIfAbsent(islandId, ignored -> new AtomicLong()).incrementAndGet();
    }

    @Override
    public void close() {
        sessionListenerReg.close();
        for (AetherSession online : sessions.onlineSnapshot()) {
            SessionCache cache = online.get(sessionKey);
            if (cache != null) cache.syncAndFreezeAll(this);
        }
        try {
            batcher.close();
        } finally {
            sessions.keys().unregister(sessionKey);
        }
    }
}
