package com.aether.sky.addon.oneblock;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.SourceSpan;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlFieldReader;
import com.aether.core.config.YamlNode;
import com.aether.core.config.YamlSection;
import com.aether.engine.virtualblock.VirtualBlockTypes;
import com.aether.sky.addon.oneblock.OneBlockConfig.PhaseConfig;
import com.aether.sky.addon.oneblock.OneBlockConfig.Settings;
import com.aether.sky.addon.oneblock.OneBlockStageModel.BlockStageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.EventStageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.MilestoneSpec;
import com.aether.sky.addon.oneblock.OneBlockStageModel.MobStageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.StageEntry;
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
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * YAML codec compiling OneBlock settings and explicit phase definitions ({@code entries} and
 * {@code milestones}, with zero template inheritance).
 */
final class OneBlockConfigCodec {

    private record RawSettings(
            Grid grid, List<Dimension> dimensions, BlueprintFields blueprint,
            boolean privateDrops, int actionBarInterval, String preset
    ) {}

    private static final BlueprintFields DEFAULT_BLUEPRINT = new BlueprintFields(
            "oneblock.blueprint-title", "oneblock.blueprint-desc", "GRASS_BLOCK",
            0L, "coins", OneBlockConfig.DEFAULT_PLACEMENT
    );
    private static final YamlCodec<BlueprintFields> BP_CODEC = GameModeProfileCodecs.blueprintFieldsCodec(
            DEFAULT_BLUEPRINT.titleKey(), DEFAULT_BLUEPRINT.descriptionKey(), OneBlockConfig.DEFAULT_PLACEMENT
    );
    private static final YamlCodec<Long> UNLOCK_AT_CODEC = YamlCodec.longRange(0L, Long.MAX_VALUE);
    private static final Set<String> PHASE_ROOT_KEYS = Set.of(
            "enabled", "id", "title", "unlock-at", "entries", "milestones"
    );
    private static final Set<String> SETTINGS_KEYS = Set.of(
            "preset", "grid", "dimensions", "blueprint", "private-drops", "actionbar-interval"
    );
    private static final Set<String> GRID_KEYS = Set.of("spacing", "initial", "maximum", "base-y");
    private static final Set<String> DIMENSION_KEYS = Set.of("name", "environment", "biome");
    private static final Set<String> BLUEPRINT_KEYS = Set.of(
            "title-key", "description-key", "icon", "price-minor", "currency", "placement"
    );
    private static final Set<String> PLACEMENT_KEYS = Set.of(
            "spawn", "detect-bedrock-anchor", "clip-structures-to-island-bounds",
            "post-paste-commands", "wand", "glass-walls"
    );
    private static final Set<String> SPAWN_KEYS = Set.of("offset-x", "offset-y", "offset-z", "yaw", "pitch");

    static final YamlCodec<Settings> SETTINGS_CODEC = YamlCodec.record(
            GameModeProfileCodecs.GRID_CODEC.optional("grid", GameModeProfileCodecs.DEFAULT_GRID),
            YamlCodec.listOf(GameModeProfileCodecs.DIMENSION_CODEC).optional("dimensions", List.of()),
            BP_CODEC.optional("blueprint", DEFAULT_BLUEPRINT),
            YamlCodec.BOOL.optional("private-drops", true),
            YamlCodec.intRange(0, 10_000).optional("actionbar-interval", 1),
            YamlCodec.NON_BLANK_STRING.required("preset"),
            RawSettings::new
    ).flatMap(OneBlockConfigCodec::compileSettings);

    private OneBlockConfigCodec() {}

    /** Decodes a single phase file from {@code phases/**&#47;*.yml}; returns {@code null} when disabled. */
    static @Nullable PhaseConfig decodePhaseFile(String entryId, YamlSection root, ConfigDiagnostics diag) {
        return decodePhaseFile(entryId, root, diag, VirtualBlockTypes::isMineableFullCube);
    }

    static @Nullable PhaseConfig decodePhaseFile(
            String entryId, YamlSection root, ConfigDiagnostics diag, Predicate<Material> blockValidator
    ) {
        YamlNode.Mapping mapping = root.asNode();
        int errBefore = diag.errors().size();
        OneBlockFxCodec.rejectUnknownKeys(mapping, PHASE_ROOT_KEYS, diag);
        YamlFieldReader r = mapping.reader(diag);
        boolean enabled = r.opt("enabled", YamlCodec.BOOL, true);
        String id = r.opt("id", YamlCodec.NON_BLANK_STRING, entryId);
        String title = r.req("title", YamlCodec.NON_BLANK_STRING);
        Long unlockAt = r.req("unlock-at", UNLOCK_AT_CODEC);
        List<StageEntry> entries = decodeEntryList(mapping.entries().get("entries"), diag, blockValidator);
        List<MilestoneSpec> milestones = decodeMilestoneList(mapping.entries().get("milestones"), diag, blockValidator);
        if (diag.errors().size() > errBefore || title == null || unlockAt == null || entries == null) {
            return null;
        }
        var result = compilePhase(id, title, unlockAt, entries, milestones, mapping, diag);
        return enabled ? result : null;
    }

    private static @Nullable List<StageEntry> decodeEntryList(
            @Nullable YamlNode node, ConfigDiagnostics diag, Predicate<Material> validator
    ) {
        if (!(node instanceof YamlNode.Seq seq) || seq.isEmpty()) {
            diag.error(node != null ? node.span() : SourceSpan.UNKNOWN,
                    node != null ? node.path() : "entries", "OneBlock phase requires a non-empty 'entries' list");
            return null;
        }
        List<StageEntry> out = new ArrayList<>(seq.size());
        for (YamlNode item : seq.elements()) {
            StageEntry entry = OneBlockEntryCodec.decodeEntry(item, diag, validator);
            if (entry != null) out.add(entry);
        }
        return out;
    }

    private static List<MilestoneSpec> decodeMilestoneList(
            @Nullable YamlNode node, ConfigDiagnostics diag, Predicate<Material> validator
    ) {
        if (node == null) return List.of();
        if (!(node instanceof YamlNode.Seq seq)) {
            diag.error(node.span(), node.path(), "'milestones' must be a list");
            return List.of();
        }
        List<MilestoneSpec> out = new ArrayList<>(seq.size());
        for (YamlNode item : seq.elements()) {
            MilestoneSpec ms = OneBlockEntryCodec.decodeMilestone(item, diag, validator);
            if (ms != null) out.add(ms);
        }
        return out;
    }

    private static @Nullable PhaseConfig compilePhase(
            String id, String title, long unlockAt, List<StageEntry> entries, List<MilestoneSpec> milestones,
            YamlNode.Mapping node, ConfigDiagnostics diag
    ) {
        if (entries.stream().noneMatch(entry -> entry.condition() == null)) {
            diag.error(node.span(), node.path(), "Phase '" + id + "' needs an unconditional fallback entry");
            return null;
        }
        int n = entries.size();
        StageEntry[] arr = entries.toArray(StageEntry[]::new);
        double[] weights = new double[n];
        double[] cumulative = new double[n];
        List<BlockStageEntry> blocks = new ArrayList<>(n);
        double total = 0.0D;
        boolean hasCond = false;
        boolean needsCamouflage = false;
        for (int i = 0; i < n; i++) {
            StageEntry e = arr[i];
            weights[i] = e.weight();
            total += e.weight();
            cumulative[i] = total;
            if (e.condition() != null) hasCond = true;
            if (e instanceof BlockStageEntry b) blocks.add(b);
            else if (needsCamouflage(e)) needsCamouflage = true;
        }
        List<MilestoneSpec> replace = new ArrayList<>();
        List<MilestoneSpec> overlay = new ArrayList<>();
        for (MilestoneSpec ms : milestones) {
            for (StageEntry pe : ms.pool()) if (needsCamouflage(pe)) needsCamouflage = true;
            if (ms.overlay()) overlay.add(ms);
            else replace.add(ms);
        }
        if (needsCamouflage && blocks.isEmpty()) {
            diag.error(node.span(), node.path(), "Phase '" + id + "' has camouflaged MOB/EVENT entries without any BLOCK entry");
            return null;
        }
        replace.sort(Comparator.comparingInt(MilestoneSpec::priority).reversed());
        overlay.sort(Comparator.comparingInt(MilestoneSpec::priority).reversed());
        return assemblePhase(id, title, unlockAt, arr, weights, cumulative, total, blocks, replace, overlay, hasCond);
    }

    private static PhaseConfig assemblePhase(
            String id, String title, long unlockAt, StageEntry[] arr, double[] weights, double[] cumulative,
            double total, List<BlockStageEntry> blocks, List<MilestoneSpec> replace,
            List<MilestoneSpec> overlay, boolean hasCond
    ) {
        BlockStageEntry[] fbArr = blocks.toArray(BlockStageEntry[]::new);
        double[] fbCum = new double[fbArr.length];
        double fbTotal = 0.0D;
        for (int i = 0; i < fbArr.length; i++) {
            fbTotal += fbArr[i].weight();
            fbCum[i] = fbTotal;
        }
        Component titleComp = MiniMessage.miniMessage().deserialize(title);
        return new PhaseConfig(id, title, titleComp, unlockAt, arr, weights, cumulative, total,
                fbArr, fbCum, fbTotal,
                replace.toArray(MilestoneSpec[]::new), overlay.toArray(MilestoneSpec[]::new), hasCond,
                hasCond || conditional(replace) || conditional(overlay));
    }

    private static boolean conditional(List<MilestoneSpec> milestones) {
        for (MilestoneSpec ms : milestones) {
            if (ms.condition() != null) return true;
            for (var child : ms.pool()) if (child.condition() != null) return true;
        }
        return false;
    }

    private static boolean needsCamouflage(StageEntry entry) {
        return (entry instanceof MobStageEntry m && m.display() == null)
                || (entry instanceof EventStageEntry ev && ev.display() == null);
    }

    private static @Nullable Settings compileSettings(RawSettings raw, YamlNode node, ConfigDiagnostics diag) {
        if (node instanceof YamlNode.Mapping map) validateSettingsKeys(map, diag);
        if (diag.hasErrors()) return null;
        List<Dimension> dims = raw.dimensions.isEmpty() ? defaultDimensions() : List.copyOf(raw.dimensions);
        var names = new java.util.HashSet<String>();
        for (var d : dims) {
            if (!names.add(d.name().toLowerCase(java.util.Locale.ROOT))) diag.error(node.span(), "dimensions", "重复世界名 " + d.name());
        }
        for (var expected : List.of(World.Environment.NORMAL, World.Environment.NETHER, World.Environment.THE_END)) {
            long matches = dims.stream().filter(d -> d.environment() == expected).count();
            if (matches != 1) diag.error(node.span(), node.path(), "Expected one " + expected + " dimension");
        }
        if (diag.hasErrors()) return null;
        Blueprint blueprint = GameModeProfileCodecs.compileBlueprint("oneblock", raw.blueprint, dims);
        return new Settings(raw.grid, dims, blueprint, raw.privateDrops, raw.actionBarInterval, raw.preset);
    }

    static void validateSettingsKeys(YamlNode.Mapping map, ConfigDiagnostics diag) {
        OneBlockFxCodec.rejectUnknownKeys(map, SETTINGS_KEYS, diag);
        if (map.entries().get("grid") instanceof YamlNode.Mapping g) {
            OneBlockFxCodec.rejectUnknownKeys(g, GRID_KEYS, diag);
        }
        if (map.entries().get("dimensions") instanceof YamlNode.Seq seq) {
            for (YamlNode el : seq.elements()) {
                if (el instanceof YamlNode.Mapping d) OneBlockFxCodec.rejectUnknownKeys(d, DIMENSION_KEYS, diag);
            }
        }
        if (map.entries().get("blueprint") instanceof YamlNode.Mapping bp) {
            OneBlockFxCodec.rejectUnknownKeys(bp, BLUEPRINT_KEYS, diag);
            if (bp.entries().get("placement") instanceof YamlNode.Mapping pl) {
                OneBlockFxCodec.rejectUnknownKeys(pl, PLACEMENT_KEYS, diag);
                if (pl.entries().get("spawn") instanceof YamlNode.Mapping sp) {
                    OneBlockFxCodec.rejectUnknownKeys(sp, SPAWN_KEYS, diag);
                }
            }
        }
    }

    private static List<Dimension> defaultDimensions() {
        return List.of(
                new Dimension("oneblock_islands", World.Environment.NORMAL, Biome.PLAINS),
                new Dimension("oneblock_nether", World.Environment.NETHER, Biome.NETHER_WASTES),
                new Dimension("oneblock_end", World.Environment.THE_END, Biome.THE_END)
        );
    }
}
