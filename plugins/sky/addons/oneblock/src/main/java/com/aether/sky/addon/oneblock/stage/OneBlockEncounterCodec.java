package com.aether.sky.addon.oneblock.stage;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlFieldReader;
import com.aether.core.config.YamlNode;
import com.aether.core.math.IntRange;
import com.aether.engine.fx.PotionSpec;
import com.aether.engine.fx.YamlFxCodec.Fx;
import com.aether.engine.fx.YamlFxCodec;
import com.aether.engine.item.ItemSpec;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.BlockEntry;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.LootEntry;
import com.aether.sky.addon.oneblock.stage.OneBlockEntryCodec.CommonHooks;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.EventStageEntry;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.MobPackEntry;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.MobPool;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.MobStageEntry;
import org.bukkit.Material;
import org.bukkit.entity.EntityType;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/** YAML decoder for {@link MobStageEntry}, {@link EventStageEntry}, and potion buffs. */
final class OneBlockEncounterCodec {

    private static final YamlCodec<List<PotionSpec>> POTIONS = YamlCodec.listOf(PotionSpec.CODEC);
    private static final YamlCodec<IntRange> MOB_COUNT = IntRange.codec(1, 32);
    private static final YamlCodec<IntRange> EVENT_ROLLS = IntRange.codec(0, 32);

    private OneBlockEncounterCodec() {}

    static @Nullable MobStageEntry decodeMobEntry(
            YamlNode.Mapping map, YamlFieldReader r, double weight, CommonHooks hooks,
            ConfigDiagnostics diag, Predicate<Material> validator
    ) {
        BlockEntry display = decodeOptionalDisplay(r, map, diag, validator);
        if (r.has("display") && display == null) return null;
        List<MobPackEntry> pack = decodeMobPack(r.node("mobs"), diag);
        MobPool pool = decodeMobPool(r.node("mob-pool"), diag);
        if (pack.isEmpty() && !pool.enabled()) {
            diag.error(map.span(), map.path(), "mob entry requires 'mobs' squad list or 'mob-pool' weighted list");
            return null;
        }
        IntRange bonusExp = r.opt("bonus-exp", OneBlockEntryCodec.EXP_RANGE, IntRange.ZERO);
        Fx fx = OneBlockConfig.FX.read(r);
        return new MobStageEntry(weight, display, pack, pool, bonusExp, fx.particle(), fx.sound(),
                hooks.tags(), hooks.condition(), hooks.onAppear(), hooks.onBreak(), hooks.debug());
    }

    static @Nullable EventStageEntry decodeEventEntry(
            YamlNode.Mapping map, YamlFieldReader r, double weight, CommonHooks hooks,
            ConfigDiagnostics diag, Predicate<Material> validator
    ) {
        BlockEntry display = decodeOptionalDisplay(r, map, diag, validator);
        if (r.has("display") && display == null) return null;
        List<ItemSpec> fixedDrops = OneBlockContainerCodec.decodeSimpleFixedList(r.node("fixed"), diag);
        List<LootEntry> loot = OneBlockContainerCodec.decodeLootList(r.node("loot"), true, diag);
        IntRange rolls = r.opt("rolls", EVENT_ROLLS, loot.isEmpty() ? IntRange.ZERO : IntRange.ONE);
        boolean uniqueLoot = r.opt("unique-loot", YamlCodec.BOOL, false);
        List<MobPackEntry> mobs = decodeMobPack(r.node("mobs"), diag);
        MobPool mobPool = decodeMobPool(r.node("mob-pool"), diag);
        List<PotionSpec> potions = r.opt("potions", POTIONS, List.of());
        IntRange bonusExp = r.opt("bonus-exp", OneBlockEntryCodec.EXP_RANGE, IntRange.ZERO);
        Fx fx = OneBlockConfig.FX.read(r);
        double[] cum = OneBlockContainerCodec.cumulativeLoot(loot);
        double total = cum.length == 0 ? 0.0D : cum[cum.length - 1];
        return new EventStageEntry(weight, display, fixedDrops, loot, cum, total,
                OneBlockContainerCodec.hasConditionalLoot(loot), rolls, uniqueLoot,
                mobs, mobPool, potions, bonusExp, fx.particle(), fx.sound(),
                hooks.tags(), hooks.condition(), hooks.onAppear(), hooks.onBreak(), hooks.debug());
    }

    private static @Nullable BlockEntry decodeOptionalDisplay(
            YamlFieldReader r, YamlNode.Mapping map, ConfigDiagnostics diag, Predicate<Material> validator
    ) {
        String raw = r.optNullable("display", YamlCodec.NON_BLANK_STRING);
        if (raw == null) return null;
        BlockEntry entry = OneBlockConfig.parseBlockEntry(raw, Map.of(), validator);
        if (entry == null) {
            diag.error(map.span(), map.path() + ".display", "Display block must be a full-cube solid or custom block: " + raw);
        }
        return entry;
    }

    private static List<MobPackEntry> decodeMobPack(@Nullable YamlNode node, ConfigDiagnostics diag) {
        if (node == null) return List.of();
        if (!(node instanceof YamlNode.Seq seq)) {
            diag.error(node.span(), node.path(), "'mobs' must be a list of { entity, count? } mappings");
            return List.of();
        }
        List<MobPackEntry> out = new ArrayList<>(seq.size());
        for (YamlNode item : seq.elements()) {
            decodeSingleMobPackItem(item, out, diag);
        }
        return out;
    }

    private static void decodeSingleMobPackItem(YamlNode item, List<MobPackEntry> out, ConfigDiagnostics diag) {
        if (!(item instanceof YamlNode.Mapping m)) {
            diag.error(item.span(), item.path(), "Mob entry must be a mapping with 'entity'");
            return;
        }

        YamlFieldReader mr = m.reader(diag);
        EntityType t = mr.req("entity", YamlFxCodec.SPAWNABLE_ENTITY);
        IntRange count = mr.opt("count", MOB_COUNT, IntRange.ONE);
        mr.rejectUnknownKeys();
        if (t != null) out.add(new MobPackEntry(t, count));
    }

    private static MobPool decodeMobPool(@Nullable YamlNode node, ConfigDiagnostics diag) {
        if (node == null) return MobPool.EMPTY;
        if (!(node instanceof YamlNode.Seq seq)) {
            diag.error(node.span(), node.path(), "'mob-pool' must be a list of { entity, weight? } mappings");
            return MobPool.EMPTY;
        }
        List<EntityType> types = new ArrayList<>(seq.size());
        double[] cum = new double[seq.size()];
        double total = 0.0D;
        for (YamlNode item : seq.elements()) {
            if (!(item instanceof YamlNode.Mapping m)) {
                diag.error(item.span(), item.path(), "Mob pool entry must be a mapping with 'entity'");
                continue;
            }

            YamlFieldReader mr = m.reader(diag);
            EntityType type = mr.req("entity", YamlFxCodec.SPAWNABLE_ENTITY);
            double weight = mr.opt("weight", YamlCodec.doubleRange(0.0001D, 1_000_000.0D), 1.0D);
            mr.rejectUnknownKeys();
            if (type == null) continue;
            types.add(type);
            total += weight;
            cum[types.size() - 1] = total;
        }
        return types.isEmpty() ? MobPool.EMPTY : new MobPool(types, Arrays.copyOf(cum, types.size()), total);
    }
}
