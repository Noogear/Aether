package com.aether.sky.addon.oneblock;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.execution.ActionProgram;
import com.aether.core.execution.ConditionExpr;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.particle.ParticleFx;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.virtualblock.VirtualWorkstationKind;
import com.aether.sky.addon.oneblock.OneBlockConfig.BlockEntry;
import com.aether.sky.addon.oneblock.OneBlockConfig.ContainerSpec;
import com.aether.sky.addon.oneblock.OneBlockConfig.LootEntry;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.EntityType;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Unified immutable stage entry and milestone scheduling model supporting blocks, containers,
 * mob encounters, and scripted reward/encounter events under one extensible sealed hierarchy.
 */
@ThreadSafe
final class OneBlockStageModel {

    enum EntryKind { BLOCK, CONTAINER, MOB, EVENT }

    /** Fixed mob spawn entry inside a pack/squad encounter. */
    record MobPackEntry(EntityType type, int count) {
        MobPackEntry {
            Objects.requireNonNull(type, "type");
            if (count < 1 || count > 32) throw new IllegalArgumentException("Mob count must be 1..32: " + count);
        }
    }

    /** Precompiled weighted random mob pool (zero boxed allocations on pick). */
    record MobPool(List<EntityType> types, double[] cumulativeWeights, double totalWeight) {
        static final MobPool EMPTY = new MobPool(List.of(), new double[0], 0.0D);

        MobPool {
            types = List.copyOf(types);
            cumulativeWeights = cumulativeWeights.clone();
            if (types.size() != cumulativeWeights.length) {
                throw new IllegalArgumentException("MobPool types and cumulativeWeights size mismatch");
            }
        }

        boolean enabled() {
            return !types.isEmpty() && totalWeight > 0.0D;
        }

        @Nullable EntityType pickDeterministic(long seed) {
            if (!enabled()) return null;
            double target = OneBlockProgress.toUnitDouble(seed) * totalWeight;
            for (int i = 0; i < cumulativeWeights.length; i++) {
                if (target <= cumulativeWeights[i]) return types.get(i);
            }
            return types.getLast();
        }
    }

    /** Headless-safe potion buff payload resolved lazily against Paper's MOB_EFFECT registry. */
    record PotionBuff(Key effectKey, int durationTicks, int amplifier, boolean ambient, boolean particles) {
        PotionBuff {
            Objects.requireNonNull(effectKey, "effectKey");
            if (durationTicks < 1 || amplifier < 0) {
                throw new IllegalArgumentException("Invalid potion buff parameters");
            }
        }
    }

    /** Bundled platform {@link ParticleFx} burst specification. */
    record ParticleBurstSpec(ParticleFx.ParticleSpec spec, ParticleFx.BurstStyle style) {
        ParticleBurstSpec {
            Objects.requireNonNull(spec, "spec");
            Objects.requireNonNull(style, "style");
        }
    }

    /** Sealed root of every unified OneBlock pool or milestone entry. */
    sealed interface StageEntry permits BlockStageEntry, ContainerStageEntry, MobStageEntry, EventStageEntry {
        EntryKind kind();
        double weight();
        @Nullable ConditionExpr condition();
        @Nullable ActionProgram onAppear();
        @Nullable ActionProgram onBreak();
    }

    /** Natural or custom block entry with optional extra/replaced drops, XP, FX, and action hooks. */
    record BlockStageEntry(
            BlockEntry block,
            double weight,
            @Nullable MenuKind menuKind,
            @Nullable VirtualWorkstationKind workstationKind,
            @Nullable Component blockTitle,
            List<LootEntry> extraDrops,
            boolean replaceDrops,
            int bonusExp,
            @Nullable ParticleBurstSpec particle,
            @Nullable Sound sound,
            @Nullable ConditionExpr condition,
            @Nullable ActionProgram onAppear,
            @Nullable ActionProgram onBreak
    ) implements StageEntry {
        BlockStageEntry {
            Objects.requireNonNull(block, "block");
            extraDrops = List.copyOf(extraDrops);
            if (!(weight > 0.0D && Double.isFinite(weight)) || bonusExp < 0) {
                throw new IllegalArgumentException("Invalid BlockStageEntry weight or bonusExp");
            }
        }

        @Override public EntryKind kind() { return EntryKind.BLOCK; }
    }

    /** Container entry backed by {@link ContainerSpec} (supports random, centered, pattern, sequential). */
    record ContainerStageEntry(
            double weight,
            ContainerSpec container,
            @Nullable ConditionExpr condition,
            @Nullable ActionProgram onAppear,
            @Nullable ActionProgram onBreak
    ) implements StageEntry {
        ContainerStageEntry {
            Objects.requireNonNull(container, "container");
            if (!(weight > 0.0D && Double.isFinite(weight))) {
                throw new IllegalArgumentException("Invalid ContainerStageEntry weight: " + weight);
            }
        }

        @Override public EntryKind kind() { return EntryKind.CONTAINER; }
    }

    /** Mob encounter entry: camouflaged into a fallback block when {@code display == null}. */
    record MobStageEntry(
            double weight,
            @Nullable BlockEntry display,
            List<MobPackEntry> pack,
            MobPool randomPool,
            int bonusExp,
            @Nullable ParticleBurstSpec particle,
            @Nullable Sound sound,
            @Nullable ConditionExpr condition,
            @Nullable ActionProgram onAppear,
            @Nullable ActionProgram onBreak
    ) implements StageEntry {
        MobStageEntry {
            pack = List.copyOf(pack);
            Objects.requireNonNull(randomPool, "randomPool");
            if (!(weight > 0.0D && Double.isFinite(weight)) || bonusExp < 0) {
                throw new IllegalArgumentException("Invalid MobStageEntry weight or bonusExp");
            }
            if (pack.isEmpty() && !randomPool.enabled()) {
                throw new IllegalArgumentException("MobStageEntry requires pack or randomPool");
            }
        }

        @Override public EntryKind kind() { return EntryKind.MOB; }
    }

    /** Scriptable reward/encounter entry with typed drops, loot, mobs, buffs, FX, and actions. */
    record EventStageEntry(
            double weight,
            @Nullable BlockEntry display,
            List<ItemSpec> fixedDrops,
            List<LootEntry> loot,
            double[] lootCumulative,
            double lootTotal,
            int rolls,
            boolean uniqueLoot,
            List<MobPackEntry> mobPack,
            MobPool mobPool,
            List<PotionBuff> effects,
            int bonusExp,
            @Nullable ParticleBurstSpec particle,
            @Nullable Sound sound,
            @Nullable ConditionExpr condition,
            @Nullable ActionProgram onAppear,
            @Nullable ActionProgram onBreak
    ) implements StageEntry {
        EventStageEntry {
            fixedDrops = List.copyOf(fixedDrops);
            loot = List.copyOf(loot);
            lootCumulative = lootCumulative.clone();
            mobPack = List.copyOf(mobPack);
            Objects.requireNonNull(mobPool, "mobPool");
            effects = List.copyOf(effects);
            if (!(weight > 0.0D && Double.isFinite(weight)) || rolls < 0 || bonusExp < 0
                    || loot.size() != lootCumulative.length) {
                throw new IllegalArgumentException("Invalid EventStageEntry configuration");
            }
        }

        @Override public EntryKind kind() { return EntryKind.EVENT; }

        @Nullable LootEntry pickLoot(long seed, boolean @Nullable [] used) {
            if (loot.isEmpty() || lootTotal <= 0.0D) return null;
            if (used == null) return pickUnrestricted(seed);
            double eligible = 0.0D;
            for (int i = 0, n = loot.size(); i < n; i++) {
                if (!used[i]) eligible += loot.get(i).weight();
            }
            if (eligible <= 0.0D) return pickUnrestricted(seed);
            double target = OneBlockProgress.toUnitDouble(seed) * eligible;
            double acc = 0.0D;
            int chosen = -1;
            for (int i = 0, n = loot.size(); i < n; i++) {
                if (used[i]) continue;
                chosen = i;
                acc += loot.get(i).weight();
                if (target <= acc) break;
            }
            if (chosen < 0) return null;
            used[chosen] = true;
            return loot.get(chosen);
        }

        private LootEntry pickUnrestricted(long seed) {
            double target = OneBlockProgress.toUnitDouble(seed) * lootTotal;
            for (int i = 0; i < lootCumulative.length; i++) {
                if (target <= lootCumulative[i]) return loot.get(i);
            }
            return loot.getLast();
        }
    }

    /** Deterministic stage schedule selecting an entry or weighted entry pool on exact/periodic stages. */
    record MilestoneSpec(
            int[] exactStages,
            int interval,
            int offset,
            int fromStage,
            int toStage,
            int priority,
            boolean overlay,
            List<StageEntry> pool,
            double[] cumulativeWeights,
            double totalWeight,
            @Nullable ConditionExpr condition
    ) {
        MilestoneSpec {
            exactStages = exactStages.clone();
            Arrays.sort(exactStages);
            pool = List.copyOf(pool);
            cumulativeWeights = cumulativeWeights.clone();
            if (interval < 0 || offset < 0 || fromStage < 0 || toStage < 0
                    || pool.isEmpty() || pool.size() != cumulativeWeights.length || !(totalWeight > 0.0D)) {
                throw new IllegalArgumentException("Invalid MilestoneSpec");
            }
        }

        boolean matchesStage(int stage) {
            if (stage <= 0) return false;
            if (exactStages.length > 0 && Arrays.binarySearch(exactStages, stage) >= 0) {
                return true;
            }
            if (interval <= 0) return false;
            if (stage < fromStage) return false;
            if (toStage > 0 && stage > toStage) return false;
            int shifted = stage - offset;
            return shifted > 0 && (shifted % interval == 0);
        }

        StageEntry pickDeterministic(long seed) {
            if (pool.size() == 1) return pool.getFirst();
            double target = OneBlockProgress.toUnitDouble(seed) * totalWeight;
            for (int i = 0; i < cumulativeWeights.length; i++) {
                if (target <= cumulativeWeights[i]) return pool.get(i);
            }
            return pool.getLast();
        }
    }

    private OneBlockStageModel() {}
}
