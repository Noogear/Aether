package com.aether.sky.addon.oneblock.runtime;

import com.aether.core.execution.ConditionExpr;
import com.aether.engine.text.MessageBundle;
import com.aether.sky.addon.oneblock.runtime.OneBlockProgress.StageView;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.BlockEntry;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.PhaseConfig;
import com.aether.sky.addon.oneblock.stage.OneBlockSpreadConfig.SpreadConfig;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.StageEntry;
import com.aether.sky.addon.oneblock.storage.OneBlockLiveProgress;
import com.aether.sky.addon.oneblock.storage.OneBlockRun;
import com.aether.sky.api.Island;
import net.kyori.adventure.text.Component;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.function.Predicate;

/** Resolves tick-authoritative stage views and lock-free Netty outbound visual masks. */
final class OneBlockViewResolver {

    record NettyMask(BlockData mask, boolean needsWarmup) {}

    private final OneBlockBlockCache blockCache;
    private final OneBlockActionHost actions;
    private final @Nullable MessageBundle messages;

    OneBlockViewResolver(OneBlockBlockCache blockCache, OneBlockActionHost actions, @Nullable MessageBundle messages) {
        this.blockCache = blockCache;
        this.actions = actions;
        this.messages = messages;
    }

    NettyMask resolveNettyMask(
            int gen, long epoch, UUID islandId, UUID viewerId,
            @Nullable World world, int x, int y, int z, OneBlockLiveProgress live
    ) {
        long tagVer = live.run.game.tagSnapshot().version();
        var exact = live.exactPublishedMask(gen, epoch, tagVer);
        if (exact != null) return new NettyMask(exact.select(live.isFurnaceLit()), false);
        var snap = live.snapshot();
        if (snap.phase().hasConditions()) {
            var last = live.lastPublishedMask(gen, epoch);
            if (last != null) return new NettyMask(last.select(live.isFurnaceLit()), true);
            StageView fallback = computeStageView(gen, epoch, islandId, viewerId, null, world, x, y, z, live, snap, false);
            return new NettyMask(selectVisual(live, fallback), true);
        }
        StageView next = computeStageView(gen, epoch, islandId, viewerId, null, world, x, y, z, live, snap, false);
        live.cacheView(snap, tagVer, next);
        return new NettyMask(selectVisual(live, next), false);
    }

    StageView resolveCachedView(
            int gen, long epoch, UUID islandId, UUID playerId, @Nullable Player player,
            @Nullable World world, int x, int y, int z, OneBlockLiveProgress live
    ) {
        long tagVer = live.run.game.tagSnapshot().version();
        StageView cached = live.cachedView(gen, epoch, tagVer);
        if (cached != null) return cached;
        var snap = live.snapshot();
        StageView next = computeStageView(gen, epoch, islandId, playerId, player, world, x, y, z, live, snap, true);
        live.cacheView(snap, tagVer, next);
        return next;
    }

    void forecast(int gen, Player player, Island island, OneBlockLiveProgress live) {
        if (messages == null) return;
        if (!live.run.game.mineable(live.role)) {
            messages.send(player, "oneblock.sealed");
            return;
        }
        var preview = new OneBlockRun(live.run.game.copy()).anchor(live.role);
        preview.setProgress(live.minedCount(), live.stage());
        var area = island.area();
        long epoch = blockCache.currentEpoch();
        for (int index = 1; index <= live.run.game.rules.visual.preview && preview.run.game.mineable(live.role); index++) {
            var view = computeStageView(gen, epoch, island.id(), player.getUniqueId(), player,
                    player.getWorld(), area.anchorX(), area.baseY(), area.anchorZ(), preview, preview.snapshot(), true);
            player.sendMessage(messages.render("oneblock.forecast", index, view.phase().titleComponent(),
                    Component.translatable(view.blockData().getMaterial().translationKey())));
            preview.advanceStage();
        }
    }

    static BlockData selectVisual(OneBlockLiveProgress live, StageView view) {
        return live.isFurnaceLit() && view.litBlockData() != null ? view.litBlockData() : view.blockData();
    }

    private StageView computeStageView(
            int gen, long epoch, UUID islandId, UUID playerId, @Nullable Player player,
            @Nullable World world, int x, int y, int z, OneBlockLiveProgress live,
            OneBlockLiveProgress.AnchorSnapshot snap, boolean evaluateConditions
    ) {
        long minedCount = snap.minedCount();
        int stage = snap.stage();
        PhaseConfig phase = snap.phase();
        int local = snap.local();
        SpreadConfig spread = live.run.game.rules.spread;
        Predicate<@Nullable ConditionExpr> condTest = evaluateConditions && phase.hasConditions()
                ? actions.conditions(player, playerId, islandId, phase, minedCount, stage, world, x, y, z) : c -> true;
        UUID sequence = snap.sequence();
        StageEntry primary = OneBlockProgress.selectPrimaryEntry(sequence, playerId, local, phase, condTest, live);
        StageEntry overlay = OneBlockProgress.selectOverlayEntry(sequence, playerId, local, phase, primary, condTest);
        BlockEntry visual = OneBlockProgress.resolveVisualBlock(sequence, playerId, local, phase, primary);
        return blockCache.view(gen, epoch, stage, minedCount, phase, primary, overlay, visual, spread);
    }
}
