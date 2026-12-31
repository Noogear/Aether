package com.aether.sky.addon.oneblock;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlFieldReader;
import com.aether.core.config.YamlNode;
import com.aether.core.execution.ConditionExpr;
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
import com.aether.sky.addon.oneblock.OneBlockFxCodec.Fx;
import com.aether.sky.addon.oneblock.OneBlockRanges.IntRange;
import com.aether.sky.addon.oneblock.OneBlockStageModel.ContainerStageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.LootKind;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Material;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/** YAML decoder for {@link ContainerStageEntry}, explicit {@link LootEntry} tables, and container layouts. */
final class OneBlockContainerCodec {

    private static final Set<String> CONTAINER_KEYS = Set.of(
            "kind", "enabled", "debug", "weight", "tags", "when", "hooks", "particle", "sound",
            "block", "menu-kind", "title", "layout", "spacing", "pattern", "symbols",
            "fixed", "loot", "rolls", "unique-loot", "bonus-exp", "drop-block"
    );
    private static final Set<String> LOOT_ITEM_KEYS = Set.of("kind", "weight", "item", "amount", "when", "enabled", "debug");
    private static final Set<String> LOOT_EMPTY_KEYS = Set.of("kind", "weight", "when", "enabled", "debug");
    private static final Set<String> LOOT_EXP_KEYS = Set.of("kind", "weight", "value", "when", "enabled", "debug");
    private static final Set<String> FIXED_KEYS = Set.of("slot", "item");
    private static final Set<String> SIMPLE_FIXED_KEYS = Set.of("item");
    private static final Set<String> SYMBOL_ITEM_KEYS = Set.of("kind", "item");
    private static final Set<String> SYMBOL_LOOT_KEYS = Set.of("kind");

    private static final YamlCodec<FixedItem> FIXED_ITEM_CODEC = OneBlockContainerCodec::decodeFixedItem;
    private static final YamlCodec<List<FixedItem>> FIXED_LIST = YamlCodec.listOf(FIXED_ITEM_CODEC);
    private static final YamlCodec<List<String>> STRING_LIST = YamlCodec.listOf(YamlCodec.NON_BLANK_STRING);
    private static final YamlCodec<LayoutMode> LAYOUT_CODEC = OneBlockFxCodec.lowerEnum(LayoutMode.class);
    private static final YamlCodec<CenterSpacing> SPACING_CODEC = OneBlockFxCodec.lowerEnum(CenterSpacing.class);
    private static final YamlCodec<MenuKind> MENU_KIND_CODEC = OneBlockFxCodec.lowerEnum(MenuKind.class);
    private static final YamlCodec<LootKind> LOOT_KIND_CODEC = OneBlockFxCodec.lowerEnum(LootKind.class);
    private static final YamlCodec<IntRange> CONTAINER_ROLLS = OneBlockRanges.intRange(0, 54);
    private static final YamlCodec<IntRange> LOOT_AMOUNT = OneBlockRanges.intRange(1, 64);
    private static final YamlCodec<IntRange> LOOT_EXP = OneBlockRanges.intRange(1, 100_000);
    private static final IntRange DEFAULT_CONTAINER_EXP = IntRange.fixed(12);
    private static final IntRange DEFAULT_CONTAINER_ROLLS = IntRange.fixed(4);

    private OneBlockContainerCodec() {}

    static @Nullable ContainerStageEntry decodeContainerEntry(
            YamlNode.Mapping map, YamlFieldReader r, double weight, CommonHooks hooks,
            ConfigDiagnostics diag, Predicate<Material> validator
    ) {
        OneBlockFxCodec.rejectUnknownKeys(map, CONTAINER_KEYS, diag);
        Material block = decodeContainerBlock(map, r, diag, validator);
        if (block == null) return null;
        MenuKind kind = resolveMenuKind(r, block);
        String title = r.opt("title", YamlCodec.NON_BLANK_STRING, OneBlockConfig.DEFAULT_CONTAINER_TITLE);
        LayoutMode layout = r.opt("layout", LAYOUT_CODEC, LayoutMode.RANDOM);
        if (layout != LayoutMode.CENTERED && r.has("spacing")) diag.error(map.span(), map.path(), "spacing 仅适用于 centered");
        if (layout == LayoutMode.PATTERN && (r.has("fixed") || r.has("rolls"))) {
            diag.error(map.span(), map.path(), "pattern 与 fixed、rolls 互斥");
        }
        CenterSpacing spacing = r.opt("spacing", SPACING_CODEC, CenterSpacing.SPREAD);
        List<FixedItem> fixed = r.opt("fixed", FIXED_LIST, List.of());
        List<LootEntry> loot = decodeLootList(map.entries().get("loot"), false, diag);
        IntRange rolls = r.opt("rolls", CONTAINER_ROLLS, loot.isEmpty() ? IntRange.ZERO : DEFAULT_CONTAINER_ROLLS);
        boolean uniqueLoot = r.opt("unique-loot", YamlCodec.BOOL, false);
        IntRange bonusExp = r.opt("bonus-exp", OneBlockEntryCodec.EXP_RANGE, DEFAULT_CONTAINER_EXP);
        boolean dropBlock = r.opt("drop-block", YamlCodec.BOOL, false);
        Fx fx = OneBlockFxCodec.parseFx(map, diag, 24.0D, 12, 0.4F, 0.05F, 0.9F, 1.0F);
        PatternSpec pattern = decodeOptionalPattern(map, r, layout, kind, loot, diag);
        if (layout == LayoutMode.PATTERN && pattern == null) return null;
        if (!validateContainerSlots(map, kind, fixed, rolls, diag)) return null;
        double[] cum = cumulativeLoot(loot);
        double total = cum.length == 0 ? 0.0D : cum[cum.length - 1];
        ContainerSpec spec = new ContainerSpec(block, kind, title, MiniMessage.miniMessage().deserialize(title),
                layout, spacing, pattern, fixed, loot, cum, total, hasConditionalLoot(loot), rolls, uniqueLoot,
                bonusExp, dropBlock, hooks.onOpen(), fx.particle(), fx.sound());
        return new ContainerStageEntry(weight, spec, hooks.tags(), hooks.condition(),
                hooks.onAppear(), hooks.onBreak(), hooks.debug());
    }

    static List<LootEntry> decodeLootList(@Nullable YamlNode node, boolean allowExp, ConfigDiagnostics diag) {
        if (node == null) return List.of();
        if (!(node instanceof YamlNode.Seq seq)) {
            diag.error(node.span(), node.path(), "'loot' must be a list of explicit { kind } mappings");
            return List.of();
        }
        List<LootEntry> out = new ArrayList<>(seq.size());
        for (YamlNode el : seq.elements()) {
            LootEntry entry = decodeSingleLoot(el, allowExp, diag);
            if (entry != null) out.add(entry);
        }
        return out;
    }

    private static @Nullable LootEntry decodeSingleLoot(YamlNode node, boolean allowExp, ConfigDiagnostics diag) {
        if (!(node instanceof YamlNode.Mapping m)) {
            diag.error(node.span(), node.path(), "Loot entry must be a mapping with 'kind'");
            return null;
        }
        YamlFieldReader r = m.reader(diag);
        LootKind kind = r.req("kind", LOOT_KIND_CODEC);
        if (kind == null) return null;
        boolean enabled = r.opt("enabled", YamlCodec.BOOL, true);
        boolean debug = r.opt("debug", YamlCodec.BOOL, false);
        double weight = r.opt("weight", YamlCodec.doubleRange(0.0001D, 1_000_000.0D), 1.0D);
        ConditionExpr cond = r.optNullable("when", OneBlockEntryCodec.ACTIONS.conditionCodec());
        LootEntry entry = switch (kind) {
            case ITEM -> decodeItemLoot(m, r, weight, cond, debug, diag);
            case EMPTY -> {
                OneBlockFxCodec.rejectUnknownKeys(m, LOOT_EMPTY_KEYS, diag);
                yield new LootEntry(LootKind.EMPTY, weight, null, null, null, cond, debug);
            }
            case EXP -> decodeExpLoot(m, r, weight, cond, debug, allowExp, diag);
        };
        return enabled ? entry : null;
    }

    private static @Nullable LootEntry decodeItemLoot(
            YamlNode.Mapping m, YamlFieldReader r, double weight,
            @Nullable ConditionExpr cond, boolean debug, ConfigDiagnostics diag
    ) {
        OneBlockFxCodec.rejectUnknownKeys(m, LOOT_ITEM_KEYS, diag);
        ItemSpec item = r.req("item", YamlItemParser.codec());
        IntRange amount = r.optNullable("amount", LOOT_AMOUNT);
        return item == null ? null : new LootEntry(LootKind.ITEM, weight, item, amount, null, cond, debug);
    }

    private static @Nullable LootEntry decodeExpLoot(
            YamlNode.Mapping m, YamlFieldReader r, double weight,
            @Nullable ConditionExpr cond, boolean debug, boolean allowExp, ConfigDiagnostics diag
    ) {
        OneBlockFxCodec.rejectUnknownKeys(m, LOOT_EXP_KEYS, diag);
        if (!allowExp) {
            diag.error(m.span(), m.path(), "'exp' loot entry is only allowed in event loot; use 'bonus-exp' on containers");
            return null;
        }
        IntRange exp = r.req("value", LOOT_EXP);
        return exp == null ? null : new LootEntry(LootKind.EXP, weight, null, null, exp, cond, debug);
    }

    static List<ItemSpec> decodeSimpleFixedList(@Nullable YamlNode node, ConfigDiagnostics diag) {
        if (node == null) return List.of();
        if (!(node instanceof YamlNode.Seq seq)) {
            diag.error(node.span(), node.path(), "'fixed' must be a list of { item } mappings");
            return List.of();
        }
        List<ItemSpec> out = new ArrayList<>(seq.size());
        for (YamlNode el : seq.elements()) {
            if (!(el instanceof YamlNode.Mapping m)) {
                diag.error(el.span(), el.path(), "Fixed entry must be a mapping with 'item'");
                continue;
            }
            OneBlockFxCodec.rejectUnknownKeys(m, SIMPLE_FIXED_KEYS, diag);
            ItemSpec item = m.reader(diag).req("item", YamlItemParser.codec());
            if (item != null) out.add(item);
        }
        return out;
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

    static boolean hasConditionalLoot(List<LootEntry> loot) {
        for (LootEntry e : loot) if (e.condition() != null) return true;
        return false;
    }

    private static @Nullable FixedItem decodeFixedItem(YamlNode node, ConfigDiagnostics diag) {
        if (!(node instanceof YamlNode.Mapping m)) {
            diag.error(node.span(), node.path(), "Fixed item must be a mapping with 'item'");
            return null;
        }
        OneBlockFxCodec.rejectUnknownKeys(m, FIXED_KEYS, diag);
        YamlFieldReader r = m.reader(diag);
        Integer slot = r.optNullable("slot", YamlCodec.intRange(0, 53));
        ItemSpec item = r.req("item", YamlItemParser.codec());
        return item == null ? null : new FixedItem(slot != null ? slot : -1, item);
    }

    private static @Nullable Material decodeContainerBlock(
            YamlNode.Mapping map, YamlFieldReader r, ConfigDiagnostics diag, Predicate<Material> validator
    ) {
        String blockName = r.opt("block", YamlCodec.NON_BLANK_STRING, "BARREL");
        Material block = Materials.match(blockName);
        if (block == null || !validator.test(block)) {
            diag.error(map.span(), map.path(), "Container block must be a full-cube solid block: " + blockName);
            return null;
        }
        return block;
    }

    private static MenuKind resolveMenuKind(YamlFieldReader r, Material block) {
        MenuKind explicit = r.optNullable("menu-kind", MENU_KIND_CODEC);
        MenuKind kind = explicit != null ? explicit : VirtualBlockTypes.containerMenuKind(block);
        return kind != null ? kind : MenuKind.CHEST_3;
    }

    private static @Nullable PatternSpec decodeOptionalPattern(
            YamlNode.Mapping map, YamlFieldReader r, LayoutMode layout, MenuKind kind,
            List<LootEntry> loot, ConfigDiagnostics diag
    ) {
        if (layout == LayoutMode.PATTERN) return decodePattern(map, r, kind, loot, diag);
        if (map.entries().containsKey("pattern") || map.entries().containsKey("symbols")) {
            diag.error(map.span(), map.path(), "'pattern' and 'symbols' are only allowed when layout is 'pattern'");
        }
        return null;
    }

    private static boolean validateContainerSlots(
            YamlNode.Mapping map, MenuKind kind, List<FixedItem> fixed, IntRange rolls, ConfigDiagnostics diag
    ) {
        if (rolls.max() > kind.size()) {
            diag.error(map.span(), map.path(), "Container rolls (" + rolls.max() + ") exceed "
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
            diag.error(map.span(), map.path(), "pattern layout requires 'pattern' rows and 'symbols' mapping");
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
            PatternBinding binding = decodeSingleSymbol(sym, e.getValue(), loot, diag);
            if (binding == null) return null;
            out.put(sym, binding);
        }
        return out;
    }

    private static @Nullable PatternBinding decodeSingleSymbol(
            char sym, YamlNode node, List<LootEntry> loot, ConfigDiagnostics diag
    ) {
        if (!(node instanceof YamlNode.Mapping sm)) {
            diag.error(node.span(), node.path(), "Pattern symbol '" + sym + "' must be a mapping");
            return null;
        }
        YamlFieldReader sr = sm.reader(diag);
        String symKind = sr.req("kind", YamlCodec.NON_BLANK_STRING);
        if ("loot".equals(symKind)) {
            OneBlockFxCodec.rejectUnknownKeys(sm, SYMBOL_LOOT_KEYS, diag);
            if (loot.isEmpty()) {
                diag.error(sm.span(), sm.path(), "Pattern symbol '" + sym + "' uses kind: loot without 'loot' entries");
                return null;
            }
            return LootBinding.INSTANCE;
        }
        if ("item".equals(symKind)) {
            OneBlockFxCodec.rejectUnknownKeys(sm, SYMBOL_ITEM_KEYS, diag);
            ItemSpec item = sr.req("item", YamlItemParser.codec());
            return item == null ? null : new FixedBinding(item);
        }
        if (symKind != null) {
            diag.error(sm.span(), sm.path() + ".kind", "Pattern symbol 'kind' must be 'item' or 'loot': " + symKind);
        }
        return null;
    }
}
