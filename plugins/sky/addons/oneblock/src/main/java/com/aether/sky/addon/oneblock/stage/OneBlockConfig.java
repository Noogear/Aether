package com.aether.sky.addon.oneblock.stage;

import com.aether.core.config.WeightedPool;
import com.aether.core.execution.ActionProgram;
import com.aether.core.execution.ConditionExpr;
import com.aether.core.math.IntRange;
import com.aether.core.math.SeedMath;
import com.aether.engine.fx.ParticleBurstSpec;
import com.aether.engine.fx.SoundSpec;
import com.aether.engine.fx.YamlFxCodec;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.item.Materials;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.ui.menu.MenuLayout.CenterSpacing;
import com.aether.engine.virtualblock.VirtualBlockTypes;
import com.aether.engine.virtualblock.VirtualFurnaceKind;
import com.aether.sky.addon.oneblock.runtime.OneBlockBreakSettler;
import com.aether.sky.addon.oneblock.stage.OneBlockContainerLayout.FixedItem;
import com.aether.sky.addon.oneblock.stage.OneBlockContainerLayout.LayoutMode;
import com.aether.sky.addon.oneblock.stage.OneBlockContainerLayout.PatternSpec;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.BlockStageEntry;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.LootKind;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.MilestoneSpec;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.StageEntry;
import com.aether.sky.api.GameModeProfile.Blueprint;
import com.aether.sky.api.GameModeProfile.Dimension;
import com.aether.sky.api.GameModeProfile.Grid;
import com.aether.sky.api.GameModeProfile.Placement;
import com.aether.sky.api.GameModeProfile.Spawn;
import com.aether.sky.api.GameModeProfileCodecs;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Pure immutable OneBlock configuration model with precompiled per-phase unified entry arrays,
 * flexible multi-layout container specs, conditional loot pools, and priority-ordered milestones.
 */
public final class OneBlockConfig {
    public static final YamlFxCodec FX = new YamlFxCodec(24, 12, 0.4F, 0.05F, 0.9F, 1.0F);

    public static final Spawn DEFAULT_SPAWN = new Spawn(0, 1, 0, 0, 0);
    public static final Placement DEFAULT_PLACEMENT = GameModeProfileCodecs.defaultPlacement(DEFAULT_SPAWN, true);
    public static final String DEFAULT_CONTAINER_TITLE = "<gold>Supply Barrel";

    /** Precompiled block entry representing either a vanilla full-cube material or a custom block ID. */
    public record BlockEntry(
            @Nullable Material vanillaMaterial,
            @Nullable String customBlockId,
            Map<String, String> customProperties
    ) {
        public BlockEntry {
            customProperties = customProperties.isEmpty() ? Map.of() : Map.copyOf(customProperties);
            if ((vanillaMaterial == null) == (customBlockId == null)) {
                throw new IllegalArgumentException("BlockEntry requires exactly one of vanillaMaterial or customBlockId");
            }
        }

        public static BlockEntry vanilla(Material material) {
            return new BlockEntry(Objects.requireNonNull(material, "material"), null, Map.of());
        }

        public static BlockEntry custom(String customBlockId, Map<String, String> properties) {
            return new BlockEntry(null, Objects.requireNonNull(customBlockId, "customBlockId"), properties);
        }

        public boolean isCustom() {
            return customBlockId != null;
        }
    }

    /** Explicit weighted loot entry supporting {@code item}, {@code empty}, and {@code exp} with optional condition and amount range. */
    public record LootEntry(
            LootKind kind,
            double weight,
            @Nullable ItemSpec item,
            @Nullable IntRange amount,
            @Nullable IntRange exp,
            @Nullable ConditionExpr condition,
            boolean debug
    ) implements WeightedPool.Entry<ConditionExpr> {
        public LootEntry {
            Objects.requireNonNull(kind, "kind");
            if (!(weight > 0.0D && Double.isFinite(weight))) {
                throw new IllegalArgumentException("Loot weight must be positive and finite: " + weight);
            }
            if (kind == LootKind.ITEM && item == null) throw new IllegalArgumentException("Item loot requires item");
            if (kind == LootKind.EXP && (exp == null || exp.min() < 1)) {
                throw new IllegalArgumentException("Exp loot requires positive exp range");
            }
        }

        @Override public boolean eligible(Predicate<ConditionExpr> test) {
            return condition == null || test.test(condition);
        }

        public @Nullable ItemSpec resolveItem(long seed) {
            if (kind != LootKind.ITEM || item == null) return null;
            if (amount == null) return item;
            int sampled = amount.sample(seed);
            if (sampled == item.amount()) return item;
            return new ItemSpec(
                    item.material(), item.customItemId(), sampled,
                    item.explicitBase(), true, item.text(), item.rawComponents(), item.removeComponents()
            );
        }
    }

    /** Multi-layout container specification supporting random, centered, pattern, and sequential fills. */
    public record ContainerSpec(
            Material block,
            MenuKind menuKind,
            String title,
            Component titleComponent,
            LayoutMode layout,
            CenterSpacing spacing,
            @Nullable PatternSpec pattern,
            List<FixedItem> fixed,
            List<LootEntry> loot,
            double[] cumulativeWeights,
            double totalWeight,
            boolean hasConditionalLoot,
            IntRange rolls,
            boolean uniqueLoot,
            IntRange bonusExp,
            boolean dropBlock,
            @Nullable ActionProgram onOpen,
            @Nullable ParticleBurstSpec particle,
            @Nullable SoundSpec sound
    ) {
        public ContainerSpec {
            Objects.requireNonNull(block, "block");
            Objects.requireNonNull(menuKind, "menuKind");
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(titleComponent, "titleComponent");
            Objects.requireNonNull(layout, "layout");
            Objects.requireNonNull(spacing, "spacing");
            Objects.requireNonNull(rolls, "rolls");
            Objects.requireNonNull(bonusExp, "bonusExp");
            fixed = List.copyOf(fixed);
            loot = List.copyOf(loot);
            cumulativeWeights = cumulativeWeights.clone();
            if (rolls.min() < 0 || rolls.max() > menuKind.size() || bonusExp.min() < 0
                    || loot.size() != cumulativeWeights.length) {
                throw new IllegalArgumentException("Invalid container settings");
            }
        }

        public @Nullable VirtualFurnaceKind furnaceKind() {
            return VirtualFurnaceKind.fromMenuKind(menuKind);
        }

        public @Nullable LootEntry pickLoot(long seed, boolean @Nullable [] used, Predicate<ConditionExpr> condTester) {
            return OneBlockConfig.drawLoot(loot, cumulativeWeights, totalWeight, seed, used, hasConditionalLoot, condTester);
        }
    }

    /** Immutable precompiled phase with unified entry pool, camouflage block fallback, and milestones. */
    public record PhaseConfig(
            String id,
            String title,
            Component titleComponent,
            long unlockAt,
            StageEntry[] entries,
            double[] entryWeights,
            double[] cumulativeWeights,
            double totalWeight,
            BlockStageEntry[] fallbackBlocks,
            double[] fallbackCumulative,
            double fallbackTotal,
            MilestoneSpec[] replaceMilestones,
            MilestoneSpec[] overlayMilestones,
            boolean hasConditionalEntries, boolean hasConditions
    ) {
        public PhaseConfig {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(titleComponent, "titleComponent");
            entries = entries.clone();
            entryWeights = entryWeights.clone();
            cumulativeWeights = cumulativeWeights.clone();
            fallbackBlocks = fallbackBlocks.clone();
            fallbackCumulative = fallbackCumulative.clone();
            replaceMilestones = replaceMilestones.clone();
            overlayMilestones = overlayMilestones.clone();
            int n = entries.length;
            if (unlockAt < 0L || n == 0 || entryWeights.length != n || cumulativeWeights.length != n
                    || !(totalWeight > 0.0D) || fallbackBlocks.length != fallbackCumulative.length) {
                throw new IllegalArgumentException("Invalid phase config: " + id);
            }
        }

        public int entryCount() { return entries.length; }
        public StageEntry entryAt(int idx) { return entries[idx]; }
        public double weightAt(int idx) { return entryWeights[idx]; }

        public @Nullable BlockStageEntry pickFallbackBlock(long seed) {
            if (fallbackBlocks.length == 0) return null;
            if (fallbackBlocks.length == 1) return fallbackBlocks[0];
            double target = SeedMath.unit(seed) * fallbackTotal;
            return fallbackBlocks[WeightedPool.index(fallbackCumulative, target)];
        }
    }

    /** Internal OneBlock record {@code PhaseCatalog}. */
    public record PhaseCatalog(List<PhaseConfig> phases) {
        public PhaseCatalog {
            phases = List.copyOf(phases);
            if (phases.isEmpty()) {
                throw new IllegalArgumentException("OneBlock phase catalog must not be empty");
            }
        }

        public int index(String name) {
            for (int i = 0; i < phases.size(); i++) if (phases.get(i).id().equals(name)) return i;
            throw new IllegalArgumentException("未知阶段 " + name);
        }

        public PhaseConfig phaseForMined(long minedCount) {
            PhaseConfig active = phases.getFirst();
            for (int i = 1, n = phases.size(); i < n; i++) {
                PhaseConfig candidate = phases.get(i);
                if (minedCount >= candidate.unlockAt()) active = candidate;
                else break;
            }
            return active;
        }

        public @Nullable PhaseConfig nextPhase(PhaseConfig current) {
            for (int i = 0, n = phases.size() - 1; i < n; i++) {
                if (phases.get(i) == current) return phases.get(i + 1);
            }
            return null;
        }
    }

    /** Internal OneBlock record {@code Settings}. */
    public record Settings(
            Grid grid,
            List<Dimension> dimensions,
            Blueprint blueprint,
            boolean privateDrops,
            int actionBarInterval,
            String preset
    ) {
        public Settings {
            Objects.requireNonNull(grid, "grid");
            dimensions = List.copyOf(dimensions);
            Objects.requireNonNull(blueprint, "blueprint");
            if (actionBarInterval < 0) {
                throw new IllegalArgumentException("actionBarInterval must be >= 0: " + actionBarInterval);
            }
        }
    }

    private OneBlockConfig() {}

    public static @Nullable LootEntry drawLoot(
            List<LootEntry> loot, double[] cumulative, double total, long seed,
            boolean @Nullable [] used, boolean hasCond, Predicate<ConditionExpr> test
    ) {
        if (loot.isEmpty() || total <= 0) return null;
        double roll = SeedMath.unit(seed);
        int index = used == null && !hasCond ? WeightedPool.index(cumulative, roll * total)
                : WeightedPool.filteredIndex(loot, roll, used, test);
        if (index < 0) return null;
        var picked = loot.get(index);
        if (picked.debug()) OneBlockBreakSettler.LOG.info("[OneBlock Debug] loot index={} kind={}", index, picked.kind());
        return picked;
    }

    public static @Nullable BlockEntry parseBlockEntry(String token, Map<String, String> properties) {
        return parseBlockEntry(token, properties, VirtualBlockTypes::isMineableFullCube);
    }

    public static @Nullable BlockEntry parseBlockEntry(
            String token, Map<String, String> properties, Predicate<Material> blockValidator
    ) {
        String stripped = token.strip();
        if (stripped.isEmpty()) return null;
        String lower = stripped.toLowerCase(Locale.ROOT);
        int colon = lower.indexOf(':');
        if (colon > 0 && colon < lower.length() - 1 && !lower.startsWith("minecraft:")) {
            return BlockEntry.custom(lower, properties);
        }
        Material mat = Materials.match(stripped);
        return (mat != null && blockValidator.test(mat)) ? BlockEntry.vanilla(mat) : null;
    }
}
