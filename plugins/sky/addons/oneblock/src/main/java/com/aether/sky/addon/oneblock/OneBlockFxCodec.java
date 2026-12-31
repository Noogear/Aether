package com.aether.sky.addon.oneblock;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlFieldReader;
import com.aether.core.config.YamlNode;
import com.aether.core.config.YamlSection;
import com.aether.engine.item.Materials;
import com.aether.engine.particle.ParticleFx;
import com.aether.sky.addon.oneblock.OneBlockRanges.FloatRange;
import com.aether.sky.addon.oneblock.OneBlockRanges.SoundSpec;
import com.aether.sky.addon.oneblock.OneBlockStageModel.ParticleBurstSpec;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.EntityType;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.Locale;
import java.util.Set;

import static com.aether.sky.addon.oneblock.OneBlockContent.*;

/** Shared parser for unified particle/sound objects (with particle data and sound ranges) across pack, phases, and spread. */
final class OneBlockFxCodec {
    record Fx(@Nullable ParticleBurstSpec particle, @Nullable SoundSpec sound) {
        static final Fx EMPTY = new Fx(null, null);
    }

    private record ParsedParticleData(@Nullable Object liveData, @Nullable Material deferredMaterial) {}

    private static final Set<String> PARTICLE_KEYS = Set.of("type", "count", "offset", "speed", "data");
    private static final Set<String> OFFSET_KEYS = Set.of("x", "y", "z");
    private static final Set<String> SOUND_KEYS = Set.of("type", "source", "volume", "pitch");
    private static final Set<String> DUST_KEYS = Set.of("color", "size");
    private static final Set<String> TRANSITION_KEYS = Set.of("from-color", "to-color", "size");
    private static final Set<String> COLOR_KEYS = Set.of("color", "alpha");
    private static final Set<String> BLOCK_DATA_KEYS = Set.of("block");
    private static final Set<String> ITEM_DATA_KEYS = Set.of("material");
    private static final Set<String> ROLL_KEYS = Set.of("roll");
    private static final Set<String> DELAY_KEYS = Set.of("delay");

    private static final YamlCodec<Sound.Source> SOURCE_CODEC = lowerEnum(Sound.Source.class);
    private static final YamlCodec<Float> OFFSET_COORD = YamlCodec.floatRange(0.0F, 8.0F);
    private static final YamlCodec<Float> SPEED_CODEC = YamlCodec.floatRange(0.0F, 4.0F);
    private static final YamlCodec<Float> SIZE_CODEC = YamlCodec.floatRange(0.01F, 4.0F);
    private static final YamlCodec<FloatRange> VOLUME_RANGE = OneBlockRanges.floatRange(0.0F, 10.0F);
    private static final YamlCodec<FloatRange> PITCH_RANGE = OneBlockRanges.floatRange(0.0F, 2.0F);

    private OneBlockFxCodec() {}

    static boolean rejectUnknownKeys(YamlNode.Mapping map, Set<String> allowed, ConfigDiagnostics diag) {
        boolean ok = true;
        for (var entry : map.entries().entrySet()) {
            if (!allowed.contains(entry.getKey())) {
                diag.error(entry.getValue().span(), entry.getValue().path(), "Unknown key '" + entry.getKey() + "'");
                ok = false;
            }
        }
        return ok;
    }

    static <E extends Enum<E>> YamlCodec<E> lowerEnum(Class<E> type) {
        return (node, diag) -> {
            String raw = YamlCodec.NON_BLANK_STRING.decode(node, diag);
            if (raw == null) return null;
            String s = raw.strip();
            if (!s.equals(s.toLowerCase(Locale.ROOT))) {
                diag.error(node.span(), node.path(), "Expected lowercase " + type.getSimpleName() + ": " + raw);
                return null;
            }
            try {
                return Enum.valueOf(type, s.toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ex) {
                diag.error(node.span(), node.path(), "Unknown " + type.getSimpleName() + ": " + raw);
                return null;
            }
        };
    }

    static Fx parseFx(YamlSection owner) {
        var diag = new ConfigDiagnostics();
        Fx fx = parseFx(owner.asNode(), diag, 24.0D, 12, 0.4F, 0.05F, 0.9F, 1.0F);
        diag.throwIfErrors(owner.asNode().path());
        return fx;
    }

    static Fx parseFx(
            YamlNode.Mapping owner, ConfigDiagnostics diag, double viewRadius,
            int defaultCount, float defaultOffset, float defaultSpeed,
            float defaultVolume, float defaultPitch
    ) {
        ParticleBurstSpec particle = parseParticleMapping(
                owner.entries().get("particle"), diag, viewRadius, defaultCount, defaultOffset, defaultSpeed
        );
        SoundSpec sound = parseSoundMapping(owner.entries().get("sound"), diag, defaultVolume, defaultPitch);
        return new Fx(particle, sound);
    }

    private static @Nullable ParticleBurstSpec parseParticleMapping(
            @Nullable YamlNode node, ConfigDiagnostics diag, double viewRadius,
            int defaultCount, float defaultOffset, float defaultSpeed
    ) {
        if (node == null) return null;
        if (!(node instanceof YamlNode.Mapping map)) {
            diag.error(node.span(), node.path(), "'particle' must be a mapping");
            return null;
        }
        rejectUnknownKeys(map, PARTICLE_KEYS, diag);
        YamlFieldReader r = map.reader(diag);
        String raw = r.req("type", YamlCodec.NON_BLANK_STRING);
        int count = r.opt("count", YamlCodec.intRange(1, 256), defaultCount);
        float[] off = parseOffsetMapping(map.entries().get("offset"), diag, defaultOffset);
        float speed = r.opt("speed", SPEED_CODEC, defaultSpeed);
        if (raw == null) return null;
        Particle particle = parseParticleEnum(raw, map, diag);
        if (particle == null) return null;
        ParsedParticleData data = parseParticleData(particle, map.entries().get("data"), map, diag);
        if (data == null) return null;
        return new ParticleBurstSpec(
                new ParticleFx.ParticleSpec(particle, data.liveData, viewRadius),
                new ParticleFx.BurstStyle(count, off[0], off[1], off[2], speed),
                data.deferredMaterial
        );
    }

    private static @Nullable ParsedParticleData parseParticleData(
            Particle particle, @Nullable YamlNode dataNode, YamlNode.Mapping owner, ConfigDiagnostics diag
    ) {
        Class<?> dataType = particle.getDataType();
        if (dataType == Void.class) {
            if (dataNode != null) {
                diag.error(dataNode.span(), dataNode.path(), "Particle '" + particle + "' does not accept 'data'");
                return null;
            }
            return new ParsedParticleData(null, null);
        }
        if (!(dataNode instanceof YamlNode.Mapping dm)) {
            diag.error(dataNode != null ? dataNode.span() : owner.span(),
                    dataNode != null ? dataNode.path() : owner.path() + ".data",
                    "Particle '" + particle + "' requires 'data' mapping");
            return null;
        }
        return decodeTypedData(dataType, dm, diag);
    }

    private static @Nullable ParsedParticleData decodeTypedData(
            Class<?> dataType, YamlNode.Mapping dm, ConfigDiagnostics diag
    ) {
        if (dataType == Particle.DustOptions.class) return decodeDust(dm, diag);
        if (dataType == Particle.DustTransition.class) return decodeDustTransition(dm, diag);
        if (dataType == Color.class) return decodeColorData(dm, diag);
        if (dataType == BlockData.class) return decodeBlockData(dm, diag);
        if (dataType == ItemStack.class) return decodeItemData(dm, diag);
        if (dataType == Float.class) return decodeFloatRoll(dm, diag);
        if (dataType == Integer.class) return decodeIntDelay(dm, diag);
        diag.error(dm.span(), dm.path(), "Unsupported particle data type: " + dataType.getSimpleName());
        return null;
    }

    private static @Nullable ParsedParticleData decodeDust(YamlNode.Mapping dm, ConfigDiagnostics diag) {
        rejectUnknownKeys(dm, DUST_KEYS, diag);
        YamlFieldReader r = dm.reader(diag);
        String raw = r.req("color", YamlCodec.NON_BLANK_STRING);
        float size = r.opt("size", SIZE_CODEC, 1.0F);
        Color color = raw == null ? null : OneBlockRanges.parseHexColor(raw, dm, diag);
        return color == null ? null : new ParsedParticleData(new Particle.DustOptions(color, size), null);
    }

    private static @Nullable ParsedParticleData decodeDustTransition(YamlNode.Mapping dm, ConfigDiagnostics diag) {
        rejectUnknownKeys(dm, TRANSITION_KEYS, diag);
        YamlFieldReader r = dm.reader(diag);
        String fromRaw = r.req("from-color", YamlCodec.NON_BLANK_STRING);
        String toRaw = r.req("to-color", YamlCodec.NON_BLANK_STRING);
        float size = r.opt("size", SIZE_CODEC, 1.0F);
        Color from = fromRaw == null ? null : OneBlockRanges.parseHexColor(fromRaw, dm, diag);
        Color to = toRaw == null ? null : OneBlockRanges.parseHexColor(toRaw, dm, diag);
        return (from == null || to == null) ? null
                : new ParsedParticleData(new Particle.DustTransition(from, to, size), null);
    }

    private static @Nullable ParsedParticleData decodeColorData(YamlNode.Mapping dm, ConfigDiagnostics diag) {
        rejectUnknownKeys(dm, COLOR_KEYS, diag);
        YamlFieldReader r = dm.reader(diag);
        String raw = r.req("color", YamlCodec.NON_BLANK_STRING);
        int alpha = r.opt("alpha", YamlCodec.intRange(0, 255), 255);
        Color base = raw == null ? null : OneBlockRanges.parseHexColor(raw, dm, diag);
        return base == null ? null : new ParsedParticleData(base.setAlpha(alpha), null);
    }

    private static @Nullable ParsedParticleData decodeBlockData(YamlNode.Mapping dm, ConfigDiagnostics diag) {
        rejectUnknownKeys(dm, BLOCK_DATA_KEYS, diag);
        String raw = dm.reader(diag).req("block", YamlCodec.NON_BLANK_STRING);
        if (raw == null) return null;
        Material mat = Materials.match(raw);
        if (mat == null || Materials.isAir(mat) || (Bukkit.getServer() != null && !mat.isBlock())) {
            diag.error(dm.span(), dm.path() + ".block", "Invalid particle block material: " + raw);
            return null;
        }
        BlockData live = Bukkit.getServer() != null ? mat.createBlockData() : null;
        return new ParsedParticleData(live, live == null ? mat : null);
    }

    private static @Nullable ParsedParticleData decodeItemData(YamlNode.Mapping dm, ConfigDiagnostics diag) {
        rejectUnknownKeys(dm, ITEM_DATA_KEYS, diag);
        String raw = dm.reader(diag).req("material", YamlCodec.NON_BLANK_STRING);
        if (raw == null) return null;
        Material mat = Materials.match(raw);
        if (mat == null || Materials.isAir(mat) || (Bukkit.getServer() != null && !mat.isItem())) {
            diag.error(dm.span(), dm.path() + ".material", "Invalid particle item material: " + raw);
            return null;
        }
        ItemStack live = Bukkit.getServer() != null ? ItemStack.of(mat) : null;
        return new ParsedParticleData(live, live == null ? mat : null);
    }

    private static @Nullable ParsedParticleData decodeFloatRoll(YamlNode.Mapping dm, ConfigDiagnostics diag) {
        rejectUnknownKeys(dm, ROLL_KEYS, diag);
        float roll = dm.reader(diag).opt("roll", YamlCodec.floatRange(-360.0F, 360.0F), 0.0F);
        return new ParsedParticleData(roll, null);
    }

    private static @Nullable ParsedParticleData decodeIntDelay(YamlNode.Mapping dm, ConfigDiagnostics diag) {
        rejectUnknownKeys(dm, DELAY_KEYS, diag);
        int delay = dm.reader(diag).opt("delay", YamlCodec.intRange(0, 200), 0);
        return new ParsedParticleData(delay, null);
    }

    private static float[] parseOffsetMapping(@Nullable YamlNode node, ConfigDiagnostics diag, float fallback) {
        if (node == null) return new float[]{fallback, fallback, fallback};
        if (!(node instanceof YamlNode.Mapping map)) {
            diag.error(node.span(), node.path(), "'particle.offset' must be a mapping with x/y/z");
            return new float[]{fallback, fallback, fallback};
        }
        rejectUnknownKeys(map, OFFSET_KEYS, diag);
        YamlFieldReader r = map.reader(diag);
        return new float[]{
                r.opt("x", OFFSET_COORD, fallback),
                r.opt("y", OFFSET_COORD, fallback),
                r.opt("z", OFFSET_COORD, fallback)
        };
    }

    private static @Nullable SoundSpec parseSoundMapping(
            @Nullable YamlNode node, ConfigDiagnostics diag, float defaultVolume, float defaultPitch
    ) {
        if (node == null) return null;
        if (!(node instanceof YamlNode.Mapping map)) {
            diag.error(node.span(), node.path(), "'sound' must be a mapping");
            return null;
        }
        rejectUnknownKeys(map, SOUND_KEYS, diag);
        YamlFieldReader r = map.reader(diag);
        String raw = r.req("type", YamlCodec.NON_BLANK_STRING);
        Sound.Source source = r.opt("source", SOURCE_CODEC, Sound.Source.BLOCK);
        FloatRange volume = r.opt("volume", VOLUME_RANGE, FloatRange.fixed(defaultVolume));
        FloatRange pitch = r.opt("pitch", PITCH_RANGE, FloatRange.fixed(defaultPitch));
        return raw == null ? null : parseSoundSpec(raw, source, volume, pitch, map, diag);
    }

    private static @Nullable Particle parseParticleEnum(String raw, YamlNode node, ConfigDiagnostics diag) {
        String norm = stripMinecraft(raw).toUpperCase(Locale.ROOT);
        try {
            return Particle.valueOf(norm);
        } catch (IllegalArgumentException ex) {
            diag.error(node.span(), node.path() + ".type", "Unknown particle: " + raw);
            return null;
        }
    }

    private static @Nullable SoundSpec parseSoundSpec(
            String raw, Sound.Source source, FloatRange volume, FloatRange pitch, YamlNode node, ConfigDiagnostics diag
    ) {
        String norm = raw.strip().toLowerCase(Locale.ROOT);
        if (norm.indexOf(':') < 0) norm = "minecraft:" + norm;
        if (!Key.parseable(norm)) {
            diag.error(node.span(), node.path() + ".type", "Invalid Adventure sound key: " + raw);
            return null;
        }
        return SoundSpec.of(Key.key(norm), source, volume, pitch);
    }

    static @Nullable EntityType parseSpawnableEntity(String raw, YamlNode node, ConfigDiagnostics diag) {
        String norm = stripMinecraft(raw).toUpperCase(Locale.ROOT);
        try {
            EntityType type = EntityType.valueOf(norm);
            if (type.isSpawnable()) return type;
            diag.error(node.span(), node.path(), "Entity type is not spawnable: " + raw);
            return null;
        } catch (IllegalArgumentException ex) {
            diag.error(node.span(), node.path(), "Unknown spawnable entity type: " + raw);
            return null;
        }
    }

    static Material parseMaterial(YamlSection y, String key, String raw) {
        Material mat = Materials.match(raw);
        if (mat == null) throw error(y, key, "未知材质 " + raw);
        return mat;
    }

    static EntityType parseWaveEnemy(YamlSection y, String key, String raw) {
        String norm = stripMinecraft(raw).toUpperCase(Locale.ROOT);
        EntityType type;
        try {
            type = EntityType.valueOf(norm);
        } catch (IllegalArgumentException ex) {
            throw error(y, key, "未知实体类型 " + raw);
        }
        return switch (type) {
            case HUSK, ZOMBIE, STRAY, SKELETON, WITHER_SKELETON, VINDICATOR, PILLAGER, BOGGED, PIGLIN_BRUTE, WITCH -> type;
            default -> throw error(y, key, "waves 不支持的敌人 " + type);
        };
    }

    static String stripMinecraft(String raw) {
        String s = raw.strip();
        if (s.regionMatches(true, 0, "minecraft:", 0, 10)) return s.substring(10);
        return s;
    }
}
