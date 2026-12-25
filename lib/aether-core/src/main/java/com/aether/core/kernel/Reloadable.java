package com.aether.core.kernel;

import java.util.Set;

/** Two-phase atomic reload participant: prepare off-hot-path, then commit deterministically. */
public interface Reloadable {

    String reloadName();

    /** Topological stage used by {@link ReloadGraph} to group concurrent preparations. */
    default StageId stage() {
        return StageId.DOMAIN_CONTENT;
    }

    /** Stage identifiers that must finish preparation and commit ahead of this participant. */
    default Set<StageId> dependsOn() {
        return Set.of();
    }

    /** Prepares a reload bound to {@code nextScope}, defaulting to {@link #prepareReload()}. */
    default Prepared prepareReload(RevisionScope nextScope) throws Exception {
        return prepareReload();
    }

    default Prepared prepareReload() throws Exception {
        throw new UnsupportedOperationException(getClass().getName() + " must override prepareReload(RevisionScope)");
    }

    @FunctionalInterface
    interface Prepared {
        void commit() throws Exception;

        default void abort() {}
    }
}
