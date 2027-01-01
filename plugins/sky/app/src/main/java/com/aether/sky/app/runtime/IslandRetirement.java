package com.aether.sky.app.runtime;

import com.aether.core.db.SqlSession;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandBankService.Liquidation;
import com.aether.sky.api.IslandBankService;
import com.aether.sky.api.SkyEvents.Changed.Kind;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.storage.SkySchema;
import com.aether.sky.domain.IslandStatus;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/** The durable deletion decision must precede any irreversible transfer to the owner or tax account. */
public final class IslandRetirement {
    private static final String PURGE_ACTOR = "$purge";
    private final SkyRuntime sky;
    private final AtomicBoolean retry = new AtomicBoolean();
    private volatile boolean hadBank;

    IslandRetirement(SkyRuntime sky) { this.sky = sky; }

    record Decision(@Nullable UUID actor, boolean purge, Liquidation terms) {
        // Reserved keys cannot be written by the administrative metadata editor.
        private static final String TERMS = "$liquidation";

        IslandData stage(IslandData old) {
            var next = old.copy();
            next.transition(IslandStatus.SETTLING);
            next.meta().put(TERMS, (actor == null ? "" : actor.toString()) + ":" + (purge ? "purge" : "delete")
                    + ":" + terms.currency().code() + ":" + terms.amount() + ":" + (terms.refundOwner() ? "refund" : "tax"));
            return next;
        }

        static Decision read(IslandData data) {
            if (data.status() != IslandStatus.SETTLING) throw new IllegalStateException("Missing settlement");
            String[] parts = Objects.requireNonNull(data.meta().get(TERMS)).split(":", -1);
            if (parts.length != 5 || !parts[1].equals("delete") && !parts[1].equals("purge")
                    || !parts[4].equals("refund") && !parts[4].equals("tax")) {
                throw new IllegalStateException("Invalid settlement for " + data.id());
            }
            return new Decision(parts[0].isEmpty() ? null : UUID.fromString(parts[0]), parts[1].equals("purge"),
                    new Liquidation(CurrencyId.of(parts[2]), Long.parseLong(parts[3]), parts[4].equals("refund")));
        }
    }

    public CompletableFuture<@Nullable Liquidation> quote(Island island) {
        var bank = AetherServiceHub.find(IslandBankService.class);
        if (bank != null) return bank.liquidation(island);
        if (sky.flags.flag("sky_bank:funds") != null) throw new SkyProblem("errors.economy");
        if (!hadBank) return CompletableFuture.completedFuture(null);
        var ledger = AetherServiceHub.find(EconomyLedgerService.class);
        if (ledger == null) throw new SkyProblem("errors.economy");
        return ledger.balanceAsync(AccountId.island(island.id()), sky.currency()).thenApply(balance -> {
            if (balance != 0) throw new SkyProblem("errors.economy");
            return null;
        });
    }

    CompletableFuture<IslandData> stage(IslandData data, @Nullable UUID actor, boolean purge,
                                        @Nullable Liquidation expected) {
        return quote(data.view()).thenCompose(actual -> {
            if (!Objects.equals(actual, expected)) throw new SkyProblem("errors.stale");
            if (actual == null || actual.amount() == 0) return terminal(data, actor, purge);
            var next = new Decision(actor, purge, actual).stage(data);
            return sky.repo.save(data, next, actor, null);
        });
    }

    private CompletableFuture<IslandData> terminal(IslandData data, @Nullable UUID actor, boolean purge) {
        var next = data.copy();
        next.meta().remove(Decision.TERMS);
        if (purge) next.meta().put(PURGE_ACTOR, actor == null ? "" : actor.toString());
        next.transition(purge ? IslandStatus.DELETING : IslandStatus.SOFT_DELETED);
        return sky.repo.save(data, next, actor, purge ? null : Kind.DELETE);
    }

    CompletableFuture<Void> finish(IslandData data) {
        if (data.status() == IslandStatus.DELETING) return sky.storageTransactions.commit(data).thenCompose(v -> recycle(data));
        if (data.status() == IslandStatus.SOFT_DELETED) {
            return sky.storageTransactions.commit(data).thenCompose(v ->
                    sky.snapshots.prune(data.id(), data.meta().get("rollback")).exceptionally(sky::log));
        }
        return CompletableFuture.completedFuture(data).thenCompose(pending -> {
            var decision = Decision.read(pending);
            var bank = AetherServiceHub.find(IslandBankService.class);
            if (bank == null) throw new SkyProblem("errors.economy");
            return bank.liquidate(pending.view(), decision.terms())
                    .thenCompose(v -> terminal(pending, decision.actor(), decision.purge()))
                    .thenCompose(this::finish);
        }).whenComplete((v, error) -> {
            if (error != null) retry.set(true);
        });
    }

    CompletableFuture<Void> discard(IslandData old, @Nullable UUID actor) {
        if (old.status() == IslandStatus.DELETING) return finish(old);
        return sky.storageTransactions.run(old, com.aether.sky.api.IslandStorageParticipant.MutationKind.PURGE,
                old.owner(), who -> false, staged -> discard(old, staged, actor)).thenCompose(this::finish);
    }

    private CompletableFuture<IslandData> discard(IslandData old, IslandData staged, @Nullable UUID actor) {
        return quote(old.view()).thenCompose(terms -> {
            var next = terms == null || terms.amount() == 0 ? staged.copy() : new Decision(actor, true, terms).stage(staged);
            if (terms == null || terms.amount() == 0) {
                next.meta().put(PURGE_ACTOR, actor == null ? "" : actor.toString());
                next.transition(IslandStatus.DELETING);
            }
            return sky.repo.save(old, next, actor, null);
        });
    }

    CompletableFuture<Void> abandon(IslandData data) {
        IslandData next = data.copy();
        next.transition(IslandStatus.DELETING);
        return sky.repo.save(data, next, null, null).thenCompose(this::recycle);
    }

    CompletableFuture<Void> recycle(IslandData data) {
        var recorded = data.meta().get(PURGE_ACTOR);
        UUID actor = recorded == null || recorded.isBlank() ? null : UUID.fromString(recorded);
        return sky.db().writeVoidAsync(s -> sky.repo.store.recycle(s, data, actor, recorded != null))
                .whenComplete((v, failure) -> {
                    if (failure != null) retry.set(true);
                    else if (recorded != null && sky.ready()) sky.changed(null, data.view(), Kind.PURGE, actor);
                }).thenCompose(v -> sky.snapshots.deleteAll(data.id()));
    }

    // Bank posting recovery runs on Ready, so these cannot be replayed during world initialization.
    void bind(SqlSession session, SkySchema schema) {
        hadBank = previouslyBanked(session, schema);
        retry.set(true);
    }

    static boolean previouslyBanked(SqlSession session, SkySchema schema) {
        return session.queryOne("SELECT 1 FROM " + schema.permissions + " WHERE key_str='sky_bank:funds'",
                SqlSession.ParamBinder.NONE, row -> Boolean.TRUE) != null;
    }

    void resume() {
        if (!sky.ready() || !retry.getAndSet(false)) return;
        var repo = sky.repository();
        sky.db().readAsync(repo.store::pendingRetirements).thenCompose(ids -> BackgroundIoExecutor.forEachAsync(ids, 1, id ->
                repo.withIslandLock(id, () -> {
                    if (!sky.ready() || repo != sky.repository()) throw new SkyProblem("errors.stale");
                    return sky.db().readAsync(s -> repo.store.load(s, id)).thenCompose(data -> {
                        if (data == null || data.status() != IslandStatus.SETTLING && data.status() != IslandStatus.DELETING) {
                            return CompletableFuture.completedFuture(null);
                        }
                        return finish(data);
                    });
                }))).exceptionally(this::failed);
    }

    private @Nullable Void failed(Throwable failure) {
        retry.set(true);
        return sky.log(failure);
    }
}
