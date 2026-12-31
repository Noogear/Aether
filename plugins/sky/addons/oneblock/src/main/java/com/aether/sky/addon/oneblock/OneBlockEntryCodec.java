package com.aether.sky.addon.oneblock;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlFieldReader;
import com.aether.core.config.YamlNode;
import com.aether.core.execution.ActionParser;
import com.aether.core.execution.ActionProgram;
import com.aether.core.execution.ConditionExpr;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.virtualblock.VirtualBlockTypes;
import com.aether.engine.virtualblock.VirtualWorkstationKind;
import com.aether.sky.addon.oneblock.OneBlockConfig.BlockEntry;
import com.aether.sky.addon.oneblock.OneBlockFxCodec.Fx;
import com.aether.sky.addon.oneblock.OneBlockRanges.IntRange;
import com.aether.sky.addon.oneblock.OneBlockRanges.SoundSpec;
import com.aether.sky.addon.oneblock.OneBlockStageModel.BlockStageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.EntryKind;
import com.aether.sky.addon.oneblock.OneBlockStageModel.EventStageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.MilestoneSpec;
import com.aether.sky.addon.oneblock.OneBlockStageModel.MobStageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.ParticleBurstSpec;
import com.aether.sky.addon.oneblock.OneBlockStageModel.StageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.VanillaOverwrite;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Dispatcher YAML compiler for explicit {@link StageEntry} records and {@link MilestoneSpec}
 * schedules (zero template inheritance, strict unknown-key rejection, per-entry enabled/debug).
 */
final class OneBlockEntryCodec {

    record CommonHooks(
            boolean enabled,
            boolean debug,
            List<String> tags,
            @Nullable ConditionExpr condition,
            @Nullable ActionProgram onAppear,
            @Nullable ActionProgram onBreak,
            @Nullable ActionProgram onOpen
    ) {}

    static final ActionParser ACTIONS = ActionParser.core();
    static final YamlCodec<IntRange> EXP_RANGE = OneBlockRanges.intRange(0, 10_000);
    private static final int[] EMPTY_STAGES = new int[0];
    private static final YamlCodec<Map<String, String>> STRING_MAP = YamlCodec.mapOf(YamlCodec.STRING);
    private static final YamlCodec<EntryKind> KIND_CODEC = OneBlockFxCodec.lowerEnum(EntryKind.class);
    private static final YamlCodec<VanillaOverwrite> OVERWRITE_CODEC = OneBlockFxCodec.lowerEnum(VanillaOverwrite.class);
    private static final Set<String> MILESTONE_KEYS = Set.of(
            "enabled", "debug", "at", "every", "offset", "range", "priority", "when", "overlay", "pool"
    );
    private static final Set<String> RANGE_KEYS = Set.of("min", "max");
    private static final Set<String> HOOK_KEYS = Set.of("appear", "break");
    private static final Set<String> CONTAINER_HOOK_KEYS = Set.of("appear", "break", "open");
    private static final Set<String> BLOCK_KEYS = Set.of(
            "kind", "enabled", "debug", "weight", "tags", "when", "hooks", "particle", "sound",
            "block", "properties", "fixed", "overwrite", "bonus-exp"
    );

    private OneBlockEntryCodec() {}

    static @Nullable StageEntry decodeEntry(
            YamlNode node, ConfigDiagnostics diag, Predicate<Material> validator
    ) {
        if (!(node instanceof YamlNode.Mapping map)) {
            diag.error(node.span(), node.path(), "Stage entry must be a mapping with 'kind'");
            return null;
        }
        YamlFieldReader r = map.reader(diag);
        EntryKind kind = r.req("kind", KIND_CODEC);
        if (kind == null) return null;
        double weight = r.opt("weight", YamlCodec.doubleRange(0.0001D, 1_000_000.0D), 1.0D);
        CommonHooks hooks = decodeHooks(map, r, diag, kind == EntryKind.CONTAINER);
        StageEntry decoded = switch (kind) {
            case BLOCK -> decodeBlockEntry(map, r, weight, hooks, diag, validator);
            case CONTAINER -> OneBlockContainerCodec.decodeContainerEntry(map, r, weight, hooks, diag, validator);
            case MOB -> OneBlockEncounterCodec.decodeMobEntry(map, r, weight, hooks, diag, validator);
            case EVENT -> OneBlockEncounterCodec.decodeEventEntry(map, r, weight, hooks, diag, validator);
        };
        return hooks.enabled() ? decoded : null;
    }

    static @Nullable MilestoneSpec decodeMilestone(
            YamlNode node, ConfigDiagnostics diag, Predicate<Material> validator
    ) {
        if (!(node instanceof YamlNode.Mapping map)) {
            diag.error(node.span(), node.path(), "Milestone must be a mapping");
            return null;
        }
        OneBlockFxCodec.rejectUnknownKeys(map, MILESTONE_KEYS, diag);
        YamlFieldReader r = map.reader(diag);
        boolean enabled = r.opt("enabled", YamlCodec.BOOL, true);
        boolean debug = r.opt("debug", YamlCodec.BOOL, false);
        int[] exactStages = decodeStageList(map.entries().get("at"), diag);
        int every = r.opt("every", YamlCodec.intRange(0, 1_000_000), 0);
        checkSchedule(map, r, diag, exactStages, every);
        int offset = r.opt("offset", YamlCodec.intRange(0, 1_000_000), 0);
        int[] range = decodeRange(map.entries().get("range"), diag);
        int defaultPriority = exactStages.length > 0 && every == 0 ? 100 : 10;
        int priority = r.opt("priority", YamlCodec.INT, defaultPriority);
        ConditionExpr cond = r.optNullable("when", ACTIONS.conditionCodec());
        List<StageEntry> pool = decodeMilestonePool(map, enabled, diag, validator);
        boolean overlay = r.opt("overlay", YamlCodec.BOOL, pool != null && isAllCamouflaged(pool));
        if (!enabled || pool == null || pool.isEmpty()) return null;
        return buildMilestone(exactStages, every, offset, range[0], range[1], priority, overlay, pool, cond, debug);
    }

    private static void checkSchedule(YamlNode.Mapping map, YamlFieldReader r, ConfigDiagnostics diag, int[] exactStages, int every) {
        if (exactStages.length == 0 && every <= 0) {
            diag.error(map.span(), map.path(), "Milestone requires 'at' stage list or positive 'every' interval");
        }
        if (every == 0 && (r.has("offset") || r.has("range"))) {
            diag.error(map.span(), map.path(), "仅周期里程碑可指定 offset 或 range");
        }
    }

    private static int[] decodeRange(@Nullable YamlNode node, ConfigDiagnostics diag) {
        if (node == null) return new int[]{0, 0};
        if (!(node instanceof YamlNode.Mapping map)) {
            diag.error(node.span(), node.path(), "Milestone 'range' must be a mapping with 'min'/'max'");
            return new int[]{0, 0};
        }
        OneBlockFxCodec.rejectUnknownKeys(map, RANGE_KEYS, diag);
        YamlFieldReader r = map.reader(diag);
        int min = r.opt("min", YamlCodec.intRange(0, Integer.MAX_VALUE), 0);
        int max = r.opt("max", YamlCodec.intRange(0, Integer.MAX_VALUE), 0);
        if (max > 0 && max < min) {
            diag.error(map.span(), map.path(), "Milestone range 'max' (" + max + ") must be >= 'min' (" + min + ")");
        }
        return new int[]{min, max};
    }

    private static @Nullable List<StageEntry> decodeMilestonePool(
            YamlNode.Mapping map, boolean milestoneEnabled, ConfigDiagnostics diag, Predicate<Material> validator
    ) {
        YamlNode poolNode = map.entries().get("pool");
        if (!(poolNode instanceof YamlNode.Seq seq) || seq.isEmpty()) {
            diag.error(poolNode != null ? poolNode.span() : map.span(),
                    poolNode != null ? poolNode.path() : map.path() + ".pool",
                    "Milestone requires a non-empty 'pool' list");
            return null;
        }
        List<StageEntry> out = new ArrayList<>(seq.size());
        for (YamlNode item : seq.elements()) {
            StageEntry entry = decodeEntry(item, diag, validator);
            if (entry != null) out.add(entry);
        }
        if (milestoneEnabled && out.isEmpty()) {
            diag.error(poolNode.span(), poolNode.path(), "Milestone 'pool' requires at least one enabled entry");
            return null;
        }
        return out;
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
        return count == out.length ? out : Arrays.copyOf(out, count);
    }

    private static MilestoneSpec buildMilestone(
            int[] exact, int every, int offset, int from, int to, int priority,
            boolean overlay, List<StageEntry> pool, @Nullable ConditionExpr cond, boolean debug
    ) {
        double[] cum = new double[pool.size()];
        double total = 0.0D;
        for (int i = 0; i < pool.size(); i++) {
            total += pool.get(i).weight();
            cum[i] = total;
        }
        return new MilestoneSpec(exact, every, offset, from, to, priority, overlay, pool, cum, total, cond, debug);
    }

    private static boolean isAllCamouflaged(List<StageEntry> pool) {
        for (StageEntry e : pool) {
            if (e instanceof MobStageEntry m && m.display() == null) continue;
            if (e instanceof EventStageEntry ev && ev.display() == null) continue;
            return false;
        }
        return true;
    }

    private static @Nullable BlockStageEntry decodeBlockEntry(
            YamlNode.Mapping map, YamlFieldReader r, double weight, CommonHooks hooks,
            ConfigDiagnostics diag, Predicate<Material> validator
    ) {
        OneBlockFxCodec.rejectUnknownKeys(map, BLOCK_KEYS, diag);
        String id = r.req("block", YamlCodec.NON_BLANK_STRING);
        Map<String, String> props = r.opt("properties", STRING_MAP, Map.of());
        List<ItemSpec> fixedDrops = OneBlockContainerCodec.decodeSimpleFixedList(map.entries().get("fixed"), diag);
        VanillaOverwrite overwrite = r.opt("overwrite", OVERWRITE_CODEC, VanillaOverwrite.NONE);
        IntRange bonusExp = r.opt("bonus-exp", EXP_RANGE, IntRange.ZERO);
        Fx fx = OneBlockFxCodec.parseFx(map, diag, 24.0D, 12, 0.4F, 0.05F, 0.9F, 1.0F);
        if (id == null) return null;
        BlockEntry block = OneBlockConfig.parseBlockEntry(id, props, validator);
        if (block == null) {
            diag.error(map.span(), map.path(), "OneBlock pool requires full-cube solid or custom block: " + id);
            return null;
        }
        if (!block.isCustom() && r.has("properties")) diag.error(map.span(), map.path(), "原版方块不支持 properties");
        return makeBlockStageEntry(block, weight, fixedDrops, overwrite, bonusExp, fx.particle(), fx.sound(), hooks);
    }

    private static BlockStageEntry makeBlockStageEntry(
            BlockEntry block, double weight, List<ItemSpec> fixedDrops, VanillaOverwrite overwrite, IntRange bonusExp,
            @Nullable ParticleBurstSpec particle, @Nullable SoundSpec sound, CommonHooks hooks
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
        return new BlockStageEntry(block, weight, kind, station, title, fixedDrops, overwrite, bonusExp,
                particle, sound, hooks.tags(), hooks.condition(), hooks.onAppear(), hooks.onBreak(), hooks.debug());
    }

    private static CommonHooks decodeHooks(
            YamlNode.Mapping map, YamlFieldReader r, ConfigDiagnostics diag, boolean allowOpen
    ) {
        boolean enabled = r.opt("enabled", YamlCodec.BOOL, true);
        boolean debug = r.opt("debug", YamlCodec.BOOL, false);
        List<String> tags = r.opt("tags", YamlCodec.listOf(YamlCodec.NON_BLANK_STRING), List.of());
        ConditionExpr cond = r.optNullable("when", ACTIONS.conditionCodec());
        YamlNode hooksNode = map.entries().get("hooks");
        if (hooksNode == null) return new CommonHooks(enabled, debug, tags, cond, null, null, null);
        if (!(hooksNode instanceof YamlNode.Mapping hm)) {
            diag.error(hooksNode.span(), hooksNode.path(), "'hooks' must be a mapping");
            return new CommonHooks(enabled, debug, tags, cond, null, null, null);
        }
        OneBlockFxCodec.rejectUnknownKeys(hm, allowOpen ? CONTAINER_HOOK_KEYS : HOOK_KEYS, diag);
        YamlFieldReader hr = hm.reader(diag);
        ActionProgram appear = hr.optNullable("appear", ACTIONS.programCodec());
        ActionProgram onBreak = hr.optNullable("break", ACTIONS.programCodec());
        ActionProgram onOpen = allowOpen ? hr.optNullable("open", ACTIONS.programCodec()) : null;
        return new CommonHooks(enabled, debug, tags, cond, appear, onBreak, onOpen);
    }
}
