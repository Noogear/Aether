package com.aether.sky.app.runtime;

import com.aether.engine.runtime.AetherServiceHub;
import com.aether.sky.api.IslandBankService;
import com.aether.sky.app.player.SkyPlayers;
import com.aether.sky.app.storage.SkyArchive;
import com.aether.sky.app.storage.SkyAudit;
import com.aether.sky.app.storage.SkySchema;
import com.aether.sky.app.world.IslandSlotCleaner;

import java.util.concurrent.CompletableFuture;

/** Services bound to the active Sky database. */
public record SkyStorage(SkySchema tables, SkyArchive archive, SkyPlayers players, IslandSlotCleaner cleaner,
                         SkyAudit audit, IslandRetention retention) {
    public CompletableFuture<Void> flushAsync() {
        var bank = AetherServiceHub.find(IslandBankService.class);
        return CompletableFuture.allOf(players.store.flushAsync(), audit.flushAsync(), retention.flushAsync(),
                bank == null ? CompletableFuture.completedFuture(null) : bank.flushAsync());
    }
}
