package com.aether.sky.addon.oneblock;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlFieldReader;
import com.aether.core.config.YamlInheritance;
import com.aether.core.config.YamlNode;
import com.aether.core.config.YamlSection;
import com.aether.core.execution.ActionParser;
import com.aether.core.execution.ActionProgram;
import com.aether.core.execution.ConditionExpr;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.virtualblock.VirtualBlockTypes;
import com.aether.engine.virtualblock.VirtualWorkstationKind;
import com.aether.sky.addon.oneblock.OneBlockConfig.BlockEntry;
import com.aether.sky.addon.oneblock.OneBlockConfig.LootEntry;
import com.aether.sky.addon.oneblock.OneBlockEncounterCodec.FxPair;
import com.aether.sky.addon.oneblock.OneBlockStageModel.BlockStageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.EntryKind;
import com.aether.sky.addon.oneblock.OneBlockStageModel.EventStageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.MilestoneSpec;
import com.aether.sky.addon.oneblock.OneBlockStageModel.MobStageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.ParticleBurstSpec;
import com.aether.sky.addon.oneblock.OneBlockStageModel.StageEntry;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Dispatcher YAML compiler for unified {@link StageEntry} records, {@link MilestoneSpec}
 * schedules, and {@code use:} cross-file template overrides via {@link YamlInheritance}.
 */
final class OneBlockEntryCodec {

    record WeightedToken(String id, double weight, Map<String, String> properties) {}

    record CommonHooks(
            @Nullable ConditionExpr condition,
            @Nullable ActionProgram onAppear,
            @Nullable ActionProgram onBreak
    ) {}

    private static final ActionParser ACTIONS = ActionParser.core();
    private static final int[] EMPTY_STAGES = new int[0];
    private static final YamlCodec<Map<String, String>> STRING_MAP = YamlCodec.mapOf(YamlCodec.STRING);
    private static final YamlCodec<EntryKind> KIND_CODEC = YamlCodec.enumOf(EntryKind.class);

    private OneBlockEntryCodec() {}

    static @Nullable StageEntry decodeEntry(
            YamlNode node, Map<String, YamlSection> templates, ConfigDiagnostics diag, Predicate<Material> validator
    ) {
        if (node instanceof YamlNode.Scalar scalar) {
            WeightedToken tok = parseScalarToken(scalar.asString(), node, diag);
            return tok == null ? null : buildSimpleBlockEntry(tok, node, diag, validator);
        }
        if (!(node instanceof YamlNode.Mapping rawMap)) {
            diag.error(node.span(), node.path(), "Stage entry must be 'BLOCK:weight' scalar or mapping");
            return null;
        }
        YamlNode.Mapping map = resolveTemplateUse(rawMap, templates, diag, 0);
        if (map == null) return null;
        YamlFieldReader r = map.reader(diag);
        EntryKind kind = r.opt("type", KIND_CODEC, EntryKind.BLOCK);
        double weight = r.opt("weight", YamlCodec.doubleRange(0.0001D, 1_000_000.0D), 1.0D);
        CommonHooks hooks = decodeHooks(r);
        return switch (kind) {
            case BLOCK -> decodeBlockEntry(map, r, weight, hooks, diag, validator);
            case CONTAINER -> OneBlockContainerCodec.decodeContainerEntry(map, r, weight, hooks, diag, validator, ACTIONS);
            case MOB -> OneBlockEncounterCodec.decodeMobEntry(map, r, weight, hooks, diag, validator);
            case EVENT -> OneBlockEncounterCodec.decodeEventEntry(map, r, weight, hooks, diag, validator);
        };
    }

    static @Nullable MilestoneSpec decodeMilestone(
            YamlNode node, Map<String, YamlSection> templates, ConfigDiagnostics diag, Predicate<Material> validator
    ) {
        if (!(node instanceof YamlNode.Mapping map)) {
            diag.error(node.span(), node.path(), "Milestone must be a mapping");
            return null;
        }
        YamlFieldReader r = map.reader(diag);
        int[] exactStages = decodeStageList(map.entries().get("at"), diag);
        int every = r.opt("every", YamlCodec.intRange(0, 1_000_000), 0);
        if (exactStages.length == 0 && every <= 0) {
            diag.error(map.span(), map.path(), "Milestone requires 'at' stage list or positive 'every' interval");
            return null;
        }
        int offset = r.opt("offset", YamlCodec.intRange(0, 1_000_000), 0);
        int from = r.opt("from", YamlCodec.intRange(0, Integer.MAX_VALUE), 0);
        int to = r.opt("to", YamlCodec.intRange(0, Integer.MAX_VALUE), 0);
        int defaultPriority = exactStages.length > 0 && every == 0 ? 100 : 10;
        int priority = r.opt("priority", YamlCodec.INT, defaultPriority);
        ConditionExpr cond = r.has("when")
                ? r.optNullable("when", ACTIONS.conditionCodec())
                : r.optNullable("condition", ACTIONS.conditionCodec());
        List<StageEntry> pool = decodeMilestonePool(map, templates, diag, validator);
        if (pool == null || pool.isEmpty()) return null;
        boolean overlay = r.opt("overlay", YamlCodec.BOOL, isAllCamouflaged(pool));
        return buildMilestone(exactStages, every, offset, from, to, priority, overlay, pool, cond);
    }

    static @Nullable WeightedToken decodeWeightedToken(YamlNode node, ConfigDiagnostics diag) {
        if (node instanceof YamlNode.Scalar scalar) return parseScalarToken(scalar.asString(), node, diag);
        if (node instanceof YamlNode.Mapping mapping) {
            YamlFieldReader r = mapping.reader(diag);
            String id = r.optNullable("id", YamlCodec.NON_BLANK_STRING);
            Double weight = r.optNullable("weight", YamlCodec.DOUBLE);
            double w = weight == null ? 1.0D : weight;
            if (id == null || !(w > 0.0D && Double.isFinite(w))) {
                diag.error(node.span(), node.path(), "Weighted entry requires non-blank 'id' and positive 'weight'");
                return null;
            }
            return new WeightedToken(id.strip(), w, Map.of());
        }
        diag.error(node.span(), node.path(), "Expected 'ID:weight' scalar or {id, weight} mapping");
        return null;
    }

    private static @Nullable List<StageEntry> decodeMilestonePool(
            YamlNode.Mapping map, Map<String, YamlSection> templates, ConfigDiagnostics diag, Predicate<Material> validator
    ) {
        YamlNode poolNode = map.entries().get("pool");
        if (poolNode != null) {
            if (!(poolNode instanceof YamlNode.Seq seq) || seq.isEmpty()) {
                diag.error(poolNode.span(), poolNode.path(), "Milestone 'pool' must be a non-empty list");
                return null;
            }
            List<StageEntry> out = new ArrayList<>(seq.size());
            for (YamlNode item : seq.elements()) {
                StageEntry entry = decodeEntry(item, templates, diag, validator);
                if (entry != null) out.add(entry);
            }
            return out;
        }
        StageEntry single = decodeEntry(map, templates, diag, validator);
        return single == null ? null : List.of(single);
    }

    private static int[] decodeStageList(@Nullable YamlNode node, ConfigDiagnostics diag) {
        if (node == null) return EMPTY_STAGES;
        if (!(node instanceof YamlNode.Seq seq)) {
            diag.error(node.span(), node.path(), "Milestone 'at' must be a list of positive stage numbers");
            return EMPTY_STAGES;
        }
        int[] out = new int[seq.size()];
        int count = 0;
        for (YamlNode item : seq.elements()) {
            Integer parsed = YamlCodec.intRange(1, Integer.MAX_VALUE).decode(item, diag);
            if (parsed != null) out[count++] = parsed;
        }
        return count == out.length ? out : java.util.Arrays.copyOf(out, count);
    }

    private static MilestoneSpec buildMilestone(
            int[] exact, int every, int offset, int from, int to, int priority,
            boolean overlay, List<StageEntry> pool, @Nullable ConditionExpr cond
    ) {
        double[] cum = new double[pool.size()];
        double total = 0.0D;
        for (int i = 0; i < pool.size(); i++) {
            total += pool.get(i).weight();
            cum[i] = total;
        }
        return new MilestoneSpec(exact, every, offset, from, to, priority, overlay, pool, cum, total, cond);
    }

    private static boolean isAllCamouflaged(List<StageEntry> pool) {
        for (StageEntry e : pool) {
            if (e instanceof MobStageEntry m && m.display() == null) continue;
            if (e instanceof EventStageEntry ev && ev.display() == null) continue;
            return false;
        }
        return true;
    }

    private static YamlNode.@Nullable Mapping resolveTemplateUse(
            YamlNode.Mapping rawMap, Map<String, YamlSection> templates, ConfigDiagnostics diag, int depth
    ) {
        YamlNode useNode = rawMap.entries().get("use");
        if (useNode == null) return rawMap;
        if (depth > 8) {
            diag.error(rawMap.span(), rawMap.path(), "Cyclic or overly deep template 'use:' reference");
            return null;
        }
        if (!(useNode instanceof YamlNode.Scalar scalar) || scalar.asString().isBlank()) {
            diag.error(useNode.span(), useNode.path(), "'use' must be a non-blank template ID");
            return null;
        }
        String tplId = scalar.asString().strip();
        YamlSection tpl = templates.get(tplId);
        if (tpl == null) {
            diag.error(useNode.span(), useNode.path(), "Unknown OneBlock template '" + tplId + "'");
            return null;
        }
        YamlNode.Mapping baseMap = resolveTemplateUse(tpl.asNode(), templates, diag, depth + 1);
        if (baseMap == null) return null;
        return YamlInheritance.deepMerge(baseMap.section(), rawMap.section()).asNode();
    }

    private static @Nullable BlockStageEntry buildSimpleBlockEntry(
            WeightedToken tok, YamlNode node, ConfigDiagnostics diag, Predicate<Material> validator
    ) {
        BlockEntry entry = OneBlockConfig.parseBlockEntry(tok.id, tok.properties, validator);
        if (entry == null) {
            diag.error(node.span(), node.path(), "OneBlock pool requires full-cube solid or custom block: " + tok.id);
            return null;
        }
        return makeBlockStageEntry(entry, tok.weight, List.of(), false, 0, null, null, new CommonHooks(null, null, null));
    }

    private static @Nullable BlockStageEntry decodeBlockEntry(
            YamlNode.Mapping map, YamlFieldReader r, double weight, CommonHooks hooks,
            ConfigDiagnostics diag, Predicate<Material> validator
    ) {
        String id = r.has("block")
                ? r.req("block", YamlCodec.NON_BLANK_STRING)
                : r.req("id", YamlCodec.NON_BLANK_STRING);
        Map<String, String> props = r.opt("properties", STRING_MAP, Map.of());
        List<LootEntry> extraDrops = r.opt("drops", OneBlockContainerCodec.LOOT_LIST, List.of());
        boolean replaceDrops = r.opt("replace-drops", YamlCodec.BOOL, false);
        int bonusExp = r.opt("bonus-exp", YamlCodec.intRange(0, 10_000), 0);
        FxPair fx = OneBlockEncounterCodec.decodeFx(r, map, diag);
        if (id == null) return null;
        BlockEntry block = OneBlockConfig.parseBlockEntry(id, props, validator);
        if (block == null) {
            diag.error(map.span(), map.path(), "OneBlock pool requires full-cube solid or custom block: " + id);
            return null;
        }
        return makeBlockStageEntry(block, weight, extraDrops, replaceDrops, bonusExp, fx.particle(), fx.sound(), hooks);
    }

    private static BlockStageEntry makeBlockStageEntry(
            BlockEntry block, double weight, List<LootEntry> extraDrops, boolean replaceDrops, int bonusExp,
            @Nullable ParticleBurstSpec particle, @Nullable Sound sound, CommonHooks hooks
    ) {
        MenuKind kind = null;
        VirtualWorkstationKind station = null;
        Component title = null;
        if (!block.isCustom()) {
            Material mat = block.vanillaMaterial();
            kind = VirtualBlockTypes.containerMenuKind(mat);
            station = VirtualBlockTypes.workstationKind(mat);
            title = (kind != null || station != null) ? VirtualBlockTypes.defaultBlockTitle(mat) : null;
        }
        return new BlockStageEntry(block, weight, kind, station, title, extraDrops, replaceDrops, bonusExp,
                particle, sound, hooks.condition(), hooks.onAppear(), hooks.onBreak());
    }

    private static CommonHooks decodeHooks(YamlFieldReader r) {
        ConditionExpr cond = r.has("when")
                ? r.optNullable("when", ACTIONS.conditionCodec())
                : r.optNullable("condition", ACTIONS.conditionCodec());
        ActionProgram onAppear = r.optNullable("on-appear", ACTIONS.programCodec());
        ActionProgram onBreak = r.optNullable("on-break", ACTIONS.programCodec());
        return new CommonHooks(cond, onAppear, onBreak);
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
            try {
                weight = Double.parseDouble(stripped.substring(colon + 1).strip());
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
}
