package com.aether.sky.addon.oneblock;

import com.aether.core.execution.ActionProgram;
import com.aether.core.execution.ConditionExpr;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.item.Materials;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.virtualblock.VirtualBlockTypes;
import com.aether.engine.virtualblock.VirtualFurnaceKind;
import com.aether.sky.addon.oneblock.OneBlockContainerLayout.CenterSpacing;
import com.aether.sky.addon.oneblock.OneBlockContainerLayout.FixedItem;
import com.aether.sky.addon.oneblock.OneBlockContainerLayout.LayoutMode;
import com.aether.sky.addon.oneblock.OneBlockContainerLayout.PatternSpec;
import com.aether.sky.addon.oneblock.OneBlockRanges.IntRange;
import com.aether.sky.addon.oneblock.OneBlockRanges.SoundSpec;
import com.aether.sky.addon.oneblock.OneBlockStageModel.BlockStageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.LootKind;
import com.aether.sky.addon.oneblock.OneBlockStageModel.MilestoneSpec;
import com.aether.sky.addon.oneblock.OneBlockStageModel.ParticleBurstSpec;
import com.aether.sky.addon.oneblock.OneBlockStageModel.StageEntry;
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
final class OneBlockConfig {

    static final Spawn DEFAULT_SPAWN = new Spawn(0, 1, 0, 0, 0);
    static final Placement DEFAULT_PLACEMENT = GameModeProfileCodecs.defaultPlacement(DEFAULT_SPAWN, true);
    static final String DEFAULT_CONTAINER_TITLE = "<gold>Supply Barrel";

    /** Precompiled block entry representing either a vanilla full-cube material or a custom block ID. */
    record BlockEntry(
            @Nullable Material vanillaMaterial,
            @Nullable String customBlockId,
            Map<String, String> customProperties
    ) {
        BlockEntry {
            customProperties = customProperties.isEmpty() ? Map.of() : Map.copyOf(customProperties);
            if ((vanillaMaterial == null) == (customBlockId == null)) {
                throw new IllegalArgumentException("BlockEntry requires exactly one of vanillaMaterial or customBlockId");
            }
        }

        static BlockEntry vanilla(Material material) {
            return new BlockEntry(Objects.requireNonNull(material, "material"), null, Map.of());
        }

        static BlockEntry custom(String customBlockId, Map<String, String> properties) {
            return new BlockEntry(null, Objects.requireNonNull(customBlockId, "customBlockId"), properties);
        }

        boolean isCustom() {
            return customBlockId != null;
        }
    }

    /** Explicit weighted loot entry supporting {@code item}, {@code empty}, and {@code exp} with optional condition and amount range. */
    record LootEntry(
            LootKind kind,
            double weight,
            @Nullable ItemSpec item,
            @Nullable IntRange amount,
            @Nullable IntRange exp,
            @Nullable ConditionExpr condition,
            boolean debug
    ) {
        LootEntry {
            Objects.requireNonNull(kind, "kind");
            if (!(weight > 0.0D && Double.isFinite(weight))) {
                throw new IllegalArgumentException("Loot weight must be positive and finite: " + weight);
            }
            if (kind == LootKind.ITEM && item == null) throw new IllegalArgumentException("Item loot requires item");
            if (kind == LootKind.EXP && (exp == null || exp.min() < 1)) {
                throw new IllegalArgumentException("Exp loot requires positive exp range");
            }
        }

        @Nullable ItemSpec resolveItem(long seed) {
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
    record ContainerSpec(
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
        ContainerSpec {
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

        @Nullable VirtualFurnaceKind furnaceKind() {
            return VirtualFurnaceKind.fromMenuKind(menuKind);
        }

        @Nullable LootEntry pickLoot(long seed, boolean @Nullable [] used, Predicate<ConditionExpr> condTester) {
            return OneBlockConfig.drawLoot(loot, cumulativeWeights, totalWeight, seed, used, hasConditionalLoot, condTester);
        }
    }

    /** Immutable precompiled phase with unified entry pool, camouflage block fallback, and milestones. */
    record PhaseConfig(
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
        PhaseConfig {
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

        int entryCount() { return entries.length; }
        StageEntry entryAt(int idx) { return entries[idx]; }
        double weightAt(int idx) { return entryWeights[idx]; }
        double cumulativeAt(int idx) { return cumulativeWeights[idx]; }

        @Nullable BlockStageEntry pickFallbackBlock(long seed) {
            if (fallbackBlocks.length == 0) return null;
            if (fallbackBlocks.length == 1) return fallbackBlocks[0];
            double target = OneBlockProgress.toUnitDouble(seed) * fallbackTotal;
            for (int i = 0; i < fallbackCumulative.length; i++) {
                if (target <= fallbackCumulative[i]) return fallbackBlocks[i];
            }
            return fallbackBlocks[fallbackBlocks.length - 1];
        }
    }

    record PhaseCatalog(List<PhaseConfig> phases) {
        PhaseCatalog {
            phases = List.copyOf(phases);
            if (phases.isEmpty()) {
                throw new IllegalArgumentException("OneBlock phase catalog must not be empty");
            }
        }

        int index(String name) {
            for (int i = 0; i < phases.size(); i++) if (phases.get(i).id().equals(name)) return i;
            throw new IllegalArgumentException("未知阶段 " + name);
        }

        PhaseConfig phaseForMined(long minedCount) {
            PhaseConfig active = phases.getFirst();
            for (int i = 1, n = phases.size(); i < n; i++) {
                PhaseConfig candidate = phases.get(i);
                if (minedCount >= candidate.unlockAt()) active = candidate;
                else break;
            }
            return active;
        }

        @Nullable PhaseConfig nextPhase(PhaseConfig current) {
            for (int i = 0, n = phases.size() - 1; i < n; i++) {
                if (phases.get(i) == current) return phases.get(i + 1);
            }
            return null;
        }
    }

    record Settings(
            Grid grid,
            List<Dimension> dimensions,
            Blueprint blueprint,
            boolean privateDrops,
            int actionBarInterval,
            String preset
    ) {
        Settings {
            Objects.requireNonNull(grid, "grid");
            dimensions = List.copyOf(dimensions);
            Objects.requireNonNull(blueprint, "blueprint");
            if (actionBarInterval < 0) {
                throw new IllegalArgumentException("actionBarInterval must be >= 0: " + actionBarInterval);
            }
        }
    }

    private OneBlockConfig() {}

    static @Nullable LootEntry drawLoot(
            List<LootEntry> loot, double[] cumulative, double total, long seed,
            boolean @Nullable [] used, boolean hasCond, Predicate<ConditionExpr> test
    ) {
        if (loot.isEmpty() || total <= 0) return null;
        double roll = OneBlockProgress.toUnitDouble(seed);
        int index;
        if (used == null && !hasCond) {
            index = 0;
            while (index < cumulative.length - 1 && roll * total > cumulative[index]) index++;
        } else {
            index = filteredLoot(loot, roll, used, test);
            if (index < 0) return null;
        }
        var picked = loot.get(index);
        if (picked.debug()) OneBlockBreakSettler.LOG.info("[OneBlock Debug] loot index={} kind={}", index, picked.kind());
        return picked;
    }

    private static int filteredLoot(List<LootEntry> loot, double roll, boolean @Nullable [] used, Predicate<ConditionExpr> test) {
        boolean[] large = loot.size() <= Long.SIZE ? null : new boolean[loot.size()];
        long bits = 0;
        double available = 0, all = 0;
        for (int i = 0; i < loot.size(); i++) {
            var item = loot.get(i);
            if (item.condition() != null && !test.test(item.condition())) continue;
            if (large == null) bits |= 1L << i;
            else large[i] = true;
            all += item.weight();
            if (used == null || !used[i]) available += item.weight();
        }
        if (available <= 0) {
            used = null;
            available = all;
        }
        return selectLoot(loot, roll * available, used, large, bits);
    }

    private static int selectLoot(List<LootEntry> loot, double ticket, boolean @Nullable [] used, boolean @Nullable [] large, long bits) {
        int chosen = -1;
        for (int i = 0; i < loot.size(); i++) {
            if (used != null && used[i]) continue;
            if (large == null ? (bits & (1L << i)) == 0 : !large[i]) continue;
            chosen = i;
            ticket -= loot.get(i).weight();
            if (ticket <= 0) break;
        }
        if (used != null && chosen >= 0) used[chosen] = true;
        return chosen;
    }

    static @Nullable BlockEntry parseBlockEntry(String token, Map<String, String> properties) {
        return parseBlockEntry(token, properties, VirtualBlockTypes::isMineableFullCube);
    }

    static @Nullable BlockEntry parseBlockEntry(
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
