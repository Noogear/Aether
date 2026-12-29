package com.aether.sky.addon.oneblock;

import com.aether.core.execution.ActionProgram;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.item.Materials;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.virtualblock.VirtualBlockTypes;
import com.aether.engine.virtualblock.VirtualFurnaceKind;
import com.aether.sky.addon.oneblock.OneBlockContainerLayout.CenterSpacing;
import com.aether.sky.addon.oneblock.OneBlockContainerLayout.FixedItem;
import com.aether.sky.addon.oneblock.OneBlockContainerLayout.LayoutMode;
import com.aether.sky.addon.oneblock.OneBlockContainerLayout.PatternSpec;
import com.aether.sky.addon.oneblock.OneBlockStageModel.BlockStageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.MilestoneSpec;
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
 * flexible multi-layout container specs, and priority-ordered milestones.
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

    record LootEntry(double weight, ItemSpec item) {
        LootEntry {
            Objects.requireNonNull(item, "item");
            if (!(weight > 0.0D && Double.isFinite(weight))) {
                throw new IllegalArgumentException("Loot weight must be positive and finite: " + weight);
            }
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
            int rolls,
            boolean uniqueLoot,
            int bonusExp,
            boolean dropBlock,
            @Nullable ActionProgram onOpen
    ) {
        ContainerSpec {
            Objects.requireNonNull(block, "block");
            Objects.requireNonNull(menuKind, "menuKind");
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(titleComponent, "titleComponent");
            Objects.requireNonNull(layout, "layout");
            Objects.requireNonNull(spacing, "spacing");
            fixed = List.copyOf(fixed);
            loot = List.copyOf(loot);
            cumulativeWeights = cumulativeWeights.clone();
            if (rolls < 0 || rolls > menuKind.size() || bonusExp < 0
                    || loot.size() != cumulativeWeights.length) {
                throw new IllegalArgumentException("Invalid container settings");
            }
        }

        @Nullable VirtualFurnaceKind furnaceKind() {
            return VirtualFurnaceKind.fromMenuKind(menuKind);
        }

        LootEntry pickLoot(long seed) {
            double target = OneBlockProgress.toUnitDouble(seed) * totalWeight;
            for (int i = 0; i < cumulativeWeights.length; i++) {
                if (target <= cumulativeWeights[i]) return loot.get(i);
            }
            return loot.getLast();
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
            boolean hasConditionalEntries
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
            int actionBarInterval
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
