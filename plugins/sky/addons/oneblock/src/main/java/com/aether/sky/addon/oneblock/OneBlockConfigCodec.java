package com.aether.sky.addon.oneblock;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlFieldReader;
import com.aether.core.config.YamlNode;
import com.aether.core.config.YamlSection;
import com.aether.engine.item.Materials;
import com.aether.engine.item.YamlItemParser;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.virtualblock.VirtualBlockTypes;
import com.aether.engine.virtualblock.VirtualWorkstationKind;
import com.aether.sky.addon.oneblock.OneBlockConfig.BlockEntry;
import com.aether.sky.addon.oneblock.OneBlockConfig.ContainerSpec;
import com.aether.sky.addon.oneblock.OneBlockConfig.LootEntry;
import com.aether.sky.addon.oneblock.OneBlockConfig.MobSpawnSpec;
import com.aether.sky.addon.oneblock.OneBlockConfig.PhaseConfig;
import com.aether.sky.addon.oneblock.OneBlockConfig.Settings;
import com.aether.sky.api.GameModeProfile.Blueprint;
import com.aether.sky.api.GameModeProfile.Dimension;
import com.aether.sky.api.GameModeProfile.Grid;
import com.aether.sky.api.GameModeProfileCodecs;
import com.aether.sky.api.GameModeProfileCodecs.BlueprintFields;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.entity.EntityType;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;

/** YAML codec compiling OneBlock settings and phases via {@link GameModeProfileCodecs} and {@link VirtualBlockTypes}. */
final class OneBlockConfigCodec {

    private record WeightedToken(String id, double weight, Map<String, String> properties) {}
    private record RawContainer(int interval, String block, @Nullable MenuKind menuKind, String title,
                                int rolls, int bonusExp, boolean dropBlock, List<LootEntry> loot) {}
    private record RawMob(int interval, List<WeightedToken> types) {}
    private record RawPhase(String id, String title, long unlockAt, List<WeightedToken> blocks,
                            RawContainer container, RawMob mob) {}
    private record RawSettings(Grid grid, List<Dimension> dimensions, BlueprintFields blueprint,
                               boolean privateDrops, int actionBarInterval) {}

    private static final BlueprintFields DEFAULT_BLUEPRINT = new BlueprintFields(
            "oneblock.blueprint-title", "oneblock.blueprint-desc", "GRASS_BLOCK",
            0L, "coins", OneBlockConfig.DEFAULT_PLACEMENT
    );
    private static final YamlCodec<BlueprintFields> BP_CODEC = GameModeProfileCodecs.blueprintFieldsCodec(
            DEFAULT_BLUEPRINT.titleKey(), DEFAULT_BLUEPRINT.descriptionKey(), OneBlockConfig.DEFAULT_PLACEMENT
    );

    private static final YamlCodec<WeightedToken> WEIGHTED_TOKEN_CODEC = OneBlockConfigCodec::decodeWeightedToken;
    private static final YamlCodec<Map<String, String>> STRING_MAP_CODEC = YamlCodec.mapOf(YamlCodec.STRING);
    private static final YamlCodec<List<WeightedToken>> BLOCK_LIST_CODEC = YamlCodec.listOf(WEIGHTED_TOKEN_CODEC);
    private static final YamlCodec<Long> UNLOCK_AT_CODEC = YamlCodec.longRange(0L, Long.MAX_VALUE);

    private static final YamlCodec<LootEntry> LOOT_CODEC = YamlCodec.record(
            YamlCodec.doubleRange(0.0001D, 1_000_000.0D).optional("weight", 1.0D),
            YamlItemParser.codec().required("item"),
            LootEntry::new);

    private static final YamlCodec<RawContainer> RAW_CONTAINER_CODEC = YamlCodec.record(
            YamlCodec.intRange(0, 100_000).optional("interval", 0),
            YamlCodec.NON_BLANK_STRING.optional("block", "BARREL"),
            YamlCodec.enumOf(MenuKind.class).optionalNullable("menu-kind"),
            YamlCodec.NON_BLANK_STRING.optional("title", OneBlockConfig.DEFAULT_CONTAINER_TITLE),
            YamlCodec.intRange(0, 54).optional("rolls", 4),
            YamlCodec.intRange(0, 10_000).optional("bonus-exp", 12),
            YamlCodec.BOOL.optional("drop-block", false),
            YamlCodec.listOf(LOOT_CODEC).optional("loot", List.of()),
            RawContainer::new);

    private static final YamlCodec<RawMob> RAW_MOB_CODEC = YamlCodec.record(
            YamlCodec.intRange(0, 100_000).optional("interval", 0),
            YamlCodec.listOf(WEIGHTED_TOKEN_CODEC).optional("types", List.of()),
            RawMob::new);

    private static final RawContainer DEFAULT_RAW_CONTAINER = new RawContainer(
            0, "BARREL", null, OneBlockConfig.DEFAULT_CONTAINER_TITLE, 0, 0, false, List.of()
    );
    private static final RawMob DEFAULT_RAW_MOB = new RawMob(0, List.of());

    static final YamlCodec<Settings> SETTINGS_CODEC = YamlCodec.record(
            GameModeProfileCodecs.GRID_CODEC.optional("grid", GameModeProfileCodecs.DEFAULT_GRID),
            YamlCodec.listOf(GameModeProfileCodecs.DIMENSION_CODEC).optional("dimensions", List.of()),
            BP_CODEC.optional("blueprint", DEFAULT_BLUEPRINT),
            YamlCodec.BOOL.optional("private-drops", true),
            YamlCodec.intRange(0, 10_000).optional("actionbar-interval", 1),
            RawSettings::new
    ).flatMap(OneBlockConfigCodec::compileSettings);

    private OneBlockConfigCodec() {}

    /** Decodes a single phase file from {@code phases/*.yml}; returns {@code null} when disabled. */
    static @Nullable PhaseConfig decodePhaseFile(String entryId, YamlSection root, ConfigDiagnostics diag) {
        return decodePhaseFile(entryId, root, diag, VirtualBlockTypes::isMineableFullCube);
    }

    static @Nullable PhaseConfig decodePhaseFile(
            String entryId, YamlSection root, ConfigDiagnostics diag, Predicate<Material> blockValidator
    ) {
        YamlNode.Mapping mapping = root.asNode();
        int errBefore = diag.errors().size();
        YamlFieldReader r = mapping.reader(diag);
        boolean enabled = r.opt("enabled", YamlCodec.BOOL, true);
        if (!enabled) return null;
        String id = r.opt("id", YamlCodec.NON_BLANK_STRING, entryId);
        String title = r.req("title", YamlCodec.NON_BLANK_STRING);
        Long unlockAt = r.req("unlock-at", UNLOCK_AT_CODEC);
        List<WeightedToken> blocks = r.req("blocks", BLOCK_LIST_CODEC);
        RawContainer container = r.opt("container", RAW_CONTAINER_CODEC, DEFAULT_RAW_CONTAINER);
        RawMob mob = r.opt("mob", RAW_MOB_CODEC, DEFAULT_RAW_MOB);
        if (diag.errors().size() > errBefore || title == null || unlockAt == null || blocks == null) {
            return null;
        }
        return compilePhase(new RawPhase(id, title, unlockAt, blocks, container, mob), mapping, diag, blockValidator);
    }

    private static @Nullable WeightedToken decodeWeightedToken(YamlNode node, ConfigDiagnostics diag) {
        if (node instanceof YamlNode.Scalar scalar) {
            return parseScalarToken(scalar.asString(), node, diag);
        }
        if (node instanceof YamlNode.Mapping mapping) {
            YamlFieldReader r = mapping.reader(diag);
            String id = r.optNullable("id", YamlCodec.NON_BLANK_STRING);
            Double weight = r.optNullable("weight", YamlCodec.DOUBLE);
            Map<String, String> props = r.opt("properties", STRING_MAP_CODEC, Map.of());
            double w = weight == null ? 1.0D : weight;
            if (id == null || !(w > 0.0D && Double.isFinite(w))) {
                diag.error(node.span(), node.path(), "Weighted entry requires non-blank 'id' and positive 'weight'");
                return null;
            }
            return new WeightedToken(id.strip(), w, props);
        }
        diag.error(node.span(), node.path(), "Expected 'ID:weight' scalar or {id, weight} mapping");
        return null;
    }

    private static @Nullable WeightedToken parseScalarToken(String raw, YamlNode node, ConfigDiagnostics diag) {
        String stripped = raw.strip();
        if (stripped.isEmpty()) {
            diag.error(node.span(), node.path(), "Weighted entry must not be blank");
            return null;
        }
        int colon = stripped.lastIndexOf(':');
        String id = stripped;
        double weight = 1.0D;
        if (colon > 0 && colon < stripped.length() - 1) {
            String suffix = stripped.substring(colon + 1).strip();
            try {
                weight = Double.parseDouble(suffix);
                id = stripped.substring(0, colon).strip();
            } catch (NumberFormatException ignored) {
                weight = 1.0D;
            }
        }
        if (id.isEmpty() || !(weight > 0.0D && Double.isFinite(weight))) {
            diag.error(node.span(), node.path(), "Invalid weighted entry: " + raw);
            return null;
        }
        return new WeightedToken(id, weight, Map.of());
    }

    private static @Nullable PhaseConfig compilePhase(
            RawPhase raw, YamlNode node, ConfigDiagnostics diag, Predicate<Material> blockValidator
    ) {
        int n = raw.blocks.size();
        if (n == 0) {
            diag.error(node.span(), node.path(), "OneBlock phase '" + raw.id + "' requires at least one block");
            return null;
        }
        BlockEntry[] entries = new BlockEntry[n];
        double[] weights = new double[n];
        double[] cumulative = new double[n];
        @Nullable MenuKind[] menuKinds = new MenuKind[n];
        @Nullable VirtualWorkstationKind[] workstations = new VirtualWorkstationKind[n];
        @Nullable Component[] titles = new Component[n];
        double total = 0.0D;
        for (int i = 0; i < n; i++) {
            WeightedToken token = raw.blocks.get(i);
            BlockEntry entry = OneBlockConfig.parseBlockEntry(token.id, token.properties, blockValidator);
            if (entry == null) {
                diag.error(node.span(), node.path(), "OneBlock pool requires full-cube solid or custom block: " + token.id);
                return null;
            }
            entries[i] = entry;
            weights[i] = token.weight;
            total += token.weight;
            cumulative[i] = total;
            if (!entry.isCustom()) {
                Material mat = entry.vanillaMaterial();
                MenuKind kind = VirtualBlockTypes.containerMenuKind(mat);
                VirtualWorkstationKind station = VirtualBlockTypes.workstationKind(mat);
                menuKinds[i] = kind;
                workstations[i] = station;
                titles[i] = (kind != null || station != null) ? VirtualBlockTypes.defaultBlockTitle(mat) : null;
            }
        }
        ContainerSpec container = compileContainer(raw.container, node, diag, blockValidator);
        if (container == null) return null;
        MobSpawnSpec mob = compileMob(raw.mob, node, diag);
        Component titleComp = MiniMessage.miniMessage().deserialize(raw.title);
        return new PhaseConfig(raw.id, raw.title, titleComp, raw.unlockAt,
                entries, weights, cumulative, total, menuKinds, workstations, titles, container, mob);
    }

    private static @Nullable ContainerSpec compileContainer(
            RawContainer raw, YamlNode node, ConfigDiagnostics diag, Predicate<Material> blockValidator
    ) {
        Material block = Materials.match(raw.block);
        if (block == null || !blockValidator.test(block)) {
            diag.error(node.span(), node.path(), "Container block must be a full-cube solid block: " + raw.block);
            return null;
        }
        if (raw.interval <= 0 || raw.rolls <= 0 || raw.loot.isEmpty()) {
            return ContainerSpec.DISABLED;
        }
        MenuKind resolvedKind = raw.menuKind != null ? raw.menuKind : VirtualBlockTypes.containerMenuKind(block);
        if (resolvedKind == null) {
            resolvedKind = MenuKind.CHEST_3;
        }
        if (raw.rolls > resolvedKind.size()) {
            diag.error(node.span(), node.path(), "Container rolls (" + raw.rolls + ") exceed "
                    + resolvedKind + " slot capacity (" + resolvedKind.size() + ")");
            return null;
        }
        double[] cumulative = new double[raw.loot.size()];
        double total = 0.0D;
        for (int i = 0; i < raw.loot.size(); i++) {
            total += raw.loot.get(i).weight();
            cumulative[i] = total;
        }
        Component titleComp = MiniMessage.miniMessage().deserialize(raw.title);
        return new ContainerSpec(raw.interval, block, resolvedKind, raw.title, titleComp,
                raw.rolls, raw.bonusExp, raw.dropBlock, raw.loot, cumulative, total);
    }

    private static MobSpawnSpec compileMob(RawMob raw, YamlNode node, ConfigDiagnostics diag) {
        if (raw.interval <= 0 || raw.types.isEmpty()) return MobSpawnSpec.DISABLED;
        List<EntityType> types = new ArrayList<>(raw.types.size());
        double[] cumulative = new double[raw.types.size()];
        double total = 0.0D;
        for (WeightedToken token : raw.types) {
            EntityType type = parseEntityType(token.id);
            if (type == null || !type.isSpawnable()) {
                diag.warn(node.span(), node.path(), "Skipping invalid spawnable entity type: " + token.id);
                continue;
            }
            types.add(type);
            total += token.weight;
            cumulative[types.size() - 1] = total;
        }
        if (types.isEmpty()) return MobSpawnSpec.DISABLED;
        return new MobSpawnSpec(raw.interval, types, Arrays.copyOf(cumulative, types.size()), total);
    }

    private static Settings compileSettings(RawSettings raw, YamlNode node, ConfigDiagnostics diag) {
        List<Dimension> dims = raw.dimensions.isEmpty() ? defaultDimensions() : List.copyOf(raw.dimensions);
        Blueprint blueprint = GameModeProfileCodecs.compileBlueprint("oneblock", raw.blueprint, dims);
        return new Settings(raw.grid, dims, blueprint, raw.privateDrops, raw.actionBarInterval);
    }

    private static List<Dimension> defaultDimensions() {
        return List.of(
                new Dimension("oneblock_islands", World.Environment.NORMAL, Biome.PLAINS),
                new Dimension("oneblock_nether", World.Environment.NETHER, Biome.NETHER_WASTES),
                new Dimension("oneblock_end", World.Environment.THE_END, Biome.THE_END)
        );
    }

    private static @Nullable EntityType parseEntityType(String token) {
        String clean = token.strip().toUpperCase(Locale.ROOT);
        if (clean.startsWith("MINECRAFT:")) clean = clean.substring("MINECRAFT:".length());
        try {
            return EntityType.valueOf(clean);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }
}
