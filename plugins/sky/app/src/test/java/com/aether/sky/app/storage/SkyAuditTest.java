package com.aether.sky.app.storage;

import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.sky.api.AuditLogService.AuditAction;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyEvents.Changed.Kind;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.domain.IslandStatus;
import com.aether.sky.domain.TriStateBitSet;
import net.kyori.adventure.key.Key;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

final class SkyAuditTest {
    @Test void auditFlushIncludesCustomRecordsAndMemberPermissionTargets(@TempDir Path dir) {
        try (var io = new BackgroundIoExecutor("audit", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("audit.db"), "sky"), io)) {
            var schema = new SkySchema(db);
            schema.migrate();
            var actor = UUID.randomUUID();
            var target = UUID.randomUUID();
            var island = new Island(UUID.randomUUID(), actor, "demo", new Island.Area(1, 0, 32, 3, 31, 80), "classic", 3);
            var data = new IslandData(island, IslandStatus.ACTIVE, 1, "test", 3);
            data.members().put(target, new IslandData.Member("member", TriStateBitSet.EMPTY));
            var next = data.copy();
            next.members().put(target, new IslandData.Member("member", TriStateBitSet.EMPTY.with(2, TriStateBitSet.Value.ALLOW)));
            db.writeTransactionVoid(s -> SkyAudit.change(s, schema, data, next, actor, Kind.SETTINGS));
            try (var audit = new SkyAudit(schema, io, error -> fail(error))) {
                audit.recordCustom(island.id(), actor, target, Key.key("test", "payment"), "25");
                var history = audit.recent(target, 10).join();
                assertEquals(2, history.size());
                assertTrue(history.stream().allMatch(r -> target.equals(r.target()) && actor.equals(r.actor())));
                assertTrue(history.stream().anyMatch(r -> AuditAction.PERMISSION.name().equals(r.action())));
                assertTrue(history.stream().anyMatch(r -> r.action().equals("test:payment") && r.detail().equals("25")));
                assertEquals(1, audit.recent(actor, 1).join().size());
                assertThrows(IllegalArgumentException.class, () -> audit.recent(actor, 101));
                assertThrows(IllegalArgumentException.class, () -> audit.recordCustom(island.id(), null, null,
                        Key.key("test", "long"), "a".repeat(1025)));
            }
        }
    }
}
