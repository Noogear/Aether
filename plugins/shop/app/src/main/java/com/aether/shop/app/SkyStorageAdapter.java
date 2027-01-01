package com.aether.shop.app;

import com.aether.shop.api.RegionLiquidationCoordinator;
import com.aether.sky.api.IslandProgression;
import com.aether.shop.api.ShopStorage.Region;
import com.aether.sky.api.IslandStorageParticipant;
import com.aether.sky.api.SkyService;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** 仅在 Sky 软绑定成功后解析此类，使用目标箱位的世界和岛屿。 */
final class SkyStorageAdapter implements IslandStorageParticipant, StorageBridge.Regions {
    private final SkyService sky;
    private final StorageBridge bridge;
    private final @Nullable RegionLiquidationCoordinator participant;
    private volatile StorageBridge.@Nullable Snapshot snapshot;

    SkyStorageAdapter(SkyService sky, StorageBridge bridge, @Nullable RegionLiquidationCoordinator participant) {
        this.sky = sky;
        this.bridge = bridge;
        this.participant = participant;
    }

    @Override public boolean standby() { return !sky.ready() && sky.profile() == null; }

    @Override public IslandStorageParticipant capture() {
        return new SkyStorageAdapter(sky, bridge, bridge.coordinator());
    }

    @Override public CompletableFuture<Void> prepareRecovery(UUID island) {
        return participant == null ? prepare(island) : participant.initialized().thenCompose(v -> prepare(island));
    }

    private CompletableFuture<Void> prepare(UUID island) {
        return bridge.snapshot(island, participant == null).thenAccept(next -> snapshot = next);
    }

    @Override public void finishRecovery(UUID island) { snapshot = null; }

    AetherShopPlugin.Progress progress(UUID player, UUID island, UUID world) {
        if (standby()) return AetherShopPlugin.NotApplicable.INSTANCE;
        if (!sky.ready()) return new AetherShopPlugin.NotReady("Sky loading");
        if (!(sky.profile() instanceof IslandProgression provider)) return AetherShopPlugin.NotApplicable.INSTANCE;
        return switch (provider.progress(player, island, world)) {
            case IslandProgression.NotApplicable ignored -> AetherShopPlugin.NotApplicable.INSTANCE;
            case IslandProgression.NotReady pending -> new AetherShopPlugin.NotReady(pending.reason());
            case IslandProgression.Resolved snapshot -> new AetherShopPlugin.Resolved(snapshot.stage());
        };
    }

    @Override public Region at(UUID player, UUID world, int x, int z) {
        if (!sky.ready()) return new Region(null, standby() && sky.worlds().stream().noneMatch(w -> w.getUID().equals(world)));
        var island = sky.at(world, x, z);
        if (island == null) return new Region(null, sky.worlds().stream().noneMatch(w -> w.getUID().equals(world)));
        return new Region(island.id(), sky.trusted(island.id(), player));
    }

    @Override public CompletableFuture<@Nullable Boolean> committed(UUID island, UUID operation) {
        return sky.ready() ? sky.islandStorage().committed(island, operation) : CompletableFuture.completedFuture(null);
    }

    @Override public CompletableFuture<Void> beforeIslandClear(Change change) {
        var island = change.handle().island();
        if (participant == null) return prepare(island);
        var kind = switch (change.kind()) {
            case UNDELETE -> RegionLiquidationCoordinator.Kind.KEEP;
            case TRANSFER -> RegionLiquidationCoordinator.Kind.TRANSFER;
            case RESET, DELETE, PURGE, ROLLBACK -> RegionLiquidationCoordinator.Kind.LIQUIDATE;
        };
        var id = change.handle().operation();
        return participant.stage(new RegionLiquidationCoordinator.Change(id, island, kind,
                change.owner(), change.successor(), change.trusted())).thenCompose(v -> prepare(island)
                .exceptionallyCompose(error -> participant.abort(id).thenCompose(done -> CompletableFuture.failedFuture(error))));
    }

    @Override public CompletableFuture<Void> commitLiquidation(LiquidationHandle handle) {
        if (participant == null) {
            return prepare(handle.island());
        }
        return participant.commit(handle.operation());
    }

    @Override public CompletableFuture<Void> abortLiquidation(LiquidationHandle handle) {
        if (participant == null) {
            return prepare(handle.island());
        }
        return participant.abort(handle.operation());
    }

    @Override public boolean shouldStripRestoredContainer(UUID island, UUID world, int x, int y, int z, long captured) {
        var capturedRows = snapshot;
        if (capturedRows == null || !island.equals(capturedRows.island())) throw new IllegalStateException("Island not prepared");
        return capturedRows.strip(world, x, y, z, captured);
    }
}
