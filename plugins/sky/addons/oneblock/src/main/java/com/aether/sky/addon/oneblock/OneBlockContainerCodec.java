package com.aether.sky.addon.oneblock;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlFieldReader;
import com.aether.core.config.YamlNode;
import com.aether.core.execution.ActionParser;
import com.aether.core.execution.ActionProgram;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.item.Materials;
import com.aether.engine.item.YamlItemParser;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.ui.menu.MenuLayout;
import com.aether.engine.virtualblock.VirtualBlockTypes;
import com.aether.sky.addon.oneblock.OneBlockConfig.ContainerSpec;
import com.aether.sky.addon.oneblock.OneBlockConfig.LootEntry;
import com.aether.sky.addon.oneblock.OneBlockContainerLayout.CenterSpacing;
import com.aether.sky.addon.oneblock.OneBlockContainerLayout.FixedBinding;
import com.aether.sky.addon.oneblock.OneBlockContainerLayout.FixedItem;
import com.aether.sky.addon.oneblock.OneBlockContainerLayout.LayoutMode;
import com.aether.sky.addon.oneblock.OneBlockContainerLayout.LootBinding;
import com.aether.sky.addon.oneblock.OneBlockContainerLayout.PatternBinding;
import com.aether.sky.addon.oneblock.OneBlockContainerLayout.PatternSpec;
import com.aether.sky.addon.oneblock.OneBlockEntryCodec.CommonHooks;
import com.aether.sky.addon.oneblock.OneBlockStageModel.ContainerStageEntry;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Material;
import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/** YAML decoder for {@link ContainerStageEntry} and multi-mode {@link ContainerSpec} layouts. */
final class OneBlockContainerCodec {

    static final YamlCodec<LootEntry> LOOT_CODEC = YamlCodec.record(
            YamlCodec.doubleRange(0.0001D, 1_000_000.0D).optional("weight", 1.0D),
            YamlItemParser.codec().required("item"),
            LootEntry::new);
    static final YamlCodec<List<LootEntry>> LOOT_LIST = YamlCodec.listOf(LOOT_CODEC);

    private static final YamlCodec<FixedItem> FIXED_ITEM_CODEC = YamlCodec.record(
            YamlCodec.intRange(-1, 53).optional("slot", -1),
            YamlItemParser.codec().required("item"),
            FixedItem::new);
    private static final YamlCodec<List<FixedItem>> FIXED_LIST = YamlCodec.listOf(FIXED_ITEM_CODEC);
    private static final YamlCodec<List<String>> STRING_LIST = YamlCodec.listOf(YamlCodec.NON_BLANK_STRING);
    private static final YamlCodec<LayoutMode> LAYOUT_CODEC = YamlCodec.enumOf(LayoutMode.class);
    private static final YamlCodec<CenterSpacing> SPACING_CODEC = YamlCodec.enumOf(CenterSpacing.class);

    private OneBlockContainerCodec() {}

    static @Nullable ContainerStageEntry decodeContainerEntry(
            YamlNode.Mapping map, YamlFieldReader r, double weight, CommonHooks hooks,
            ConfigDiagnostics diag, Predicate<Material> validator, ActionParser actions
    ) {
        String blockName = r.opt("block", YamlCodec.NON_BLANK_STRING, "BARREL");
        Material block = Materials.match(blockName);
        if (block == null || !validator.test(block)) {
            diag.error(map.span(), map.path(), "Container block must be a full-cube solid block: " + blockName);
            return null;
        }
        MenuKind explicitKind = r.optNullable("menu-kind", YamlCodec.enumOf(MenuKind.class));
        MenuKind kind = explicitKind != null ? explicitKind : VirtualBlockTypes.containerMenuKind(block);
        if (kind == null) kind = MenuKind.CHEST_3;
        String title = r.opt("title", YamlCodec.NON_BLANK_STRING, OneBlockConfig.DEFAULT_CONTAINER_TITLE);
        LayoutMode layout = r.opt("layout", LAYOUT_CODEC, LayoutMode.RANDOM);
        CenterSpacing spacing = r.opt("spacing", SPACING_CODEC, CenterSpacing.SPREAD);
        List<FixedItem> fixed = r.opt("fixed", FIXED_LIST, List.of());
        List<LootEntry> loot = r.opt("loot", LOOT_LIST, List.of());
        int rolls = r.opt("rolls", YamlCodec.intRange(0, 54), loot.isEmpty() ? 0 : 4);
        boolean uniqueLoot = r.opt("unique-loot", YamlCodec.BOOL, false);
        int bonusExp = r.opt("bonus-exp", YamlCodec.intRange(0, 10_000), 12);
        boolean dropBlock = r.opt("drop-block", YamlCodec.BOOL, false);
        ActionProgram onOpen = r.optNullable("on-open", actions.programCodec());
        PatternSpec pattern = layout == LayoutMode.PATTERN ? decodePattern(map, r, kind, loot, diag) : null;
        if (layout == LayoutMode.PATTERN && pattern == null) return null;
        if (!validateContainerSlots(map, kind, fixed, rolls, diag)) return null;
        double[] cum = cumulativeLoot(loot);
        double total = cum.length == 0 ? 0.0D : cum[cum.length - 1];
        ContainerSpec spec = new ContainerSpec(block, kind, title, MiniMessage.miniMessage().deserialize(title),
                layout, spacing, pattern, fixed, loot, cum, total, rolls, uniqueLoot, bonusExp, dropBlock, onOpen);
        return new ContainerStageEntry(weight, spec, hooks.condition(), hooks.onAppear(), hooks.onBreak());
    }

    static double[] cumulativeLoot(List<LootEntry> loot) {
        double[] cum = new double[loot.size()];
        double total = 0.0D;
        for (int i = 0; i < loot.size(); i++) {
            total += loot.get(i).weight();
            cum[i] = total;
        }
        return cum;
    }

    private static boolean validateContainerSlots(
            YamlNode.Mapping map, MenuKind kind, List<FixedItem> fixed, int rolls, ConfigDiagnostics diag
    ) {
        if (rolls > kind.size()) {
            diag.error(map.span(), map.path(), "Container rolls (" + rolls + ") exceed "
                    + kind + " slot capacity (" + kind.size() + ")");
            return false;
        }
        boolean[] occupied = new boolean[kind.size()];
        for (FixedItem item : fixed) {
            if (item.slot() >= kind.size()) {
                diag.error(map.span(), map.path(), "Fixed slot " + item.slot() + " exceeds " + kind + " capacity " + kind.size());
                return false;
            }
            if (item.slot() >= 0) {
                if (occupied[item.slot()]) {
                    diag.error(map.span(), map.path(), "Duplicate fixed container slot: " + item.slot());
                    return false;
                }
                occupied[item.slot()] = true;
            }
        }
        return true;
    }

    private static @Nullable PatternSpec decodePattern(
            YamlNode.Mapping map, YamlFieldReader r, MenuKind kind, List<LootEntry> loot, ConfigDiagnostics diag
    ) {
        List<String> rows = r.req("pattern", STRING_LIST);
        YamlNode symNode = map.entries().get("symbols");
        if (rows == null || !(symNode instanceof YamlNode.Mapping symMap)) {
            diag.error(map.span(), map.path(), "PATTERN layout requires 'pattern' rows and 'symbols' mapping");
            return null;
        }
        MenuLayout grid;
        try {
            grid = MenuLayout.of(kind, rows.toArray(String[]::new));
        } catch (IllegalArgumentException ex) {
            diag.error(map.span(), map.path() + ".pattern", ex.getMessage());
            return null;
        }
        Map<Character, PatternBinding> bindings = decodePatternSymbols(symMap, loot, diag);
        if (bindings == null) return null;
        for (char sym : grid.symbols()) {
            if (sym != '.' && sym != ' ' && !bindings.containsKey(sym)) {
                diag.error(map.span(), map.path() + ".pattern", "Undefined pattern symbol '" + sym + "'");
                return null;
            }
        }
        return new PatternSpec(grid, bindings);
    }

    private static @Nullable Map<Character, PatternBinding> decodePatternSymbols(
            YamlNode.Mapping symMap, List<LootEntry> loot, ConfigDiagnostics diag
    ) {
        Map<Character, PatternBinding> out = new LinkedHashMap<>();
        for (var e : symMap.entries().entrySet()) {
            if (e.getKey().length() != 1) {
                diag.error(e.getValue().span(), e.getValue().path(), "Pattern symbol key must be a single char: " + e.getKey());
                return null;
            }
            char sym = e.getKey().charAt(0);
            if (!(e.getValue() instanceof YamlNode.Mapping sm)) {
                diag.error(e.getValue().span(), e.getValue().path(), "Pattern symbol '" + sym + "' must be a mapping");
                return null;
            }
            YamlFieldReader sr = sm.reader(diag);
            if (sr.opt("from-loot", YamlCodec.BOOL, false)) {
                if (loot.isEmpty()) {
                    diag.error(sm.span(), sm.path(), "Pattern symbol '" + sym + "' uses from-loot without 'loot' entries");
                    return null;
                }
                out.put(sym, LootBinding.INSTANCE);
            } else {
                ItemSpec item = sr.req("item", YamlItemParser.codec());
                if (item == null) return null;
                out.put(sym, new FixedBinding(item));
            }
        }
        return out;
    }
}
