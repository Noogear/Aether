package com.aether.core.kernel;

/** Two-phase atomic reload participant: prepare off-hot-path, then commit deterministically. */
public interface Reloadable {

    String reloadName();

    Prepared prepareReload() throws Exception;

    @FunctionalInterface
    interface Prepared {
        void commit() throws Exception;

        default void abort() {}
    }
}
