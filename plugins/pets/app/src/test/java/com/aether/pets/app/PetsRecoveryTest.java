package com.aether.pets.app;

import com.aether.core.config.YamlLoader;
import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.db.SqlDialect;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.pets.api.PetMode;
import com.aether.pets.api.PetUserData;
import com.aether.pets.app.config.PetsConfig;
import com.aether.gameplay.player.ItemTransferLedger;
import com.aether.gameplay.player.ItemTransferLedger.State;
import com.aether.pets.app.storage.PetDatabaseCodec;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.aether.core.db.WriteBehindBatcher;
import com.aether.pets.app.headless.PetEquipmentActions;
import com.aether.pets.api.PetUserData.Slot;
import com.aether.pets.api.PetUserData.Equipment;
import org.bukkit.inventory.EquipmentSlot;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class PetsRecoveryTest {
    @Test
    void slotSelectionAndPreferences() {
        assertFalse(PetEquipmentActions.validSlot(null, null));
        assertFalse(PetEquipmentActions.validSlot(EquipmentSlot.BODY, EquipmentSlot.HEAD));
        assertTrue(PetEquipmentActions.validSlot(null, EquipmentSlot.HEAD));
        assertTrue(PetEquipmentActions.validSlot(EquipmentSlot.HEAD, EquipmentSlot.HEAD));
        var data = initial().withSelectedPet("wolf").withNickname(null);
        assertTrue(data.enabled());
        assertFalse(data.nicknameVisible());
        assertFalse(data.preferences().explicitMode());
        assertTrue(data.withMode(PetMode.HEAD_MOUNT).preferences().explicitMode());
    }

    private static PetUserData initial() {
        return new PetUserData(UUID.randomUUID(), "Alice", "wolf",
                new PetUserData.Preferences(false, "Rex", true, false, PetMode.COMFORT_HOVER, false), Map.of());
    }

    @Test
    void failedWriteStaysAheadOfLaterBatchesThroughClose() {
        var saved = new java.util.ArrayList<Integer>();
        var fail = new java.util.concurrent.atomic.AtomicBoolean(true);
        var errors = new java.util.ArrayList<Throwable>();
        try (var io = new BackgroundIoExecutor("retry", 2)) {
            var writer = new WriteBehindBatcher<Integer>(io, 2, 10, batch -> {
                if (fail.get()) throw new IllegalStateException("offline");
                saved.addAll(batch);
            }, errors::add);
            writer.enqueue(1);
            writer.enqueue(2);
            assertThrows(IllegalStateException.class, writer::flushNow);
            writer.enqueue(3);
            assertThrows(IllegalStateException.class, writer::close);
            assertEquals(3, writer.pendingEstimate());
            assertEquals(4, errors.size());
            fail.set(false);
            writer.close();
            assertEquals(List.of(1, 2, 3), saved);
            assertEquals(0, writer.pendingEstimate());
            assertThrows(IllegalStateException.class, () -> writer.enqueue(4));
        }
    }

    @Test
    void realTransfersSurviveRestartAndCannotBePaidTwice(@TempDir Path dir) throws Exception {
        for (var dialect : SqlDialect.values()) {
            var config = isolated(dialect, dir);
            if (config != null) verify(config, dir);
        }
    }

    private static DatabaseConfig isolated(SqlDialect dialect, Path dir) {
        if (dialect == SqlDialect.SQLITE) return DatabaseConfig.sqlite(dir.resolve("new.db"), "transfer");
        String port = System.getenv("PETS_TEST_" + dialect.name() + "_PORT");
        if (port == null) return null;
        boolean pg = dialect == SqlDialect.POSTGRESQL;
        String url = "jdbc:" + (pg ? "postgresql" : "mariadb") + "://127.0.0.1:" + Integer.parseInt(port)
                + (pg ? "/postgres" : "/test");
        return new DatabaseConfig(dialect, url, pg ? "postgres" : "root", "", 2, 5000L, "transfer");
    }

    private static void verify(DatabaseConfig db, Path dir) throws Exception {
        var cfg = PetsConfig.codec(dir).decodeOrThrow(YamlLoader.loadStream(
                AetherPetsPlugin.class.getResourceAsStream("/config.yml")));
        var initial = initial();
        UUID uid = initial.uuid();
        Slot key = new Slot("wolf:red", "helmet");
        UUID interrupted;
        UUID returning;
        try (var io = new BackgroundIoExecutor("transfer", 3); var pool = new DatabasePool(db, io)) {
            pool.writeTransactionVoid(s -> s.execute("CREATE TABLE aetherpets_users (sentinel INTEGER)"));
            var codec = new PetDatabaseCodec(pool, () -> cfg.core().settings());
            codec.migrate();
            var ledger = codec.ledger();
            var worn = initial.replace(key, new Equipment("gold", true, "gold"))
                    .withEquipmentForPet("wolf", "helmet", "cosmetic");
            var receipt = ledger.reserve(uid, key.pet(), key.name(), "gold").get();
            codec.commitEquipment(initial, worn, key, receipt).get();
            assertThrows(java.util.concurrent.ExecutionException.class, () -> codec.commitEquipment(initial, worn, key, receipt).get());
            assertEquals(worn.customEquipment(), codec.load(uid).customEquipment());
            var fewer = worn.withoutEquipmentForPet("wolf");
            assertTrue(codec.commitEquipment(worn, fewer, null, null).get().isEmpty());
            assertEquals("gold", fewer.equipmentForPet("wolf:red", "helmet"));
            assertTrue(ledger.pending(uid, null).get().isEmpty());
            // Same-slot replacement with identical bytes must refund old item and consume new withdrawal
            var replacement = ledger.reserve(uid, key.pet(), key.name(), "gold").get();
            var replacedRights = codec.commitEquipment(fewer, fewer, key, replacement).get();
            assertEquals(1, replacedRights.size());
            assertTrue(ledger.transition(replacedRights.getFirst().id(), State.READY, State.GIVING, "alice").get());
            assertTrue(ledger.transition(replacedRights.getFirst().id(), State.GIVING, State.DONE, "alice").get());
            var rights = codec.commitEquipment(fewer, initial, null, null).get();
            assertEquals(rights, ledger.pending(uid, null).get());
            assertEquals(1, rights.size());
            returning = rights.getFirst().id();
            assertTrue(ledger.transition(returning, State.READY, State.GIVING, "alice").get());
            assertFalse(ledger.transition(returning, State.READY, State.GIVING, "alice").get());
            assertTrue(ledger.transition(returning, State.GIVING, State.READY, "full").get());
            assertTrue(ledger.transition(returning, State.READY, State.GIVING, "alice").get());
            var feed = ledger.reserve(uid, "wolf", "feed", "apple").get();
            assertTrue(ledger.transition(feed, State.TAKING, State.READY, "reject").get());
            assertFalse(ledger.transition(feed, State.TAKING, State.READY, "timeout").get());
            assertTrue(ledger.transition(feed, State.READY, State.GIVING, "Alice").get());
            assertTrue(ledger.transition(feed, State.GIVING, State.DONE, "Alice").get());
            interrupted = ledger.reserve(uid, "wolf", "feed", "apple").get();
        }
        try (var io = new BackgroundIoExecutor("restart", 3); var pool = new DatabasePool(db, io)) {
            var codec = new PetDatabaseCodec(pool, () -> cfg.core().settings());
            codec.migrate();
            var ledger = codec.ledger();
            assertTrue(ledger.pending(uid, null).get().isEmpty());
            assertEquals(2, ledger.pending(null, null).get().size());
            assertTrue(ledger.transition(returning, State.FROZEN, State.DONE, "Bob").get());
            assertTrue(ledger.transition(interrupted, State.FROZEN, State.READY, "Alice").get());
            assertFalse(ledger.transition(interrupted, State.FROZEN, State.READY, "Bob").get());
            assertEquals(1, ledger.pending(uid, null).get().size());
            assertTrue(ledger.transition(interrupted, State.READY, State.GIVING, "Steve").get());
            assertTrue(ledger.transition(interrupted, State.GIVING, State.DONE, "Steve").get());
            assertTrue(ledger.pending(null, interrupted).get().getFirst().review().contains("Alice"));
            assertTrue(ledger.pending(uid, null).get().isEmpty());
        }
        verifyTables(db, cfg, uid, interrupted);
    }

    @Test
    void rejectsInvalidOrAmbiguousTablesAndOversizedKeys() {
        for (String name : List.of("a;DROP", "a.b", "1pets", "sqlite_bad", "aether_schema_migrations", "x".repeat(39))) {
            assertThrows(IllegalArgumentException.class, () -> PetsConfig.tableNames(Map.of("users", name)));
        }
        assertThrows(IllegalArgumentException.class, () -> PetsConfig.tableNames(Map.of("typo", "abc")));
        assertThrows(IllegalArgumentException.class, () -> PetsConfig.tableNames(Map.of("users", "AETHER_PET_LOADOUTS")));
        assertEquals(128, new Slot("p".repeat(128), "helmet").pet().length());
        assertThrows(IllegalArgumentException.class, () -> new Slot("p".repeat(129), "helmet"));
    }

    private static void verifyTables(DatabaseConfig db, PetsConfig cfg, UUID owner, UUID known) throws Exception {
        var tables = Map.of("users", "Order", "equipment", "My_Loadouts", "operations", "My_Transfers");
        var other = new DatabaseConfig(db.dialect(), db.jdbcUrl(), db.username(), db.password(),
                db.readPoolSize(), db.busyTimeoutMs(), db.poolName(), tables);
        try (var io = new BackgroundIoExecutor("tenant", 2); var pool = new DatabasePool(other, io)) {
            var codec = new PetDatabaseCodec(pool, () -> cfg.core().settings());
            codec.migrate();
            var transfers = codec.ledger();
            assertTrue(transfers.pending(null, known).get().isEmpty());
            org.junit.jupiter.api.Assertions.assertNull(codec.load(owner));
            var slot = new Slot("wolf", "helmet");
            var user = codec.createDefault(owner, "Eve").withSelectedPet("wolf");
            codec.saveBatch(List.of(new com.aether.gameplay.player.PlayerDataCodec.DirtyEntry<>(owner, user)));
            String large = "b".repeat(100_000);
            var wearing = user.replace(slot, new Equipment(large, false, "diamond_helmet"));
            codec.commitEquipment(user, wearing, slot, null).get();
            assertEquals(wearing, codec.load(owner));
            var id = transfers.reserve(owner, slot.pet(), slot.name(), "gold").get();
            var cancelled = new java.util.concurrent.CompletableFuture<Boolean>();
            cancelled.cancel(false);
            var guarded = transfers.guard(id, transfers.inventory(id, State.TAKING, owner, cancelled));
            assertThrows(java.util.concurrent.ExecutionException.class, guarded::get);
            assertEquals(State.VOID, transfers.pending(null, id).get().getFirst().state());
            for (int i = 0; i < 51; i++) transfers.reserve(owner, slot.pet(), slot.name(), "gold").get();
            var first = transfers.page(1).get();
            var second = transfers.page(2).get();
            assertEquals(50, first.size());
            assertEquals(1, second.size());
            assertFalse(first.contains(second.getFirst()));
            assertTrue(first.getFirst().payload().isEmpty());
            assertTrue(transfers.page(3).get().isEmpty());
        }
    }
}
