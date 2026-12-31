package com.aether.sky.addon.oneblock;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlFieldReader;
import com.aether.core.config.YamlNode;
import com.aether.engine.item.ItemSpec;
import com.aether.sky.addon.oneblock.OneBlockConfig.BlockEntry;
import com.aether.sky.addon.oneblock.OneBlockConfig.LootEntry;
import com.aether.sky.addon.oneblock.OneBlockEntryCodec.CommonHooks;
import com.aether.sky.addon.oneblock.OneBlockFxCodec.Fx;
import com.aether.sky.addon.oneblock.OneBlockRanges.IntRange;
import com.aether.sky.addon.oneblock.OneBlockStageModel.EventStageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.MobPackEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.MobPool;
import com.aether.sky.addon.oneblock.OneBlockStageModel.MobStageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.PotionBuff;
import net.kyori.adventure.key.Key;
import org.bukkit.Material;
import org.bukkit.entity.EntityType;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/** YAML decoder for {@link MobStageEntry}, {@link EventStageEntry}, and potion buffs. */
final class OneBlockEncounterCodec {

    private static final Set<String> MOB_KEYS = Set.of(
            "kind", "enabled", "debug", "weight", "tags", "when", "hooks", "particle", "sound",
            "display", "mobs", "mob-pool", "bonus-exp"
    );
    private static final Set<String> EVENT_KEYS = Set.of(
            "kind", "enabled", "debug", "weight", "tags", "when", "hooks", "particle", "sound",
            "display", "fixed", "loot", "rolls", "unique-loot", "mobs", "mob-pool", "potions", "bonus-exp"
    );
    private static final Set<String> MOB_PACK_KEYS = Set.of("entity", "count");
    private static final Set<String> MOB_POOL_KEYS = Set.of("entity", "weight");
    private static final Set<String> POTION_KEYS = Set.of(
            "type", "duration-ticks", "amplifier", "ambient", "particles", "icon"
    );
    private static final YamlCodec<IntRange> MOB_COUNT = OneBlockRanges.intRange(1, 32);
    private static final YamlCodec<IntRange> EVENT_ROLLS = OneBlockRanges.intRange(0, 32);

    private OneBlockEncounterCodec() {}

    static @Nullable MobStageEntry decodeMobEntry(
            YamlNode.Mapping map, YamlFieldReader r, double weight, CommonHooks hooks,
            ConfigDiagnostics diag, Predicate<Material> validator
    ) {
        OneBlockFxCodec.rejectUnknownKeys(map, MOB_KEYS, diag);
        BlockEntry display = decodeOptionalDisplay(r, map, diag, validator);
        if (r.has("display") && display == null) return null;
        List<MobPackEntry> pack = decodeMobPack(map.entries().get("mobs"), diag);
        MobPool pool = decodeMobPool(map.entries().get("mob-pool"), diag);
        if (pack.isEmpty() && !pool.enabled()) {
            diag.error(map.span(), map.path(), "mob entry requires 'mobs' squad list or 'mob-pool' weighted list");
            return null;
        }
        IntRange bonusExp = r.opt("bonus-exp", OneBlockEntryCodec.EXP_RANGE, IntRange.ZERO);
        Fx fx = OneBlockFxCodec.parseFx(map, diag, 24.0D, 12, 0.4F, 0.05F, 0.9F, 1.0F);
        return new MobStageEntry(weight, display, pack, pool, bonusExp, fx.particle(), fx.sound(),
                hooks.tags(), hooks.condition(), hooks.onAppear(), hooks.onBreak(), hooks.debug());
    }

    static @Nullable EventStageEntry decodeEventEntry(
            YamlNode.Mapping map, YamlFieldReader r, double weight, CommonHooks hooks,
            ConfigDiagnostics diag, Predicate<Material> validator
    ) {
        OneBlockFxCodec.rejectUnknownKeys(map, EVENT_KEYS, diag);
        BlockEntry display = decodeOptionalDisplay(r, map, diag, validator);
        if (r.has("display") && display == null) return null;
        List<ItemSpec> fixedDrops = OneBlockContainerCodec.decodeSimpleFixedList(map.entries().get("fixed"), diag);
        List<LootEntry> loot = OneBlockContainerCodec.decodeLootList(map.entries().get("loot"), true, diag);
        IntRange rolls = r.opt("rolls", EVENT_ROLLS, loot.isEmpty() ? IntRange.ZERO : IntRange.ONE);
        boolean uniqueLoot = r.opt("unique-loot", YamlCodec.BOOL, false);
        List<MobPackEntry> mobs = decodeMobPack(map.entries().get("mobs"), diag);
        MobPool mobPool = decodeMobPool(map.entries().get("mob-pool"), diag);
        List<PotionBuff> potions = decodePotions(map.entries().get("potions"), diag);
        IntRange bonusExp = r.opt("bonus-exp", OneBlockEntryCodec.EXP_RANGE, IntRange.ZERO);
        Fx fx = OneBlockFxCodec.parseFx(map, diag, 24.0D, 12, 0.4F, 0.05F, 0.9F, 1.0F);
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
        OneBlockFxCodec.rejectUnknownKeys(m, MOB_PACK_KEYS, diag);
        YamlFieldReader mr = m.reader(diag);
        String raw = mr.req("entity", YamlCodec.NON_BLANK_STRING);
        IntRange count = mr.opt("count", MOB_COUNT, IntRange.ONE);
        if (raw == null) return;
        EntityType t = OneBlockFxCodec.parseSpawnableEntity(raw, item, diag);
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
            OneBlockFxCodec.rejectUnknownKeys(m, MOB_POOL_KEYS, diag);
            YamlFieldReader mr = m.reader(diag);
            String raw = mr.req("entity", YamlCodec.NON_BLANK_STRING);
            double weight = mr.opt("weight", YamlCodec.doubleRange(0.0001D, 1_000_000.0D), 1.0D);
            if (raw == null) continue;
            EntityType type = OneBlockFxCodec.parseSpawnableEntity(raw, item, diag);
            if (type == null) continue;
            types.add(type);
            total += weight;
            cum[types.size() - 1] = total;
        }
        return types.isEmpty() ? MobPool.EMPTY : new MobPool(types, Arrays.copyOf(cum, types.size()), total);
    }

    private static List<PotionBuff> decodePotions(@Nullable YamlNode node, ConfigDiagnostics diag) {
        if (node == null) return List.of();
        if (!(node instanceof YamlNode.Seq seq)) {
            diag.error(node.span(), node.path(), "Event 'potions' must be a list");
            return List.of();
        }
        List<PotionBuff> out = new ArrayList<>(seq.size());
        for (YamlNode item : seq.elements()) {
            PotionBuff buff = decodeSinglePotion(item, diag);
            if (buff != null) out.add(buff);
        }
        return out;
    }

    // Paper 26.3 MobEffects constants, used only when no runtime registry exists.
    private static final Set<String> EFFECTS = Set.of(
            "speed", "slowness", "haste", "mining_fatigue", "strength", "instant_health", "instant_damage", "jump_boost",
            "nausea", "regeneration", "resistance", "fire_resistance", "water_breathing", "invisibility", "blindness",
            "night_vision", "hunger", "weakness", "poison", "wither", "health_boost", "absorption", "saturation", "glowing",
            "levitation", "luck", "unluck", "slow_falling", "conduit_power", "dolphins_grace", "bad_omen", "hero_of_the_village",
            "darkness", "trial_omen", "raid_omen", "wind_charged", "weaving", "oozing", "infested", "breath_of_the_nautilus");

    private static boolean knownEffect(Key key) {
        if (org.bukkit.Bukkit.getServer() == null) return key.namespace().equals("minecraft") && EFFECTS.contains(key.value());
        return io.papermc.paper.registry.RegistryAccess.registryAccess()
                .getRegistry(io.papermc.paper.registry.RegistryKey.MOB_EFFECT).get(key) != null;
    }

    private static @Nullable PotionBuff decodeSinglePotion(YamlNode item, ConfigDiagnostics diag) {
        if (!(item instanceof YamlNode.Mapping m)) {
            diag.error(item.span(), item.path(), "Potion entry must be a mapping");
            return null;
        }
        OneBlockFxCodec.rejectUnknownKeys(m, POTION_KEYS, diag);
        YamlFieldReader er = m.reader(diag);
        String rawType = er.req("type", YamlCodec.NON_BLANK_STRING);
        int duration = er.opt("duration-ticks", YamlCodec.intRange(1, 72_000), 200);
        int amp = er.opt("amplifier", YamlCodec.intRange(0, 10), 0);
        boolean ambient = er.opt("ambient", YamlCodec.BOOL, true);
        boolean particles = er.opt("particles", YamlCodec.BOOL, true);
        boolean icon = er.opt("icon", YamlCodec.BOOL, true);
        if (rawType == null) return null;
        String normalized = rawType.strip().toLowerCase(Locale.ROOT);
        if (!normalized.contains(":")) normalized = "minecraft:" + normalized;
        if (!Key.parseable(normalized) || !knownEffect(Key.key(normalized))) {
            diag.error(item.span(), item.path(), "Invalid potion effect key: " + rawType);
            return null;
        }
        return new PotionBuff(Key.key(normalized), duration, amp, ambient, particles, icon);
    }
}
