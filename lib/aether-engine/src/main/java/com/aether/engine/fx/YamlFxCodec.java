package com.aether.engine.fx;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlFieldReader;
import com.aether.core.config.YamlNode;
import com.aether.core.math.FloatRange;
import com.aether.engine.item.Materials;
import com.aether.engine.particle.ParticleFx;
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

/** Reads optional particle and sound mappings from a larger document with caller-supplied defaults. */
public record YamlFxCodec(
        double viewRadius, int defaultCount, float defaultOffset, float defaultSpeed,
        float defaultVolume, float defaultPitch
) implements YamlCodec<YamlFxCodec.Fx> {
    /** An optional particle burst and sound decoded together. */
    public record Fx(@Nullable ParticleBurstSpec particle, @Nullable SoundSpec sound) {}

    private record ParsedParticleData(@Nullable Object liveData, @Nullable Material deferredMaterial) {}

    private static final YamlCodec<Sound.Source> SOURCE_CODEC = YamlCodec.lowerEnum(Sound.Source.class);
    private static final YamlCodec<Float> OFFSET_COORD = YamlCodec.floatRange(0.0F, 8.0F);
    private static final YamlCodec<Float> SPEED_CODEC = YamlCodec.floatRange(0.0F, 4.0F);
    private static final YamlCodec<Float> SIZE_CODEC = YamlCodec.floatRange(0.01F, 4.0F);
    private static final YamlCodec<FloatRange> VOLUME_RANGE = FloatRange.codec(0.0F, 10.0F);
    private static final YamlCodec<FloatRange> PITCH_RANGE = FloatRange.codec(0.0F, 2.0F);

    private static final YamlCodec<Color> COLOR = YamlCodec.HEX_RGB.map(Color::fromRGB);
    public static final YamlCodec<EntityType> SPAWNABLE_ENTITY = YamlCodec.NON_BLANK_STRING.flatMap(YamlFxCodec::parseSpawnableEntity);

    public YamlFxCodec {
        if (!Double.isFinite(viewRadius) || viewRadius < 4 || defaultCount < 1 || defaultCount > 256
                || !(defaultOffset >= 0 && defaultOffset <= 8) || !(defaultSpeed >= 0 && defaultSpeed <= 4)
                || !(defaultVolume >= 0 && defaultVolume <= 10) || !(defaultPitch >= 0 && defaultPitch <= 2)) {
            throw new IllegalArgumentException("Invalid effect defaults");
        }
    }

    @Override public @Nullable Fx decode(YamlNode node, ConfigDiagnostics diag) {
        if (!(node instanceof YamlNode.Mapping owner)) {
            diag.error(node.span(), node.path(), "Expected a mapping containing effects");
            return null;
        }
        return read(owner.reader(diag));
    }

    /** Reads only the effect fields. The enclosing decoder owns its remaining fields. */
    public Fx read(YamlFieldReader owner) {
        var diag = owner.diagnostics();
        return new Fx(parseParticleMapping(owner.node("particle"), diag), parseSoundMapping(owner.node("sound"), diag));
    }

    private @Nullable ParticleBurstSpec parseParticleMapping(@Nullable YamlNode node, ConfigDiagnostics diag) {
        if (node == null) return null;
        if (!(node instanceof YamlNode.Mapping map)) {
            diag.error(node.span(), node.path(), "'particle' must be a mapping");
            return null;
        }

        YamlFieldReader r = map.reader(diag);
        String raw = r.req("type", YamlCodec.NON_BLANK_STRING);
        int count = r.opt("count", YamlCodec.intRange(1, 256), defaultCount);
        float speed = r.opt("speed", SPEED_CODEC, defaultSpeed);
        var style = burstStyle(r.optMapping("offset"), diag, count, speed);
        var payload = r.node("data");
        r.rejectUnknownKeys();
        if (raw == null) return null;
        Particle particle = matchParticle(raw);
        if (particle == null) {
            diag.error(map.spanOf("type"), map.fullPath("type"), "Unknown particle: " + raw);
            return null;
        }
        ParsedParticleData data = parseParticleData(particle, payload, map, diag);
        if (data == null) return null;
        var spec = new ParticleFx.ParticleSpec(particle, data.liveData, viewRadius);
        return new ParticleBurstSpec(spec, style, data.deferredMaterial);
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
        if (dataType == BlockData.class) return decodeMaterial(dm, diag, true);
        if (dataType == ItemStack.class) return decodeMaterial(dm, diag, false);
        if (dataType == Float.class) return decodeFloatRoll(dm, diag);
        if (dataType == Integer.class) return decodeIntDelay(dm, diag);
        diag.error(dm.span(), dm.path(), "Unsupported particle data type: " + dataType.getSimpleName());
        return null;
    }

    private static @Nullable ParsedParticleData decodeDust(YamlNode.Mapping dm, ConfigDiagnostics diag) {
        YamlFieldReader r = dm.reader(diag);
        Color color = r.req("color", COLOR);
        float size = r.opt("size", SIZE_CODEC, 1.0F);
        r.rejectUnknownKeys();
        return color == null ? null : new ParsedParticleData(new Particle.DustOptions(color, size), null);
    }

    private static @Nullable ParsedParticleData decodeDustTransition(YamlNode.Mapping dm, ConfigDiagnostics diag) {
        YamlFieldReader r = dm.reader(diag);
        Color from = r.req("from-color", COLOR);
        Color to = r.req("to-color", COLOR);
        float size = r.opt("size", SIZE_CODEC, 1.0F);
        r.rejectUnknownKeys();
        return (from == null || to == null) ? null
                : new ParsedParticleData(new Particle.DustTransition(from, to, size), null);
    }

    private static @Nullable ParsedParticleData decodeColorData(YamlNode.Mapping dm, ConfigDiagnostics diag) {
        YamlFieldReader r = dm.reader(diag);
        Color color = r.req("color", COLOR);
        int alpha = r.opt("alpha", YamlCodec.intRange(0, 255), 255);
        r.rejectUnknownKeys();
        return color == null ? null : new ParsedParticleData(color.setAlpha(alpha), null);
    }

    private static @Nullable ParsedParticleData decodeMaterial(YamlNode.Mapping dm, ConfigDiagnostics diag, boolean block) {

        String key = block ? "block" : "material";
        var r = dm.reader(diag);
        String raw = r.req(key, YamlCodec.NON_BLANK_STRING);
        r.rejectUnknownKeys();
        if (raw == null) return null;
        Material mat = Materials.match(raw);
        boolean live = Bukkit.getServer() != null;
        if (mat == null || Materials.isAir(mat) || live && !(block ? mat.isBlock() : mat.isItem())) {
            diag.error(dm.spanOf(key), dm.fullPath(key), "Invalid particle " + key + ": " + raw);
            return null;
        }
        if (!live) return new ParsedParticleData(null, mat);
        return new ParsedParticleData(block ? mat.createBlockData() : ItemStack.of(mat), null);
    }

    private static @Nullable ParsedParticleData decodeFloatRoll(YamlNode.Mapping dm, ConfigDiagnostics diag) {
        var r = dm.reader(diag);
        float roll = r.opt("roll", YamlCodec.floatRange(-360.0F, 360.0F), 0.0F);
        r.rejectUnknownKeys();
        return new ParsedParticleData(roll, null);
    }

    private static @Nullable ParsedParticleData decodeIntDelay(YamlNode.Mapping dm, ConfigDiagnostics diag) {
        var r = dm.reader(diag);
        int delay = r.opt("delay", YamlCodec.intRange(0, 200), 0);
        r.rejectUnknownKeys();
        return new ParsedParticleData(delay, null);
    }

    private ParticleFx.BurstStyle burstStyle(
            YamlNode.@Nullable Mapping offset, ConfigDiagnostics diag, int count, float speed
    ) {
        if (offset == null) return new ParticleFx.BurstStyle(count, defaultOffset, defaultOffset, defaultOffset, speed);

        var r = offset.reader(diag);
        var style = new ParticleFx.BurstStyle(count, r.opt("x", OFFSET_COORD, defaultOffset),
                r.opt("y", OFFSET_COORD, defaultOffset), r.opt("z", OFFSET_COORD, defaultOffset), speed);
        r.rejectUnknownKeys();
        return style;
    }

    private @Nullable SoundSpec parseSoundMapping(@Nullable YamlNode node, ConfigDiagnostics diag) {
        if (node == null) return null;
        if (!(node instanceof YamlNode.Mapping map)) {
            diag.error(node.span(), node.path(), "'sound' must be a mapping");
            return null;
        }

        YamlFieldReader r = map.reader(diag);
        String raw = r.req("type", YamlCodec.NON_BLANK_STRING);
        Sound.Source source = r.opt("source", SOURCE_CODEC, Sound.Source.BLOCK);
        FloatRange volume = r.opt("volume", VOLUME_RANGE, FloatRange.fixed(defaultVolume));
        FloatRange pitch = r.opt("pitch", PITCH_RANGE, FloatRange.fixed(defaultPitch));
        r.rejectUnknownKeys();
        return raw == null ? null : parseSoundSpec(raw, source, volume, pitch, map, diag);
    }

    /** Accepts vanilla particle names with or without a Minecraft namespace. */
    public static @Nullable Particle matchParticle(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return Particle.valueOf(stripMinecraft(raw).toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    /** A blank name disables the burst. Scalar syntax has no place for required particle data. */
    public static ParticleFx.@Nullable ParticleSpec simpleParticle(String name, double radius) {
        if (name.isBlank()) return null;
        Particle type = matchParticle(name);
        if (type == null) throw new IllegalArgumentException("Unknown particle: " + name);
        if (type.getDataType() != Void.class) throw new IllegalArgumentException("Particle requires data " + name);
        return new ParticleFx.ParticleSpec(type, null, radius);
    }

    public static @Nullable Sound playerSound(String name, float volume, float pitch) {
        return name.isBlank() ? null : Sound.sound(Key.key(name), Sound.Source.PLAYER, volume, pitch);
    }

    private static @Nullable SoundSpec parseSoundSpec(
            String raw, Sound.Source source, FloatRange volume, FloatRange pitch, YamlNode.Mapping node, ConfigDiagnostics diag
    ) {
        String norm = raw.strip().toLowerCase(Locale.ROOT);
        if (norm.indexOf(':') < 0) norm = "minecraft:" + norm;
        if (!Key.parseable(norm)) {
            diag.error(node.spanOf("type"), node.fullPath("type"), "Invalid Adventure sound key: " + raw);
            return null;
        }
        return new SoundSpec(Key.key(norm), source, volume, pitch);
    }

    private static @Nullable EntityType parseSpawnableEntity(String raw, YamlNode node, ConfigDiagnostics diag) {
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

    private static String stripMinecraft(String raw) {
        String s = raw.strip();
        if (s.regionMatches(true, 0, "minecraft:", 0, 10)) return s.substring(10);
        return s;
    }
}
