package com.aether.sky.addon.oneblock;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlFieldReader;
import com.aether.core.config.YamlNode;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.item.YamlItemParser;
import com.aether.engine.particle.ParticleFx;
import com.aether.sky.addon.oneblock.OneBlockConfig.BlockEntry;
import com.aether.sky.addon.oneblock.OneBlockConfig.LootEntry;
import com.aether.sky.addon.oneblock.OneBlockEntryCodec.CommonHooks;
import com.aether.sky.addon.oneblock.OneBlockEntryCodec.WeightedToken;
import com.aether.sky.addon.oneblock.OneBlockStageModel.EventStageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.MobPackEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.MobPool;
import com.aether.sky.addon.oneblock.OneBlockStageModel.MobStageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.ParticleBurstSpec;
import com.aether.sky.addon.oneblock.OneBlockStageModel.PotionBuff;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.entity.EntityType;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;

/** YAML decoder for {@link MobStageEntry}, {@link EventStageEntry}, potion buffs, and burst FX. */
final class OneBlockEncounterCodec {

    record FxPair(@Nullable ParticleBurstSpec particle, @Nullable Sound sound) {}

    private static final YamlCodec<List<ItemSpec>> ITEM_LIST = YamlCodec.listOf(YamlItemParser.codec());

    private OneBlockEncounterCodec() {}

    static @Nullable MobStageEntry decodeMobEntry(
            YamlNode.Mapping map, YamlFieldReader r, double weight, CommonHooks hooks,
            ConfigDiagnostics diag, Predicate<Material> validator
    ) {
        BlockEntry display = decodeOptionalDisplay(r, map, diag, validator);
        if (r.has("display") && display == null) return null;
        List<MobPackEntry> pack = decodeMobPack(map.entries().get("pack"), diag);
        MobPool pool = decodeMobPool(map.entries().get("types"), map, diag);
        if (pack.isEmpty() && !pool.enabled()) {
            diag.error(map.span(), map.path(), "MOB entry requires 'types' weighted list or 'pack' squad list");
            return null;
        }
        int bonusExp = r.opt("bonus-exp", YamlCodec.intRange(0, 10_000), 0);
        FxPair fx = decodeFx(r, map, diag);
        return new MobStageEntry(weight, display, pack, pool, bonusExp, fx.particle(), fx.sound(),
                hooks.condition(), hooks.onAppear(), hooks.onBreak());
    }

    static @Nullable EventStageEntry decodeEventEntry(
            YamlNode.Mapping map, YamlFieldReader r, double weight, CommonHooks hooks,
            ConfigDiagnostics diag, Predicate<Material> validator
    ) {
        BlockEntry display = decodeOptionalDisplay(r, map, diag, validator);
        if (r.has("display") && display == null) return null;
        List<ItemSpec> fixedDrops = r.opt("drops", ITEM_LIST, List.of());
        List<LootEntry> loot = r.opt("loot", OneBlockContainerCodec.LOOT_LIST, List.of());
        int rolls = r.opt("rolls", YamlCodec.intRange(0, 32), loot.isEmpty() ? 0 : 1);
        boolean uniqueLoot = r.opt("unique-loot", YamlCodec.BOOL, false);
        List<MobPackEntry> mobs = decodeMobPack(map.entries().get("mobs"), diag);
        MobPool mobPool = decodeMobPool(map.entries().get("mob-types"), map, diag);
        List<PotionBuff> effects = decodeEffects(map.entries().get("effects"), diag);
        int bonusExp = r.opt("bonus-exp", YamlCodec.intRange(0, 10_000), 0);
        FxPair fx = decodeFx(r, map, diag);
        double[] cum = OneBlockContainerCodec.cumulativeLoot(loot);
        double total = cum.length == 0 ? 0.0D : cum[cum.length - 1];
        return new EventStageEntry(weight, display, fixedDrops, loot, cum, total, rolls, uniqueLoot,
                mobs, mobPool, effects, bonusExp, fx.particle(), fx.sound(),
                hooks.condition(), hooks.onAppear(), hooks.onBreak());
    }

    static FxPair decodeFx(YamlFieldReader r, YamlNode.Mapping map, ConfigDiagnostics diag) {
        String rawParticle = r.optNullable("particle", YamlCodec.NON_BLANK_STRING);
        int count = r.opt("particle-count", YamlCodec.intRange(1, 64), 12);
        ParticleBurstSpec burst = rawParticle != null ? parseParticle(rawParticle, count, map, diag) : null;
        String rawSound = r.optNullable("sound", YamlCodec.NON_BLANK_STRING);
        Sound sound = rawSound != null ? parseSound(rawSound, map, diag) : null;
        return new FxPair(burst, sound);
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
            diag.error(node.span(), node.path(), "Mob pack must be a list");
            return List.of();
        }
        List<MobPackEntry> out = new ArrayList<>(seq.size());
        for (YamlNode item : seq.elements()) {
            decodeSingleMobPackItem(item, out, diag);
        }
        return out;
    }

    private static void decodeSingleMobPackItem(YamlNode item, List<MobPackEntry> out, ConfigDiagnostics diag) {
        if (item instanceof YamlNode.Scalar s) {
            EntityType t = parseEntityType(s.asString());
            if (t != null && t.isSpawnable()) out.add(new MobPackEntry(t, 1));
            else diag.error(item.span(), item.path(), "Invalid spawnable entity type: " + s.asString());
        } else if (item instanceof YamlNode.Mapping m) {
            YamlFieldReader mr = m.reader(diag);
            String raw = mr.req("type", YamlCodec.NON_BLANK_STRING);
            int count = mr.opt("count", YamlCodec.intRange(1, 32), 1);
            EntityType t = raw != null ? parseEntityType(raw) : null;
            if (t != null && t.isSpawnable()) out.add(new MobPackEntry(t, count));
            else if (raw != null) diag.error(item.span(), item.path(), "Invalid spawnable entity type: " + raw);
        }
    }

    private static MobPool decodeMobPool(@Nullable YamlNode node, YamlNode.Mapping owner, ConfigDiagnostics diag) {
        if (node == null) return MobPool.EMPTY;
        if (!(node instanceof YamlNode.Seq seq)) {
            diag.error(node.span(), node.path(), "Mob types must be a list");
            return MobPool.EMPTY;
        }
        List<EntityType> types = new ArrayList<>(seq.size());
        double[] cum = new double[seq.size()];
        double total = 0.0D;
        for (YamlNode item : seq.elements()) {
            WeightedToken tok = OneBlockEntryCodec.decodeWeightedToken(item, diag);
            if (tok == null) continue;
            EntityType type = parseEntityType(tok.id());
            if (type == null || !type.isSpawnable()) {
                diag.warn(owner.span(), item.path(), "Skipping invalid spawnable entity type: " + tok.id());
                continue;
            }
            types.add(type);
            total += tok.weight();
            cum[types.size() - 1] = total;
        }
        return types.isEmpty() ? MobPool.EMPTY : new MobPool(types, Arrays.copyOf(cum, types.size()), total);
    }

    private static List<PotionBuff> decodeEffects(@Nullable YamlNode node, ConfigDiagnostics diag) {
        if (node == null) return List.of();
        if (!(node instanceof YamlNode.Seq seq)) {
            diag.error(node.span(), node.path(), "Event 'effects' must be a list");
            return List.of();
        }
        List<PotionBuff> out = new ArrayList<>(seq.size());
        for (YamlNode item : seq.elements()) {
            PotionBuff buff = decodeSingleEffect(item, diag);
            if (buff != null) out.add(buff);
        }
        return out;
    }

    private static @Nullable PotionBuff decodeSingleEffect(YamlNode item, ConfigDiagnostics diag) {
        if (!(item instanceof YamlNode.Mapping m)) {
            diag.error(item.span(), item.path(), "Potion effect entry must be a mapping");
            return null;
        }
        YamlFieldReader er = m.reader(diag);
        String rawType = er.req("type", YamlCodec.NON_BLANK_STRING);
        int duration = er.opt("duration", YamlCodec.intRange(1, 72_000), 200);
        int amp = er.opt("amplifier", YamlCodec.intRange(0, 10), 0);
        boolean ambient = er.opt("ambient", YamlCodec.BOOL, true);
        boolean particles = er.opt("particles", YamlCodec.BOOL, true);
        if (rawType == null) return null;
        String normalized = rawType.strip().toLowerCase(Locale.ROOT);
        if (!normalized.contains(":")) normalized = "minecraft:" + normalized;
        if (!Key.parseable(normalized)) {
            diag.error(item.span(), item.path(), "Invalid potion effect key: " + rawType);
            return null;
        }
        return new PotionBuff(Key.key(normalized), duration, amp, ambient, particles);
    }

    private static @Nullable ParticleBurstSpec parseParticle(
            String token, int count, YamlNode.Mapping map, ConfigDiagnostics diag
    ) {
        String clean = token.strip().toUpperCase(Locale.ROOT);
        if (clean.startsWith("MINECRAFT:")) clean = clean.substring("MINECRAFT:".length());
        try {
            Particle p = Particle.valueOf(clean);
            if (p.getDataType() != Void.class) {
                diag.error(map.span(), map.path() + ".particle", "Particle requires no extra data: " + token);
                return null;
            }
            return new ParticleBurstSpec(new ParticleFx.ParticleSpec(p, null, 24.0D),
                    new ParticleFx.BurstStyle(count, 0.4F, 0.4F, 0.4F, 0.05F));
        } catch (IllegalArgumentException ignored) {
            diag.error(map.span(), map.path() + ".particle", "Unknown particle: " + token);
            return null;
        }
    }

    private static @Nullable Sound parseSound(String token, YamlNode.Mapping map, ConfigDiagnostics diag) {
        String clean = token.strip().toLowerCase(Locale.ROOT);
        if (!clean.contains(":")) clean = "minecraft:" + clean;
        if (!Key.parseable(clean)) {
            diag.error(map.span(), map.path() + ".sound", "Invalid Adventure sound key: " + token);
            return null;
        }
        return Sound.sound(Key.key(clean), Sound.Source.BLOCK, 0.9F, 1.0F);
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
