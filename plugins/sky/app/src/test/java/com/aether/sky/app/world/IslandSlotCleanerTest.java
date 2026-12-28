package com.aether.sky.app.world;

import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.sky.app.storage.SkySchema;
import com.aether.sky.app.world.IslandSlotCleaner.Lease;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.*;

final class IslandSlotCleanerTest {
    @Test void oneRejectedLeaseCannotBlockItsNeighboursOrHideItsError() {
        var calls = new ArrayList<Long>();
        var blocked = new CompletableFuture<Void>();
        var draining = BackgroundIoExecutor.forEachAsync(List.of(new Lease(1, 5), new Lease(2, 5)), 1, lease -> {
            calls.add(lease.slot());
            return lease.slot() == 1 ? blocked : CompletableFuture.completedFuture(null);
        });
        assertEquals(List.of(1L), calls);
        var failure = new IllegalStateException("protected");
        blocked.completeExceptionally(failure);
        assertSame(failure, assertThrows(CompletionException.class, draining::join).getCause());
        assertEquals(List.of(1L, 2L), calls);
    }

    @Test void retryingBlockedSlotsDoesNotStarveSlotsThatHaveNeverBeenClaimed(@TempDir Path dir) {
        try (var io = new BackgroundIoExecutor("sky-drain", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("slots.db"), "sky"), io)) {
            var schema = new SkySchema(db);
            schema.migrate();
            db.writeTransactionVoid(s -> s.execute("INSERT INTO " + schema.recycled
                    + " VALUES ('sky',1,0,0),('sky',2,0,0),('sky',3,0,0),('sky',4,1,0),('other',5,0,0)"));
            var first = db.writeTransaction(s -> IslandSlotCleaner.claim(s, schema, "sky", 2, 100));
            assertEquals(List.of(1L, 2L), first.stream().map(Lease::slot).toList());
            var second = db.writeTransaction(s -> IslandSlotCleaner.claim(s, schema, "sky", 2, first.getFirst().until()));
            assertEquals(List.of(3L, 1L), second.stream().map(Lease::slot).toList());
        }
    }
}
