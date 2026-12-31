package com.aether.sky.addon.oneblock.runtime;

import com.aether.engine.virtualblock.VirtualBlockProvider.BreakContext;
import com.aether.sky.addon.oneblock.runtime.OneBlockBlockCache.ResolvedCustom;
import com.aether.sky.addon.oneblock.runtime.OneBlockProgress.StageView;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.BlockStageEntry;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.ContainerStageEntry;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.EventStageEntry;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.MobStageEntry;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.StageEntry;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.VanillaOverwrite;
import com.aether.sky.api.Island;
import net.kyori.adventure.sound.Sound;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure reward and encounter settler invoked on regular OneBlock breaks to combine custom block
 * drops, explicit vanilla overwrite rules, mob spawns, scripted event effects, overlays, and hooks.
 */
public final class OneBlockBreakSettler {

    public static void trace(Player player, StageView before) {
        if (before.primaryEntry().debug()) {
            LOG.info("[OneBlock Debug] settle primary={} phase={} stage={} player={}",
                    before.primaryEntry().kind(), before.phase().id(), before.stage(), player.getName());
        }
    }

    public static final Logger LOG = LoggerFactory.getLogger(OneBlockBreakSettler.class);

    /** Internal OneBlock record {@code BreakRewards}. */
    public record BreakRewards(List<ItemStack> drops, boolean includeVanillaDrops, int bonusExp, boolean includeVanillaExp) {}

    private OneBlockBreakSettler() {}

    public static BreakRewards settle(
            BreakContext ctx, Island island, StageView before,
            OneBlockBlockCache blockCache, OneBlockActionHost actions
    ) {
        Player player = ctx.player();
        RewardAccumulator acc = new RewardAccumulator();
        settleCustomBlock(ctx, before.customBlock(), blockCache, acc);
        if (!ctx.creative()) {
            settlePrimary(ctx, island, before, actions, acc);
            settleOverlay(ctx, island, before, actions, acc);
        }
        actions.executeProgram(before.primaryEntry().onBreak(), player, island.id(), before.phase(),
                before.minedCount(), before.stage(), ctx.world(), ctx.x(), ctx.y(), ctx.z());
        return acc.build();
    }

    private static void settleCustomBlock(
            BreakContext ctx, @Nullable ResolvedCustom custom, OneBlockBlockCache blockCache, RewardAccumulator acc
    ) {
        if (custom == null) return;
        acc.suppressVanilla();
        if (!ctx.creative()) {
            acc.addDrops(blockCache.resolveDrops(
                    custom.entry(), ctx.world(), ctx.x(), ctx.y(), ctx.z(), ctx.player(), ctx.tool()));
        }
        Sound breakSound = custom.spec().breakSound();
        if (breakSound != null) {
            ctx.world().playSound(breakSound, ctx.x() + 0.5D, ctx.y() + 0.5D, ctx.z() + 0.5D);
        }
    }

    private static void settlePrimary(
            BreakContext ctx, Island island, StageView before, OneBlockActionHost actions, RewardAccumulator acc
    ) {
        Player player = ctx.player();
        long seed = OneBlockProgress.stageSeed(island.id(), player.getUniqueId(), before.stage(), 0xA24BAED4963EE407L);
        StageEntry primary = before.primaryEntry();
        trace(player, before);
        switch (primary) {
            case BlockStageEntry b -> {
                applyOverwrite(b.overwrite(), acc);
                acc.addDrops(actions.buildExtraDrops(b.fixedDrops(), player));
                acc.bonusExp += b.bonusExp().sample(seed);
                actions.emitFx(ctx.world(), ctx.x(), ctx.y(), ctx.z(), b.particle(), b.sound(), seed);
            }
            case MobStageEntry m -> {
                if (m.display() != null) acc.suppressVanilla();
                actions.spawnMobEntry(m, ctx.world(), ctx.x(), ctx.y(), ctx.z(), island.id(), player.getUniqueId(), before.stage());
                acc.bonusExp += m.bonusExp().sample(seed);
            }
            case EventStageEntry ev -> {
                if (ev.display() != null) acc.suppressVanilla();
                var out = actions.executeEventEntry(
                        ev, player, ctx.world(), ctx.x(), ctx.y(), ctx.z(), island.id(), before.phase(),
                        before.minedCount(), before.stage());
                acc.addDrops(out.drops());
                acc.bonusExp += ev.bonusExp().sample(seed) + out.lootExp();
            }
            case ContainerStageEntry ignored -> {}
        }
    }

    private static void applyOverwrite(VanillaOverwrite overwrite, RewardAccumulator acc) {
        switch (overwrite) {
            case NONE -> {}
            case ITEMS -> acc.includeVanillaDrops = false;
            case EXP -> acc.includeVanillaExp = false;
            case ALL -> acc.suppressVanilla();
        }
    }

    private static void settleOverlay(
            BreakContext ctx, Island island, StageView before, OneBlockActionHost actions, RewardAccumulator acc
    ) {
        StageEntry overlay = before.overlayEntry();
        if (overlay == null) return;
        Player player = ctx.player();
        long seed = OneBlockProgress.stageSeed(island.id(), player.getUniqueId(), before.stage(), 0x9FB21C651E98DF25L);
        if (overlay.debug()) {
            LOG.info("[OneBlock Debug] settle overlay={} phase={} stage={} player={}",
                    overlay.kind(), before.phase().id(), before.stage(), player.getName());
        }
        if (overlay instanceof MobStageEntry om) {
            actions.spawnMobEntry(om, ctx.world(), ctx.x(), ctx.y(), ctx.z(), island.id(), player.getUniqueId(), before.stage());
            acc.bonusExp += om.bonusExp().sample(seed);
        } else if (overlay instanceof EventStageEntry oev) {
            var out = actions.executeEventEntry(
                    oev, player, ctx.world(), ctx.x(), ctx.y(), ctx.z(), island.id(), before.phase(),
                    before.minedCount(), before.stage());
            acc.addDrops(out.drops());
            acc.bonusExp += oev.bonusExp().sample(seed) + out.lootExp();
        }
        actions.executeProgram(overlay.onBreak(), player, island.id(), before.phase(),
                before.minedCount(), before.stage(), ctx.world(), ctx.x(), ctx.y(), ctx.z());
    }

    private static final class RewardAccumulator {
        private @Nullable List<ItemStack> drops;
        private boolean includeVanillaDrops = true;
        private boolean includeVanillaExp = true;
        public int bonusExp;

        public void suppressVanilla() {
            includeVanillaDrops = false;
            includeVanillaExp = false;
        }

        public void addDrops(List<ItemStack> added) {
            if (added.isEmpty()) return;
            if (drops == null) drops = new ArrayList<>(added);
            else drops.addAll(added);
        }

        public BreakRewards build() {
            return new BreakRewards(drops == null ? List.of() : drops, includeVanillaDrops, bonusExp, includeVanillaExp);
        }
    }
}
