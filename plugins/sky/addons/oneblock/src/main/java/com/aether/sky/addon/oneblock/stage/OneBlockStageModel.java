package com.aether.sky.addon.oneblock.stage;

import com.aether.core.config.WeightedPool;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.execution.ActionProgram;
import com.aether.core.execution.ConditionExpr;
import com.aether.core.math.IntRange;
import com.aether.core.math.SeedMath;
import com.aether.engine.fx.ParticleBurstSpec;
import com.aether.engine.fx.PotionSpec;
import com.aether.engine.fx.SoundSpec;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.virtualblock.VirtualWorkstationKind;
import com.aether.sky.addon.oneblock.runtime.OneBlockBreakSettler;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.BlockEntry;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.ContainerSpec;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.LootEntry;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.EntityType;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Unified immutable stage entry and milestone scheduling model supporting blocks, containers,
 * mob encounters, and scripted reward/encounter events under one extensible sealed hierarchy.
 */
@ThreadSafe
public final class OneBlockStageModel {

    /** Internal OneBlock enum {@code EntryKind}. */
    public enum EntryKind { BLOCK, CONTAINER, MOB, EVENT }

    /** Internal OneBlock enum {@code VanillaOverwrite}. */
    public enum VanillaOverwrite { NONE, ITEMS, EXP, ALL }

    /** Internal OneBlock enum {@code LootKind}. */
    public enum LootKind { ITEM, EMPTY, EXP }

    /** Fixed mob spawn entry inside a pack/squad encounter. */
    public record MobPackEntry(EntityType type, IntRange count) {
        public MobPackEntry {
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(count, "count");
            if (count.min() < 1 || count.max() > 32) {
                throw new IllegalArgumentException("Mob count must be 1..32: " + count);
            }
        }
    }

    /** Precompiled weighted random mob pool (zero boxed allocations on pick). */
    public record MobPool(List<EntityType> types, double[] cumulativeWeights, double totalWeight) {
        public static final MobPool EMPTY = new MobPool(List.of(), new double[0], 0.0D);

        public MobPool {
            types = List.copyOf(types);
            cumulativeWeights = cumulativeWeights.clone();
            if (types.size() != cumulativeWeights.length) {
                throw new IllegalArgumentException("MobPool types and cumulativeWeights size mismatch");
            }
        }

        public boolean enabled() {
            return !types.isEmpty() && totalWeight > 0.0D;
        }

        public @Nullable EntityType pickDeterministic(long seed) {
            if (!enabled()) return null;
            double target = SeedMath.unit(seed) * totalWeight;
            return types.get(WeightedPool.index(cumulativeWeights, target));
        }
    }

    /** Sealed root of every unified OneBlock pool or milestone entry. */
    public sealed interface StageEntry extends WeightedPool.Entry<@Nullable ConditionExpr>
            permits BlockStageEntry, ContainerStageEntry, MobStageEntry, EventStageEntry {
        public EntryKind kind();
        @Override default boolean eligible(Predicate<@Nullable ConditionExpr> test) {
            return test.test(condition());
        }
        public List<String> tags();
        public @Nullable ConditionExpr condition();
        public @Nullable ActionProgram onAppear();
        public @Nullable ActionProgram onBreak();
        public boolean debug();
    }

    /** Natural or custom block entry with optional fixed drops, explicit vanilla overwrite, XP, FX, tags, and hooks. */
    public record BlockStageEntry(
            BlockEntry block,
            double weight,
            @Nullable MenuKind menuKind,
            @Nullable VirtualWorkstationKind workstationKind,
            @Nullable Component blockTitle,
            List<ItemSpec> fixedDrops,
            VanillaOverwrite overwrite,
            IntRange bonusExp,
            @Nullable ParticleBurstSpec particle,
            @Nullable SoundSpec sound,
            List<String> tags,
            @Nullable ConditionExpr condition,
            @Nullable ActionProgram onAppear,
            @Nullable ActionProgram onBreak,
            boolean debug
    ) implements StageEntry {
        public BlockStageEntry {
            Objects.requireNonNull(block, "block");
            Objects.requireNonNull(overwrite, "overwrite");
            Objects.requireNonNull(bonusExp, "bonusExp");
            fixedDrops = List.copyOf(fixedDrops);
            tags = tags.isEmpty() ? List.of() : List.copyOf(tags);
            if (!(weight > 0.0D && Double.isFinite(weight)) || bonusExp.min() < 0) {
                throw new IllegalArgumentException("Invalid BlockStageEntry weight or bonusExp");
            }
        }

        @Override public EntryKind kind() { return EntryKind.BLOCK; }
    }

    /** Container entry backed by {@link ContainerSpec} (supports random, centered, pattern, sequential). */
    public record ContainerStageEntry(
            double weight,
            ContainerSpec container,
            List<String> tags,
            @Nullable ConditionExpr condition,
            @Nullable ActionProgram onAppear,
            @Nullable ActionProgram onBreak,
            boolean debug
    ) implements StageEntry {
        public ContainerStageEntry {
            Objects.requireNonNull(container, "container");
            tags = tags.isEmpty() ? List.of() : List.copyOf(tags);
            if (!(weight > 0.0D && Double.isFinite(weight))) {
                throw new IllegalArgumentException("Invalid ContainerStageEntry weight: " + weight);
            }
        }

        @Override public EntryKind kind() { return EntryKind.CONTAINER; }
    }

    /** Mob encounter entry: camouflaged into a fallback block when {@code display == null}. */
    public record MobStageEntry(
            double weight,
            @Nullable BlockEntry display,
            List<MobPackEntry> pack,
            MobPool randomPool,
            IntRange bonusExp,
            @Nullable ParticleBurstSpec particle,
            @Nullable SoundSpec sound,
            List<String> tags,
            @Nullable ConditionExpr condition,
            @Nullable ActionProgram onAppear,
            @Nullable ActionProgram onBreak,
            boolean debug
    ) implements StageEntry {
        public MobStageEntry {
            pack = List.copyOf(pack);
            Objects.requireNonNull(randomPool, "randomPool");
            Objects.requireNonNull(bonusExp, "bonusExp");
            tags = tags.isEmpty() ? List.of() : List.copyOf(tags);
            if (!(weight > 0.0D && Double.isFinite(weight)) || bonusExp.min() < 0) {
                throw new IllegalArgumentException("Invalid MobStageEntry weight or bonusExp");
            }
            if (pack.isEmpty() && !randomPool.enabled()) {
                throw new IllegalArgumentException("MobStageEntry requires pack or randomPool");
            }
        }

        @Override public EntryKind kind() { return EntryKind.MOB; }
    }

    /** Scriptable reward/encounter entry with typed drops, conditional loot, mobs, buffs, FX, tags, and hooks. */
    public record EventStageEntry(
            double weight,
            @Nullable BlockEntry display,
            List<ItemSpec> fixedDrops,
            List<LootEntry> loot,
            double[] lootCumulative,
            double lootTotal,
            boolean hasConditionalLoot,
            IntRange rolls,
            boolean uniqueLoot,
            List<MobPackEntry> mobPack,
            MobPool mobPool,
            List<PotionSpec> effects,
            IntRange bonusExp,
            @Nullable ParticleBurstSpec particle,
            @Nullable SoundSpec sound,
            List<String> tags,
            @Nullable ConditionExpr condition,
            @Nullable ActionProgram onAppear,
            @Nullable ActionProgram onBreak,
            boolean debug
    ) implements StageEntry {
        public EventStageEntry {
            fixedDrops = List.copyOf(fixedDrops);
            loot = List.copyOf(loot);
            lootCumulative = lootCumulative.clone();
            Objects.requireNonNull(rolls, "rolls");
            Objects.requireNonNull(bonusExp, "bonusExp");
            mobPack = List.copyOf(mobPack);
            Objects.requireNonNull(mobPool, "mobPool");
            effects = List.copyOf(effects);
            tags = tags.isEmpty() ? List.of() : List.copyOf(tags);
            if (!(weight > 0.0D && Double.isFinite(weight)) || rolls.min() < 0 || bonusExp.min() < 0
                    || loot.size() != lootCumulative.length) {
                throw new IllegalArgumentException("Invalid EventStageEntry configuration");
            }
        }

        @Override public EntryKind kind() { return EntryKind.EVENT; }

        public @Nullable LootEntry pickLoot(long seed, boolean @Nullable [] used, Predicate<ConditionExpr> condTester) {
            return OneBlockConfig.drawLoot(loot, lootCumulative, lootTotal, seed, used, hasConditionalLoot, condTester);
        }
    }

    /** Deterministic stage schedule selecting an entry or weighted entry pool on exact/periodic stages. */
    public record MilestoneSpec(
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
            @Nullable ConditionExpr condition,
            boolean debug
    ) {
        public MilestoneSpec {
            exactStages = exactStages.clone();
            Arrays.sort(exactStages);
            pool = List.copyOf(pool);
            cumulativeWeights = cumulativeWeights.clone();
            if (interval < 0 || offset < 0 || fromStage < 0 || toStage < 0
                    || pool.isEmpty() || pool.size() != cumulativeWeights.length || !(totalWeight > 0.0D)) {
                throw new IllegalArgumentException("Invalid MilestoneSpec");
            }
        }

        public boolean matchesStage(int stage) {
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

        public @Nullable StageEntry pickDeterministic(long seed, java.util.function.Predicate<@Nullable ConditionExpr> test) {
            int index = WeightedPool.filteredIndex(pool, SeedMath.unit(seed), null, test);
            var result = index < 0 ? null : pool.get(index);
            if (debug && result != null) OneBlockBreakSettler.LOG.info(
                    "[OneBlock Debug] milestone priority={} overlay={} selected={}", priority, overlay, result.kind());
            return result;
        }
    }

    private OneBlockStageModel() {}
}
