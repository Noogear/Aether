package com.aether.sky.api;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;

/** Participant in exclusive storage mutations. The prepare future must finish before snapshot capture. */
public interface IslandStorageParticipant {
    /** Changes with different physical inventory and ownership semantics. */
    enum MutationKind { DELETE, PURGE, RESET, ROLLBACK, UNDELETE, TRANSFER }

    /** A persistent decision key carried through the island commit. */
    record LiquidationHandle(UUID island, UUID operation) {}

    /** Immutable projected trust check for a transfer, independent of the temporary directory freeze. */
    record Change(LiquidationHandle handle, MutationKind kind, UUID owner, UUID successor, Predicate<UUID> trusted) {}

    /** Pin the same participant for preparation, snapshot filtering and settlement. */
    IslandStorageParticipant capture();
    CompletableFuture<Void> prepareRecovery(UUID island);
    void finishRecovery(UUID island);
    CompletableFuture<Void> beforeIslandClear(Change change);
    CompletableFuture<Void> commitLiquidation(LiquidationHandle handle);
    CompletableFuture<Void> abortLiquidation(LiquidationHandle handle);

    boolean shouldStripRestoredContainer(UUID island, UUID world, int x, int y, int z, long captured);
}
