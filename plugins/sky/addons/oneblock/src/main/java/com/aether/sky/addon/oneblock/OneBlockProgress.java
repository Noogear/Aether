package com.aether.sky.addon.oneblock;

import com.aether.core.execution.ConditionExpr;
import com.aether.engine.text.MessageBundle;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.virtualblock.VirtualFurnaceKind;
import com.aether.engine.virtualblock.VirtualWorkstationKind;
import com.aether.sky.addon.oneblock.OneBlockBlockCache.ResolvedCustom;
import com.aether.sky.addon.oneblock.OneBlockConfig.BlockEntry;
import com.aether.sky.addon.oneblock.OneBlockConfig.ContainerSpec;
import com.aether.sky.addon.oneblock.OneBlockConfig.PhaseCatalog;
import com.aether.sky.addon.oneblock.OneBlockConfig.PhaseConfig;
import com.aether.sky.addon.oneblock.OneBlockConfig.Settings;
import com.aether.sky.addon.oneblock.OneBlockSpreadConfig.SpreadRule;
import com.aether.sky.addon.oneblock.OneBlockStageModel.BlockStageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.ContainerStageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.EventStageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.MilestoneSpec;
import com.aether.sky.addon.oneblock.OneBlockStageModel.MobStageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.StageEntry;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Deterministic per-(island, player) progress records, precompiled {@link StageView} hot-path
 * cache snapshot, and O(1) SplitMix64 unified entry &amp; milestone selection with anti-repeat.
 */
final class OneBlockProgress {

    private static final long GOLDEN_GAMMA = 0x9E3779B97F4A7C15L;
    private static final long MIX_1 = 0xBF58476D1CE4E5B9L;
    private static final long MIX_2 = 0x94D049BB133111EBL;
    private static final long MILESTONE_SALT = 0x517CC1B727220A95L;
    private static final long OVERLAY_SALT = 0x2545F4914F6CDD1DL;
    private static final long FALLBACK_SALT = 0x6C8E9CF570932BD5L;
    private static final double DOUBLE_UNIT = 1.0D / (1L << 53);
    private static final Predicate<@Nullable ConditionExpr> ALWAYS_TRUE = ignored -> true;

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
            StageEntry primaryEntry,
            @Nullable StageEntry overlayEntry,
            BlockEntry visualBlockEntry,
            @Nullable ResolvedCustom customBlock,
            BlockData blockData,
            @Nullable BlockData litBlockData,
            @Nullable MenuKind containerMenuKind,
            @Nullable VirtualFurnaceKind furnaceKind,
            @Nullable VirtualWorkstationKind workstationKind,
            @Nullable SpreadRule spreadRule,
            @Nullable ContainerSpec milestoneContainer,
            @Nullable Component containerTitle
    ) {
        boolean isLootMilestone() {
            return milestoneContainer != null;
        }
    }

    private OneBlockProgress() {}

    /** Selects the primary {@link StageEntry} for {@code stage}: highest-priority replace milestone or pool entry. */
    static StageEntry selectPrimaryEntry(
            UUID islandId, UUID playerId, int stage, PhaseConfig phase, Predicate<@Nullable ConditionExpr> condTest
    ) {
        for (MilestoneSpec ms : phase.replaceMilestones()) {
            if (ms.matchesStage(stage) && condTest.test(ms.condition())) {
                return ms.pickDeterministic(stageSeed(islandId, playerId, stage, MILESTONE_SALT));
            }
        }
        int idx = phase.hasConditionalEntries()
                ? selectConditionalPoolIndex(islandId, playerId, stage, phase, condTest)
                : selectUnconditionalPoolIndex(islandId, playerId, stage, phase);
        return phase.entryAt(idx);
    }

    /** Selects the highest-priority overlay milestone (e.g. camouflaged mob/event) for non-container stages. */
    static @Nullable StageEntry selectOverlayEntry(
            UUID islandId, UUID playerId, int stage, PhaseConfig phase,
            StageEntry primary, Predicate<@Nullable ConditionExpr> condTest
    ) {
        if (primary instanceof ContainerStageEntry) return null;
        for (MilestoneSpec ms : phase.overlayMilestones()) {
            if (ms.matchesStage(stage) && condTest.test(ms.condition())) {
                return ms.pickDeterministic(stageSeed(islandId, playerId, stage, OVERLAY_SALT));
            }
        }
        return null;
    }

    /** Resolves the concrete 1x1x1 full-cube display block for {@code primary} (camouflaging when needed). */
    static BlockEntry resolveVisualBlock(
            UUID islandId, UUID playerId, int stage, PhaseConfig phase, StageEntry primary
    ) {
        return switch (primary) {
            case BlockStageEntry b -> b.block();
            case ContainerStageEntry c -> BlockEntry.vanilla(c.container().block());
            case MobStageEntry m -> m.display() != null ? m.display() : fallbackVisual(islandId, playerId, stage, phase);
            case EventStageEntry ev -> ev.display() != null ? ev.display() : fallbackVisual(islandId, playerId, stage, phase);
        };
    }

    /** Convenience deterministic vanilla material resolver for unit tests without live conditions. */
    static @Nullable Material selectMaterial(UUID islandId, UUID playerId, int stage, PhaseConfig phase) {
        StageEntry primary = selectPrimaryEntry(islandId, playerId, stage, phase, ALWAYS_TRUE);
        return resolveVisualBlock(islandId, playerId, stage, phase, primary).vanillaMaterial();
    }

    private static BlockEntry fallbackVisual(UUID islandId, UUID playerId, int stage, PhaseConfig phase) {
        BlockStageEntry fb = phase.pickFallbackBlock(stageSeed(islandId, playerId, stage, FALLBACK_SALT));
        return fb != null ? fb.block() : BlockEntry.vanilla(Material.STONE);
    }

    private static int selectUnconditionalPoolIndex(UUID islandId, UUID playerId, int stage, PhaseConfig phase) {
        int poolSize = phase.entryCount();
        if (poolSize == 1) return 0;
        if (poolSize == 2) {
            int offset = (int) (stageSeed(islandId, playerId, 0, 7L) & 1L);
            return (offset + stage) & 1;
        }
        if ((stage & 1) == 0) {
            return pickIndex(phase, stageSeed(islandId, playerId, stage, 0L));
        }
        int left = hasReplaceMilestone(phase, stage - 1)
                ? -1 : pickIndex(phase, stageSeed(islandId, playerId, stage - 1, 0L));
        int right = hasReplaceMilestone(phase, stage + 1)
                ? -1 : pickIndex(phase, stageSeed(islandId, playerId, stage + 1, 0L));
        return pickIndexExcluding(phase, stageSeed(islandId, playerId, stage, 1L), left, right);
    }

    private static int selectConditionalPoolIndex(
            UUID islandId, UUID playerId, int stage, PhaseConfig phase, Predicate<@Nullable ConditionExpr> condTest
    ) {
        int n = phase.entryCount();
        double eligible = 0.0D;
        for (int i = 0; i < n; i++) {
            if (condTest.test(phase.entryAt(i).condition())) eligible += phase.weightAt(i);
        }
        if (eligible <= 0.0D) return pickIndex(phase, stageSeed(islandId, playerId, stage, 0L));
        double target = toUnitDouble(stageSeed(islandId, playerId, stage, 0L)) * eligible;
        double acc = 0.0D;
        int fallback = 0;
        for (int i = 0; i < n; i++) {
            if (!condTest.test(phase.entryAt(i).condition())) continue;
            fallback = i;
            acc += phase.weightAt(i);
            if (target <= acc) return i;
        }
        return fallback;
    }

    private static boolean hasReplaceMilestone(PhaseConfig phase, int stage) {
        for (MilestoneSpec ms : phase.replaceMilestones()) {
            if (ms.matchesStage(stage)) return true;
        }
        return false;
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
        int n = phase.entryCount();
        for (int i = 0; i < n; i++) {
            if (target <= phase.cumulativeAt(i)) return i;
        }
        return n - 1;
    }

    private static int pickIndexExcluding(PhaseConfig phase, long seed, int first, int second) {
        int n = phase.entryCount();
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
}
