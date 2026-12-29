package com.aether.sky.addon.oneblock;

import com.aether.engine.virtualblock.VirtualBlockProvider.BreakContext;
import com.aether.sky.addon.oneblock.OneBlockBlockCache.ResolvedCustom;
import com.aether.sky.addon.oneblock.OneBlockProgress.StageView;
import com.aether.sky.addon.oneblock.OneBlockStageModel.BlockStageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.ContainerStageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.EventStageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.MobStageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.StageEntry;
import com.aether.sky.api.Island;
import net.kyori.adventure.sound.Sound;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure reward and encounter settler invoked on regular OneBlock breaks to combine custom block
 * drops, entry extra drops, mob spawns, scripted event effects, overlay milestones, and actions.
 */
final class OneBlockBreakSettler {

    record BreakRewards(List<ItemStack> drops, boolean includeVanillaDrops, int bonusExp, boolean includeVanillaExp) {}

    private OneBlockBreakSettler() {}

    static BreakRewards settle(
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
        switch (before.primaryEntry()) {
            case BlockStageEntry b -> {
                if (b.replaceDrops()) acc.suppressVanilla();
                acc.addDrops(actions.buildExtraDrops(b.extraDrops(), player));
                acc.bonusExp += b.bonusExp();
                actions.emitFx(ctx.world(), ctx.x(), ctx.y(), ctx.z(), b.particle(), b.sound());
            }
            case MobStageEntry m -> {
                if (m.display() != null) acc.suppressVanilla();
                actions.spawnMobEntry(m, ctx.world(), ctx.x(), ctx.y(), ctx.z(), island.id(), player.getUniqueId(), before.stage());
                acc.bonusExp += m.bonusExp();
            }
            case EventStageEntry ev -> {
                if (ev.display() != null) acc.suppressVanilla();
                acc.addDrops(actions.executeEventEntry(
                        ev, player, ctx.world(), ctx.x(), ctx.y(), ctx.z(), island.id(), before.stage()));
                acc.bonusExp += ev.bonusExp();
            }
            case ContainerStageEntry ignored -> {}
        }
    }

    private static void settleOverlay(
            BreakContext ctx, Island island, StageView before, OneBlockActionHost actions, RewardAccumulator acc
    ) {
        StageEntry overlay = before.overlayEntry();
        if (overlay == null) return;
        Player player = ctx.player();
        if (overlay instanceof MobStageEntry om) {
            actions.spawnMobEntry(om, ctx.world(), ctx.x(), ctx.y(), ctx.z(), island.id(), player.getUniqueId(), before.stage());
            acc.bonusExp += om.bonusExp();
        } else if (overlay instanceof EventStageEntry oev) {
            acc.addDrops(actions.executeEventEntry(
                    oev, player, ctx.world(), ctx.x(), ctx.y(), ctx.z(), island.id(), before.stage()));
            acc.bonusExp += oev.bonusExp();
        }
        actions.executeProgram(overlay.onBreak(), player, island.id(), before.phase(),
                before.minedCount(), before.stage(), ctx.world(), ctx.x(), ctx.y(), ctx.z());
    }

    private static final class RewardAccumulator {
        private @Nullable List<ItemStack> drops;
        private boolean includeVanillaDrops = true;
        private boolean includeVanillaExp = true;
        int bonusExp;

        void suppressVanilla() {
            includeVanillaDrops = false;
            includeVanillaExp = false;
        }

        void addDrops(List<ItemStack> added) {
            if (added.isEmpty()) return;
            if (drops == null) drops = new ArrayList<>(added);
            else drops.addAll(added);
        }

        BreakRewards build() {
            return new BreakRewards(drops == null ? List.of() : drops, includeVanillaDrops, bonusExp, includeVanillaExp);
        }
    }
}
