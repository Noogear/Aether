package com.aether.sky.app;

import com.aether.sky.app.storage.StorageTransactions;

import com.aether.sky.api.Island;
import com.aether.sky.api.IslandStorageParticipant;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.domain.IslandStatus;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.*;

final class StorageTransactionsTest implements IslandStorageParticipant {
    private final StorageTransactions storage = new StorageTransactions((island, operation) -> fail());
    private final List<String> events = new ArrayList<>();
    private final IslandData data = new IslandData(new Island(UUID.randomUUID(), UUID.randomUUID(), "test",
            new Island.Area(0, 0, 32, 3, 31, 80), "classic", 1), IslandStatus.ACTIVE, 1, "test", 1);
    private final CompletableFuture<Void> drain = new CompletableFuture<>();
    private boolean failCommit;

    @Override public IslandStorageParticipant capture() { return this; }
    @Override public CompletableFuture<Void> prepareRecovery(UUID island) { return CompletableFuture.completedFuture(null); }
    @Override public void finishRecovery(UUID island) {}

    @Test void markedDeletionNeedsAnAcknowledgement() {
        data.meta().put(StorageTransactions.MARKER, UUID.randomUUID().toString());
        assertThrows(CompletionException.class, () -> storage.commit(data).join());
    }

    @Test void unbindingWhileRestoringKeepsTheSameFilterUntilCommit() {
        var bound = storage.bind(this);
        drain.complete(null);
        storage.run(data, MutationKind.ROLLBACK, data.owner(), ignored -> false, staged -> {
            bound.close();
            assertTrue(storage.strip(data.id(), UUID.randomUUID(), 1, 2, 3, 10));
            return CompletableFuture.completedFuture(staged);
        }).join();
        assertEquals(List.of("ROLLBACK", "commit"), events);
        assertFalse(storage.strip(data.id(), UUID.randomUUID(), 1, 2, 3, 10));
    }

    @Override public CompletableFuture<Void> beforeIslandClear(Change change) {
        events.add(change.kind().name());
        return drain;
    }

    @Override public CompletableFuture<Void> commitLiquidation(LiquidationHandle id) {
        events.add("commit");
        return failCommit ? CompletableFuture.failedFuture(new IllegalStateException()) : CompletableFuture.completedFuture(null);
    }

    @Override public CompletableFuture<Void> abortLiquidation(LiquidationHandle id) {
        events.add("abort");
        return CompletableFuture.completedFuture(null);
    }

    @Override public boolean shouldStripRestoredContainer(UUID a, UUID b, int x, int y, int z, long captured) { return true; }

    @Test void prepareBlocksCaptureAndAllKindsWaitForFinalDecision() {
        storage.bind(this);
        for (var kind : MutationKind.values()) {
            events.clear();
            var task = storage.run(data, kind, data.owner(), ignored -> false, staged -> {
                events.add("capture");
                assertTrue(staged.meta().containsKey(StorageTransactions.MARKER));
                return CompletableFuture.completedFuture(staged);
            });
            if (!drain.isDone()) assertEquals(List.of(kind.name()), events);
            drain.complete(null);
            task.join();
            assertEquals(List.of(kind.name(), "capture", "commit"), events);
            assertFalse(data.meta().containsKey(StorageTransactions.MARKER));
        }
    }

    @Test void abortOnlyBeforeCommitAndNeverUndoDurableDecision() {
        storage.bind(this);
        drain.complete(null);
        assertThrows(CompletionException.class, () -> storage.run(data, MutationKind.RESET, data.owner(), ignored -> false,
                staged -> CompletableFuture.failedFuture(new IllegalStateException())).join());
        assertEquals(List.of("RESET", "abort"), events);
        failCommit = true;
        assertThrows(CompletionException.class, () -> storage.run(data, MutationKind.ROLLBACK, data.owner(), ignored -> false,
                CompletableFuture::completedFuture).join());
        assertEquals(List.of("RESET", "abort", "ROLLBACK", "commit"), events);
    }
}
