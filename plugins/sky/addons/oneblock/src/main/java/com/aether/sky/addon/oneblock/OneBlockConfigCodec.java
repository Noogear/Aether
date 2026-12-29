package com.aether.sky.addon.oneblock;

import com.aether.core.config.ConfigDiagnostics;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * YAML codec compiling OneBlock settings and unified phase definitions ({@code entries},
 * {@code milestones}, and phase-local/cross-file {@code templates}).
 */
final class OneBlockConfigCodec {

    private record RawSettings(
            Grid grid, List<Dimension> dimensions, BlueprintFields blueprint,
            boolean privateDrops, int actionBarInterval
    ) {}

    private static final BlueprintFields DEFAULT_BLUEPRINT = new BlueprintFields(
            "oneblock.blueprint-title", "oneblock.blueprint-desc", "GRASS_BLOCK",
            0L, "coins", OneBlockConfig.DEFAULT_PLACEMENT
    );
    private static final YamlCodec<BlueprintFields> BP_CODEC = GameModeProfileCodecs.blueprintFieldsCodec(
            DEFAULT_BLUEPRINT.titleKey(), DEFAULT_BLUEPRINT.descriptionKey(), OneBlockConfig.DEFAULT_PLACEMENT
    );
    private static final YamlCodec<Long> UNLOCK_AT_CODEC = YamlCodec.longRange(0L, Long.MAX_VALUE);

    static final YamlCodec<Settings> SETTINGS_CODEC = YamlCodec.record(
            GameModeProfileCodecs.GRID_CODEC.optional("grid", GameModeProfileCodecs.DEFAULT_GRID),
            YamlCodec.listOf(GameModeProfileCodecs.DIMENSION_CODEC).optional("dimensions", List.of()),
            BP_CODEC.optional("blueprint", DEFAULT_BLUEPRINT),
            YamlCodec.BOOL.optional("private-drops", true),
            YamlCodec.intRange(0, 10_000).optional("actionbar-interval", 1),
            RawSettings::new
    ).flatMap(OneBlockConfigCodec::compileSettings);

    private OneBlockConfigCodec() {}

    /** Returns {@code true} when a file inside {@code phases/**&#47;*.yml} only declares reusable templates. */
    static boolean isTemplateOnlyFile(YamlSection root) {
        Map<String, YamlNode> map = root.asNode().entries();
        if (!map.containsKey("templates")) return false;
        return !map.containsKey("entries") && !map.containsKey("title") && !map.containsKey("unlock-at");
    }

    /** Extracts top-level {@code templates:} mappings from any YAML file in {@code phases/}. */
    static Map<String, YamlSection> extractTemplates(YamlSection root, ConfigDiagnostics diag) {
        YamlNode tplNode = root.asNode().entries().get("templates");
        if (tplNode == null) return Map.of();
        if (!(tplNode instanceof YamlNode.Mapping tplMap)) {
            diag.error(tplNode.span(), tplNode.path(), "'templates' must be a mapping of templateId -> entry");
            return Map.of();
        }
        Map<String, YamlSection> out = new LinkedHashMap<>(tplMap.entries().size());
        for (var e : tplMap.entries().entrySet()) {
            if (!(e.getValue() instanceof YamlNode.Mapping entryMap)) {
                diag.error(e.getValue().span(), e.getValue().path(), "Template '" + e.getKey() + "' must be a mapping");
                continue;
            }
            out.put(e.getKey(), entryMap.section());
        }
        return out;
    }

    /** Decodes a single phase file from {@code phases/**&#47;*.yml}; returns {@code null} when disabled. */
    static @Nullable PhaseConfig decodePhaseFile(String entryId, YamlSection root, ConfigDiagnostics diag) {
        return decodePhaseFile(entryId, root, Map.of(), diag, VirtualBlockTypes::isMineableFullCube);
    }

    static @Nullable PhaseConfig decodePhaseFile(
            String entryId, YamlSection root, Map<String, YamlSection> globalTemplates,
            ConfigDiagnostics diag, Predicate<Material> blockValidator
    ) {
        YamlNode.Mapping mapping = root.asNode();
        int errBefore = diag.errors().size();
        YamlFieldReader r = mapping.reader(diag);
        if (!r.opt("enabled", YamlCodec.BOOL, true)) return null;
        String id = r.opt("id", YamlCodec.NON_BLANK_STRING, entryId);
        String title = r.req("title", YamlCodec.NON_BLANK_STRING);
        Long unlockAt = r.req("unlock-at", UNLOCK_AT_CODEC);
        Map<String, YamlSection> scopedTemplates = mergeTemplates(globalTemplates, root, diag);
        List<StageEntry> entries = decodeEntryList(mapping.entries().get("entries"), scopedTemplates, diag, blockValidator);
        List<MilestoneSpec> milestones = decodeMilestoneList(mapping.entries().get("milestones"), scopedTemplates, diag, blockValidator);
        if (diag.errors().size() > errBefore || title == null || unlockAt == null || entries == null) {
            return null;
        }
        return compilePhase(id, title, unlockAt, entries, milestones, mapping, diag);
    }

    private static Map<String, YamlSection> mergeTemplates(
            Map<String, YamlSection> global, YamlSection root, ConfigDiagnostics diag
    ) {
        Map<String, YamlSection> local = extractTemplates(root, diag);
        if (local.isEmpty()) return global;
        if (global.isEmpty()) return local;
        Map<String, YamlSection> merged = new LinkedHashMap<>(global);
        merged.putAll(local);
        return merged;
    }

    private static @Nullable List<StageEntry> decodeEntryList(
            @Nullable YamlNode node, Map<String, YamlSection> templates,
            ConfigDiagnostics diag, Predicate<Material> validator
    ) {
        if (!(node instanceof YamlNode.Seq seq) || seq.isEmpty()) {
            diag.error(node != null ? node.span() : com.aether.core.config.SourceSpan.UNKNOWN,
                    node != null ? node.path() : "entries", "OneBlock phase requires a non-empty 'entries' list");
            return null;
        }
        List<StageEntry> out = new ArrayList<>(seq.size());
        for (YamlNode item : seq.elements()) {
            StageEntry entry = OneBlockEntryCodec.decodeEntry(item, templates, diag, validator);
            if (entry != null) out.add(entry);
        }
        return out;
    }

    private static List<MilestoneSpec> decodeMilestoneList(
            @Nullable YamlNode node, Map<String, YamlSection> templates,
            ConfigDiagnostics diag, Predicate<Material> validator
    ) {
        if (node == null) return List.of();
        if (!(node instanceof YamlNode.Seq seq)) {
            diag.error(node.span(), node.path(), "'milestones' must be a list");
            return List.of();
        }
        List<MilestoneSpec> out = new ArrayList<>(seq.size());
        for (YamlNode item : seq.elements()) {
            MilestoneSpec ms = OneBlockEntryCodec.decodeMilestone(item, templates, diag, validator);
            if (ms != null) out.add(ms);
        }
        return out;
    }

    private static @Nullable PhaseConfig compilePhase(
            String id, String title, long unlockAt, List<StageEntry> entries, List<MilestoneSpec> milestones,
            YamlNode.Mapping node, ConfigDiagnostics diag
    ) {
        if (entries.isEmpty()) {
            diag.error(node.span(), node.path(), "OneBlock phase '" + id + "' requires at least one valid entry");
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
                replace.toArray(MilestoneSpec[]::new), overlay.toArray(MilestoneSpec[]::new), hasCond);
    }

    private static boolean needsCamouflage(StageEntry entry) {
        return (entry instanceof MobStageEntry m && m.display() == null)
                || (entry instanceof EventStageEntry ev && ev.display() == null);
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
}
