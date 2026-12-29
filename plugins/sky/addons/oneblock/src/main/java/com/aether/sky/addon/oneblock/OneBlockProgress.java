package com.aether.sky.addon.oneblock;

import com.aether.engine.text.MessageBundle;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.virtualblock.VirtualFurnaceKind;
import com.aether.engine.virtualblock.VirtualWorkstationKind;
import com.aether.sky.addon.oneblock.OneBlockBlockCache.ResolvedCustom;
import com.aether.sky.addon.oneblock.OneBlockConfig.BlockEntry;
import com.aether.sky.addon.oneblock.OneBlockConfig.PhaseCatalog;
import com.aether.sky.addon.oneblock.OneBlockConfig.PhaseConfig;
import com.aether.sky.addon.oneblock.OneBlockConfig.Settings;
import com.aether.sky.addon.oneblock.OneBlockSpreadConfig.SpreadRule;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;

/**
 * Deterministic per-(island, player) progress records, precompiled {@link StageView} hot-path
 * cache snapshot, and O(1) SplitMix64 block selection with zero adjacent repeats.
 */
final class OneBlockProgress {

    static final int CONTAINER_MILESTONE_INDEX = -1;

    private static final long GOLDEN_GAMMA = 0x9E3779B97F4A7C15L;
    private static final long MIX_1 = 0xBF58476D1CE4E5B9L;
    private static final long MIX_2 = 0x94D049BB133111EBL;
    private static final double DOUBLE_UNIT = 1.0D / (1L << 53);

    record ProgressRecord(
            UUID islandId,
            UUID playerId,
            long minedCount,
            int stage,
            int containerStage,
            byte @Nullable [] containerBlob
    ) {
        ProgressRecord {
            Objects.requireNonNull(islandId, "islandId");
            Objects.requireNonNull(playerId, "playerId");
            if (minedCount < 0L || stage < 0) {
                throw new IllegalArgumentException("minedCount and stage must be >= 0");
            }
            containerBlob = containerBlob == null ? null : containerBlob.clone();
        }
    }

    /** Precompiled immutable snapshot cached on {@link OneBlockLiveProgress} for direct hot-path reads. */
    record StageView(
            int configGen,
            long blockEpoch,
            int stage,
            long minedCount,
            PhaseConfig phase,
            BlockEntry blockEntry,
            @Nullable ResolvedCustom customBlock,
            BlockData blockData,
            @Nullable BlockData litBlockData,
            @Nullable MenuKind containerMenuKind,
            @Nullable VirtualFurnaceKind furnaceKind,
            @Nullable VirtualWorkstationKind workstationKind,
            @Nullable SpreadRule spreadRule,
            boolean isLootMilestone,
            @Nullable Component containerTitle
    ) {}

    private OneBlockProgress() {}

    /**
     * Returns {@link #CONTAINER_MILESTONE_INDEX} for a container milestone stage, or the O(1)
     * index into {@code phase}'s precompiled block arrays with zero adjacent repeats.
     */
    static int selectBlockIndex(UUID islandId, UUID playerId, int stage, PhaseConfig phase) {
        if (phase.isContainerStage(stage)) {
            return CONTAINER_MILESTONE_INDEX;
        }
        int poolSize = phase.blockCount();
        if (poolSize == 1) return 0;
        if (poolSize == 2) {
            int offset = (int) (stageSeed(islandId, playerId, 0, 7L) & 1L);
            return (offset + stage) & 1;
        }
        if ((stage & 1) == 0) {
            return pickIndex(phase, stageSeed(islandId, playerId, stage, 0L));
        }
        int left = phase.isContainerStage(stage - 1)
                ? -1 : pickIndex(phase, stageSeed(islandId, playerId, stage - 1, 0L));
        int right = phase.isContainerStage(stage + 1)
                ? -1 : pickIndex(phase, stageSeed(islandId, playerId, stage + 1, 0L));
        return pickIndexExcluding(phase, stageSeed(islandId, playerId, stage, 1L), left, right);
    }

    /** Convenience material resolver delegating to {@link #selectBlockIndex}. */
    static @Nullable Material selectMaterial(UUID islandId, UUID playerId, int stage, PhaseConfig phase) {
        int idx = selectBlockIndex(islandId, playerId, stage, phase);
        return idx == CONTAINER_MILESTONE_INDEX ? phase.container().block() : phase.blockAt(idx);
    }

    static long stageSeed(UUID islandId, UUID playerId, int stage, long salt) {
        long h = islandId.getMostSignificantBits() ^ Long.rotateLeft(islandId.getLeastSignificantBits(), 17);
        h = splitMix64(h ^ playerId.getMostSignificantBits());
        h = splitMix64(h ^ playerId.getLeastSignificantBits());
        h = splitMix64(h ^ (stage * GOLDEN_GAMMA));
        return splitMix64(h ^ (salt * MIX_1));
    }

    static long splitMix64(long z) {
        z += GOLDEN_GAMMA;
        z = (z ^ (z >>> 30)) * MIX_1;
        z = (z ^ (z >>> 27)) * MIX_2;
        return z ^ (z >>> 31);
    }

    static double toUnitDouble(long bits) {
        return (bits >>> 11) * DOUBLE_UNIT;
    }

    private static int pickIndex(PhaseConfig phase, long seed) {
        double target = toUnitDouble(seed) * phase.totalWeight();
        int n = phase.blockCount();
        for (int i = 0; i < n; i++) {
            if (target <= phase.cumulativeAt(i)) return i;
        }
        return n - 1;
    }

    private static int pickIndexExcluding(PhaseConfig phase, long seed, int first, int second) {
        int n = phase.blockCount();
        double eligible = phase.totalWeight();
        if (first >= 0) eligible -= phase.weightAt(first);
        if (second >= 0 && second != first) eligible -= phase.weightAt(second);
        double target = toUnitDouble(seed) * eligible;
        double acc = 0.0D;
        int fallback = 0;
        for (int i = 0; i < n; i++) {
            if (i == first || i == second) continue;
            fallback = i;
            acc += phase.weightAt(i);
            if (target <= acc) return i;
        }
        return fallback;
    }

    static void notifyProgress(
            MessageBundle messages, PhaseCatalog catalog, Settings settings,
            Player player, PhaseConfig beforePhase, StageView after
    ) {
        PhaseConfig afterPhase = after.phase();
        long minedCount = after.minedCount();
        boolean phasedUp = beforePhase != afterPhase;
        if (phasedUp) {
            player.sendMessage(messages.render("oneblock.phase-up", afterPhase.titleComponent(), minedCount));
        }
        if (after.isLootMilestone()) {
            messages.send(player, "oneblock.container-hint");
        }
        int interval = settings.actionBarInterval();
        if (phasedUp || (interval > 0 && (minedCount % interval == 0))) {
            PhaseConfig next = catalog.nextPhase(afterPhase);
            if (next != null) {
                long remaining = Math.max(0L, next.unlockAt() - minedCount);
                player.sendActionBar(messages.render("oneblock.actionbar-next",
                        afterPhase.titleComponent(), minedCount, remaining));
            } else {
                player.sendActionBar(messages.render("oneblock.actionbar",
                        afterPhase.titleComponent(), minedCount));
            }
        }
    }

    static void spawnMilestoneMob(
            World world, int x, int y, int z, UUID islandId, UUID playerId, int stage, PhaseConfig phase
    ) {
        long seed = stageSeed(islandId, playerId, stage, 0x2545F4914F6CDD1DL);
        EntityType type = phase.mob().pickDeterministic(seed);
        if (type == null || !type.isSpawnable()) return;
        world.spawnEntity(new Location(world, x + 0.5D, y + 1.05D, z + 0.5D), type);
    }
}
