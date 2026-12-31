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
import com.aether.sky.addon.oneblock.OneBlockRanges.IntRange;
import com.aether.sky.addon.oneblock.OneBlockRanges.SoundSpec;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.EntityType;
import org.bukkit.inventory.ItemStack;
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
final class OneBlockStageModel {

    enum EntryKind { BLOCK, CONTAINER, MOB, EVENT }

    enum VanillaOverwrite { NONE, ITEMS, EXP, ALL }

    enum LootKind { ITEM, EMPTY, EXP }

    /** Fixed mob spawn entry inside a pack/squad encounter. */
    record MobPackEntry(EntityType type, IntRange count) {
        MobPackEntry {
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(count, "count");
            if (count.min() < 1 || count.max() > 32) {
                throw new IllegalArgumentException("Mob count must be 1..32: " + count);
            }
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
    record PotionBuff(Key effectKey, int durationTicks, int amplifier, boolean ambient, boolean particles, boolean icon) {
        PotionBuff {
            Objects.requireNonNull(effectKey, "effectKey");
            if (durationTicks < 1 || amplifier < 0) {
                throw new IllegalArgumentException("Invalid potion buff parameters");
            }
        }
    }

    /** Bundled platform {@link ParticleFx} burst specification with headless-safe material data support. */
    record ParticleBurstSpec(
            ParticleFx.ParticleSpec spec,
            ParticleFx.BurstStyle style,
            @Nullable Material deferredMaterial
    ) {
        ParticleBurstSpec {
            Objects.requireNonNull(spec, "spec");
            Objects.requireNonNull(style, "style");
        }

        ParticleBurstSpec(ParticleFx.ParticleSpec spec, ParticleFx.BurstStyle style) {
            this(spec, style, null);
        }

        ParticleFx.ParticleSpec resolvedSpec() {
            if (spec.data() != null || deferredMaterial == null || Bukkit.getServer() == null) return spec;
            Class<?> dataType = spec.particle().getDataType();
            Object data = dataType == BlockData.class ? deferredMaterial.createBlockData()
                    : (dataType == ItemStack.class ? ItemStack.of(deferredMaterial) : null);
            return data == null ? spec : new ParticleFx.ParticleSpec(spec.particle(), data, spec.viewRadius(), spec.priority());
        }
    }

    /** Sealed root of every unified OneBlock pool or milestone entry. */
    sealed interface StageEntry permits BlockStageEntry, ContainerStageEntry, MobStageEntry, EventStageEntry {
        EntryKind kind();
        double weight();
        List<String> tags();
        @Nullable ConditionExpr condition();
        @Nullable ActionProgram onAppear();
        @Nullable ActionProgram onBreak();
        boolean debug();
    }

    /** Natural or custom block entry with optional fixed drops, explicit vanilla overwrite, XP, FX, tags, and hooks. */
    record BlockStageEntry(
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
        BlockStageEntry {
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
    record ContainerStageEntry(
            double weight,
            ContainerSpec container,
            List<String> tags,
            @Nullable ConditionExpr condition,
            @Nullable ActionProgram onAppear,
            @Nullable ActionProgram onBreak,
            boolean debug
    ) implements StageEntry {
        ContainerStageEntry {
            Objects.requireNonNull(container, "container");
            tags = tags.isEmpty() ? List.of() : List.copyOf(tags);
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
            IntRange bonusExp,
            @Nullable ParticleBurstSpec particle,
            @Nullable SoundSpec sound,
            List<String> tags,
            @Nullable ConditionExpr condition,
            @Nullable ActionProgram onAppear,
            @Nullable ActionProgram onBreak,
            boolean debug
    ) implements StageEntry {
        MobStageEntry {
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
    record EventStageEntry(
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
            List<PotionBuff> effects,
            IntRange bonusExp,
            @Nullable ParticleBurstSpec particle,
            @Nullable SoundSpec sound,
            List<String> tags,
            @Nullable ConditionExpr condition,
            @Nullable ActionProgram onAppear,
            @Nullable ActionProgram onBreak,
            boolean debug
    ) implements StageEntry {
        EventStageEntry {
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

        @Nullable LootEntry pickLoot(long seed, boolean @Nullable [] used, Predicate<ConditionExpr> condTester) {
            return OneBlockConfig.drawLoot(loot, lootCumulative, lootTotal, seed, used, hasConditionalLoot, condTester);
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
            @Nullable ConditionExpr condition,
            boolean debug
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

        @Nullable StageEntry pickDeterministic(long seed, java.util.function.Predicate<@Nullable ConditionExpr> test) {
            var result = draw(seed, test);
            if (debug && result != null) OneBlockBreakSettler.LOG.info(
                    "[OneBlock Debug] milestone priority={} overlay={} selected={}", priority, overlay, result.kind());
            return result;
        }

        private @Nullable StageEntry draw(long seed, java.util.function.Predicate<@Nullable ConditionExpr> test) {
            if (pool.size() == 1) return test.test(pool.getFirst().condition()) ? pool.getFirst() : null;
            double weight = 0;
            long bits = 0;
            boolean[] large = pool.size() <= Long.SIZE ? null : new boolean[pool.size()];
            for (int i = 0; i < pool.size(); i++) {
                var entry = pool.get(i);
                if (!test.test(entry.condition())) continue;
                if (large == null) bits |= 1L << i;
                else large[i] = true;
                weight += entry.weight();
            }
            if (weight == 0) return null;
            double ticket = OneBlockProgress.toUnitDouble(seed) * weight;
            StageEntry last = null;
            for (int i = 0; i < pool.size(); i++) {
                var entry = pool.get(i);
                if (large == null ? (bits & (1L << i)) == 0 : !large[i]) continue;
                last = entry;
                ticket -= entry.weight();
                if (ticket <= 0) break;
            }
            return last;
        }
    }

    private OneBlockStageModel() {}
}
