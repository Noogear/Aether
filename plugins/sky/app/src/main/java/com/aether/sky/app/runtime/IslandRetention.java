package com.aether.sky.app.runtime;

import com.aether.core.db.WriteBehindBatcher;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.engine.session.SessionRegistry;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.storage.SkySchema;
import com.aether.sky.domain.IslandStatus;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Only online members advance activity. Inactivity never frees a slot directly. */
public final class IslandRetention implements AutoCloseable {
    public static final String PROTECTED = "purge.protected";
    private static final int PAGE = 32;
    private final SkyRuntime sky;
    private final SessionRegistry sessions;
    private final SkySchema t;
    private final WriteBehindBatcher<Touch> queue;
    private final AtomicBoolean running = new AtomicBoolean();
    private record Touch(UUID id, long time) {}
    record Candidate(UUID id, long version, boolean expired, long cutoff) {}

    IslandRetention(SkyRuntime sky, SkySchema schema, BackgroundIoExecutor io) {
        this.sky = sky;
        this.t = schema;
        sessions = sky.plugin.get(SessionRegistry.class);
        String sql = "UPDATE " + t.islands + " SET last_active_at=? WHERE id=? AND last_active_at<?";
        queue = new WriteBehindBatcher<>(io, 256, 64, batch -> t.db.writeTransactionVoid(s ->
                s.batch(sql, batch, (p, entry) -> p.setLong(1, entry.time).setString(2, entry.id.toString())
                        .setLong(3, entry.time))), sky::log);
    }

    void touch(UUID player, long now) {
        var island = sky.member(player);
        if (island != null && sky.repo.directory.touch(island.id(), now)) queue.enqueue(new Touch(island.id(), now));
    }

    void sample() {
        long now = System.currentTimeMillis();
        for (var session : sessions.onlineSnapshot()) touch(session.playerId(), now);
        queue.flushIfPending();
    }

    public int pending() { return queue.pendingEstimate(); }
    public CompletableFuture<Integer> flushAsync() { return queue.flushAsync(); }
    @Override public void close() { queue.close(); }

    void scheduled() {
        var config = sky.config.retention();
        if (!sky.ready() || running.get() || config.inactiveDays() + config.deletedDays() == 0) return;
        run(config.inactiveDays(), config.deletedDays(), null).whenComplete((count, ex) -> {
            if (ex != null) sky.log(ex);
            else if (count > 0) sky.plugin.getSLF4JLogger().info("Sky retention processed {} islands", count);
        });
    }

    public CompletableFuture<Integer> run(int inactiveDays, int deletedDays, @Nullable UUID actor) {
        long now = System.currentTimeMillis();
        var expired = new Job(actor, true, cutoff(now, deletedDays));
        var inactive = new Job(actor, false, cutoff(now, inactiveDays));
        if (!running.compareAndSet(false, true)) throw new SkyProblem("errors.stale");
        var total = new AtomicInteger();
        return queue.flushAsync().thenCompose(v -> BackgroundIoExecutor.continueAfter(page(expired, "", total),
                        () -> page(inactive, "", total)))
                .thenApply(v -> total.get())
                .whenComplete((n, e) -> running.set(false));
    }

    static long cutoff(long now, int days) {
        if (days < 0 || days > 36500) throw new SkyProblem("errors.invalid");
        return days == 0 ? 0 : now - 86_400_000L * days;
    }

    private record Job(@Nullable UUID actor, boolean expired, long cutoff) {}

    private CompletableFuture<Void> page(Job job, String after, AtomicInteger total) {
        if (!sky.ready() || job.cutoff <= 0) return CompletableFuture.completedFuture(null);
        String column = job.expired ? "deleted_at" : "last_active_at";
        String state = job.expired ? IslandStatus.SOFT_DELETED.name() : IslandStatus.ACTIVE.name();
        String sql = "SELECT id,version FROM " + t.islands + " WHERE game_mode=? AND status=? AND id>?"
                + " AND " + column + ">0 AND " + column + "<? AND NOT EXISTS (SELECT 1 FROM " + t.meta
                + " WHERE island_id=" + t.islands + ".id AND meta_key=?) ORDER BY id LIMIT " + PAGE;
        String mode = sky.mode().id();
        return t.db.readAsync(s -> s.queryList(sql, p -> p.setString(1, mode).setString(2, state)
                .setString(3, after).setLong(4, job.cutoff).setString(5, PROTECTED), r ->
                new Candidate(UUID.fromString(r.getString(1)), r.getLong(2), job.expired, job.cutoff))).thenCompose(rows -> {
            var chain = BackgroundIoExecutor.forEachAsync(rows, 1, row -> retire(row, job.actor).thenAccept(done -> {
                if (done) total.incrementAndGet();
            }));
            if (rows.size() < PAGE) return chain;
            return BackgroundIoExecutor.continueAfter(chain, () -> page(job, rows.getLast().id.toString(), total));
        });
    }

    CompletableFuture<Boolean> retire(Candidate row, @Nullable UUID actor) {
        UUID id = row.id();
        return sky.lifecycle.exclusive(id, () -> sky.db().readAsync(s -> sky.repo.store.load(s, id)).thenCompose(data -> {
            if (!sky.ready() || data == null || data.version() != row.version()
                    || data.meta().containsKey(PROTECTED)) return CompletableFuture.completedFuture(false);
            if (row.expired() && data.status() == IslandStatus.SOFT_DELETED) {
                return sky.lifecycle.retirement.discard(data, actor).thenApply(v -> true);
            }
            if (!inactive(row, data)) return CompletableFuture.completedFuture(false);
            return sky.lifecycle.retire(data, actor, false, () -> inactive(row, data))
                    .thenApply(ignored -> true).exceptionally(error -> skipped(id, error));
        }));
    }

    private boolean skipped(UUID id, Throwable error) {
        var cause = error instanceof CompletionException ? error.getCause() : error;
        if (cause instanceof SkyProblem problem) {
            if (problem.key().equals("errors.stale")) return false;
            if (problem.key().equals("errors.protected-chunks")) {
                sky.plugin.getSLF4JLogger().warn("Skipping inactive island {} with protected chunks", id);
                return false;
            }
        }
        throw new CompletionException(cause);
    }

    private boolean inactive(Candidate row, IslandData data) {
        if (!sky.ready() || row.expired() || data.status() != IslandStatus.ACTIVE || data.lastActiveAt() >= row.cutoff()
                || sky.lastActiveAt(row.id()) >= row.cutoff()) return false;
        for (UUID member : data.members().keySet()) {
            if (sessions.find(member) != null) return false;
        }
        return true;
    }

}
