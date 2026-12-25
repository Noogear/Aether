package com.aether.gameplay.player;

import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.db.SchemaMigration;
import com.aether.core.db.SqlDialect;
import com.aether.core.exec.BackgroundIoExecutor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link ItemTransferLedger} dialect DDL compatibility, state transitions,
 * exception preservation in {@link ItemTransferLedger#guard}, and settled row pruning.
 */
final class ItemTransferLedgerTest {

    @Test
    void lifecycleGuardAndPruningWorkOnSqlite(@TempDir Path dir) throws Exception {
        DatabaseConfig cfg = DatabaseConfig.sqlite(dir.resolve("ledger.db"), "ledger-test");
        UUID owner = UUID.randomUUID();
        try (var io = new BackgroundIoExecutor("ledger-io", 2);
             var pool = new DatabasePool(cfg, io)) {
            var ledger = new ItemTransferLedger(pool, "test_transfers");
            List<String> ddl = ledger.schemaDdl();
            assertEquals(3, ddl.size());
            assertTrue(ddl.get(1).contains("CREATE INDEX IF NOT EXISTS"));
            pool.migrate("test/ledger", List.of(new SchemaMigration(1, "init", ddl)));

            UUID taking = ledger.reserve(owner, "wolf", "helmet", "bytes1").get();
            IllegalStateException boom = new IllegalStateException("commit-boom");
            var guarded = ledger.guard(taking, CompletableFuture.failedFuture(boom));
            ExecutionException ex = assertThrows(ExecutionException.class, guarded::get);
            assertEquals(boom, ex.getCause());
            assertEquals(ItemTransferLedger.State.FROZEN, ledger.findById(taking).get().state());

            assertTrue(ledger.transition(taking, ItemTransferLedger.State.FROZEN, ItemTransferLedger.State.READY, "admin").get());
            assertTrue(ledger.transition(taking, ItemTransferLedger.State.READY, ItemTransferLedger.State.GIVING, "admin").get());
            assertTrue(ledger.transition(taking, ItemTransferLedger.State.GIVING, ItemTransferLedger.State.DONE, "admin").get());
            assertThrows(ExecutionException.class,
                    () -> ledger.transition(taking, ItemTransferLedger.State.DONE, ItemTransferLedger.State.READY, "admin").get());

            assertEquals(1, ledger.pruneSettled(System.currentTimeMillis() + 1_000L));
            assertNull(ledger.findById(taking).get());
        }
    }

    @Test
    void mariadbDialectAvoidsCreateIndexIfNotExists() {
        List<String> mariaDdl = ItemTransferLedger.schemaDdl(SqlDialect.MARIADB, "my_transfers");
        assertEquals(1, mariaDdl.size());
        assertTrue(mariaDdl.getFirst().contains("LONGTEXT"));
        assertTrue(mariaDdl.getFirst().contains("INDEX "));
        assertFalse(mariaDdl.getFirst().contains("CREATE INDEX IF NOT EXISTS"));

        List<String> pgDdl = ItemTransferLedger.schemaDdl(SqlDialect.POSTGRESQL, "my_transfers");
        assertEquals(3, pgDdl.size());
        assertTrue(pgDdl.getFirst().contains("TEXT"));
        assertTrue(pgDdl.get(1).contains("CREATE INDEX IF NOT EXISTS"));
    }
}
