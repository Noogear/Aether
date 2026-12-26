package com.aether.core.kernel;

import java.util.Set;
import java.util.concurrent.Executor;

/** Two-phase atomic reload participant: prepare off-hot-path, then commit deterministically. */
public interface Reloadable {

    String reloadName();

    /** Topological stage used by {@link ReloadGraph} to group concurrent preparations. */
    default StageId stage() {
        return StageId.DOMAIN_CONTENT;
    }

    /** Stage identifiers that must finish preparation ahead of this stage (and commit before it). */
    default Set<StageId> dependsOn() {
        return Set.of();
    }

    /** Prepares a reload bound to {@code nextScope}, defaulting to {@link #prepareReload()}. */
    default Prepared prepareReload(ResourceScope nextScope) throws Exception {
        return prepareReload();
    }

    default Prepared prepareReload() throws Exception {
        throw new UnsupportedOperationException(getClass().getName() + " must override prepareReload(ResourceScope)");
    }

    /** A terminal stage. Its executor runs the commit phase after all layers have prepared. */
    interface Durable extends Prepared {
        Executor commitExecutor();
    }

    @FunctionalInterface
    interface Prepared {
        void commit() throws Exception;

        /** Restores the previous publication if this commit or a later one failed. */
        default void rollback() {}

        /** Discards prepared resources on any failed revision. */
        default void abort() {}

        /** Runs irreversible notifications once the whole revision has committed. */
        default void afterCommit() {}

        static Prepared notification(Runnable action) {
            return new Prepared() {
                @Override public void commit() {}
                @Override public void afterCommit() { action.run(); }
            };
        }
    }
}
