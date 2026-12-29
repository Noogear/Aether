package com.aether.sky.addon.oneblock;

import com.aether.engine.item.ItemSpec;
import com.aether.engine.item.Materials;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.virtualblock.VirtualBlockTypes;
import com.aether.engine.virtualblock.VirtualFurnaceKind;
import com.aether.engine.virtualblock.VirtualWorkstationKind;
import com.aether.sky.api.GameModeProfile.Blueprint;
import com.aether.sky.api.GameModeProfile.Dimension;
import com.aether.sky.api.GameModeProfile.Grid;
import com.aether.sky.api.GameModeProfile.Placement;
import com.aether.sky.api.GameModeProfile.Spawn;
import com.aether.sky.api.GameModeProfileCodecs;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.EntityType;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Pure immutable OneBlock configuration model with precompiled per-phase arrays. Full-cube block
 * geometry and vanilla container/workstation protocol classification delegate to {@link VirtualBlockTypes}.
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

    record ContainerSpec(
            int interval, Material block, MenuKind menuKind, String title, Component titleComponent,
            int rolls, int bonusExp, boolean dropBlock,
            List<LootEntry> loot, double[] cumulativeWeights, double totalWeight
    ) {
        static final ContainerSpec DISABLED = new ContainerSpec(
                0, Material.BARREL, MenuKind.CHEST_3, DEFAULT_CONTAINER_TITLE, Component.text("Supply Barrel"),
                0, 0, false, List.of(), new double[0], 0.0D
        );

        ContainerSpec {
            Objects.requireNonNull(block, "block");
            Objects.requireNonNull(menuKind, "menuKind");
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(titleComponent, "titleComponent");
            loot = List.copyOf(loot);
            cumulativeWeights = cumulativeWeights.clone();
            if (interval < 0 || rolls < 0 || rolls > menuKind.size() || bonusExp < 0
                    || loot.size() != cumulativeWeights.length) {
                throw new IllegalArgumentException("Invalid container milestone settings");
            }
        }

        boolean enabled() {
            return interval > 0 && rolls > 0 && !loot.isEmpty() && totalWeight > 0.0D;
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

    record MobSpawnSpec(int interval, List<EntityType> types, double[] cumulativeWeights, double totalWeight) {
        static final MobSpawnSpec DISABLED = new MobSpawnSpec(0, List.of(), new double[0], 0.0D);

        MobSpawnSpec {
            types = List.copyOf(types);
            cumulativeWeights = cumulativeWeights.clone();
            if (interval < 0 || types.size() != cumulativeWeights.length) {
                throw new IllegalArgumentException("Invalid mob spawn settings");
            }
        }

        boolean enabled() {
            return interval > 0 && !types.isEmpty() && totalWeight > 0.0D;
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

    record PhaseConfig(
            String id, String title, Component titleComponent, long unlockAt,
            BlockEntry[] blockEntries, double[] blockWeights, double[] cumulativeWeights, double totalWeight,
            @Nullable MenuKind[] blockMenuKinds, @Nullable VirtualWorkstationKind[] blockWorkstations,
            @Nullable Component[] blockTitles,
            ContainerSpec container, MobSpawnSpec mob
    ) {
        PhaseConfig {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(titleComponent, "titleComponent");
            blockEntries = blockEntries.clone();
            blockWeights = blockWeights.clone();
            cumulativeWeights = cumulativeWeights.clone();
            blockMenuKinds = blockMenuKinds.clone();
            blockWorkstations = blockWorkstations.clone();
            blockTitles = blockTitles.clone();
            Objects.requireNonNull(container, "container");
            Objects.requireNonNull(mob, "mob");
            int n = blockEntries.length;
            if (unlockAt < 0L || n == 0 || blockWeights.length != n || cumulativeWeights.length != n
                    || blockMenuKinds.length != n || blockWorkstations.length != n
                    || blockTitles.length != n || !(totalWeight > 0.0D)) {
                throw new IllegalArgumentException("Invalid phase config: " + id);
            }
        }

        int blockCount() { return blockEntries.length; }
        BlockEntry entryAt(int idx) { return blockEntries[idx]; }
        @Nullable Material blockAt(int idx) { return blockEntries[idx].vanillaMaterial(); }
        double weightAt(int idx) { return blockWeights[idx]; }
        double cumulativeAt(int idx) { return cumulativeWeights[idx]; }
        @Nullable MenuKind menuKindAt(int idx) { return blockMenuKinds[idx]; }
        @Nullable VirtualWorkstationKind workstationKindAt(int idx) { return blockWorkstations[idx]; }
        @Nullable Component containerTitleAt(int idx) { return blockTitles[idx]; }

        boolean isContainerStage(int stage) {
            return container.enabled() && stage > 0 && (stage % container.interval() == 0);
        }

        boolean isMobStage(int stage) {
            return mob.enabled() && stage > 0 && (stage % mob.interval() == 0);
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
