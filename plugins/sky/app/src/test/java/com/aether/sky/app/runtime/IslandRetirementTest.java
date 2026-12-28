package com.aether.sky.app.runtime;

import com.aether.gameplay.economy.CurrencyId;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandBankService.Liquidation;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.domain.IslandStatus;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

final class IslandRetirementTest {
    @Test void settlementKeepsTheOriginalDestinationAcrossConfigurationChanges() {
        var view = new Island(UUID.randomUUID(), UUID.randomUUID(), "A",
                new Island.Area(1, 0, 32, 3, 31, 80), "classic", 7);
        var old = new IslandData(view, IslandStatus.MUTATING, 1, "classic", 42);
        for (var refund : new boolean[]{true, false}) {
            var terms = new Liquidation(CurrencyId.COINS, 500L, refund);
            var expected = new IslandRetirement.Decision(refund ? view.owner() : null, !refund, terms);
            var pending = expected.stage(old);
            assertTrue(old.meta().isEmpty());
            assertEquals(IslandStatus.SETTLING, pending.status());
            assertEquals(expected, IslandRetirement.Decision.read(pending.copy()));
            pending.meta().put("$liquidation", ":delete:coins:500:unknown");
            assertThrows(IllegalStateException.class, () -> IslandRetirement.Decision.read(pending));
        }
    }

    @Test void removingTheBankExtensionDoesNotHideASavedTreasury(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        try (var io = new com.aether.core.exec.BackgroundIoExecutor("bank-presence", 1);
             var db = new com.aether.core.db.DatabasePool(com.aether.core.db.DatabaseConfig.sqlite(dir.resolve("bank.db"), "sky"), io)) {
            var schema = new com.aether.sky.app.storage.SkySchema(db);
            schema.migrate();
            db.writeTransactionVoid(s -> {
                assertFalse(IslandRetirement.previouslyBanked(s, schema));
                s.execute("INSERT INTO " + schema.permissions + " VALUES('ISLAND','sky_bank:funds','',25)");
                assertTrue(IslandRetirement.previouslyBanked(s, schema));
            });
        }
    }
}
