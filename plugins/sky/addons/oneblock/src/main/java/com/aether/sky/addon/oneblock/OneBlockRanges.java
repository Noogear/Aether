package com.aether.sky.addon.oneblock;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlFieldReader;
import com.aether.core.config.YamlNode;
import com.aether.core.config.YamlSection;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import org.bukkit.Color;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.Set;

/**
 * Immutable numeric range primitives ({@link IntRange}, {@link FloatRange}), precompiled
 * {@link SoundSpec}, and hex color helpers shared across pack, phases, and spread codecs.
 */
final class OneBlockRanges {

    private static final Set<String> RANGE_KEYS = Set.of("min", "max");

    record IntRange(int min, int max) {
        static final IntRange ZERO = new IntRange(0, 0);
        static final IntRange ONE = new IntRange(1, 1);

        IntRange {
            if (max < min) throw new IllegalArgumentException("IntRange max < min: " + min + ".." + max);
        }

        static IntRange fixed(int value) {
            return new IntRange(value, value);
        }

        boolean isFixed() {
            return min == max;
        }

        int sample(long seed) {
            return min == max ? min : min + Math.floorMod(Long.hashCode(seed), max - min + 1);
        }
    }

    record FloatRange(float min, float max) {
        FloatRange {
            if (!Float.isFinite(min) || !Float.isFinite(max) || max < min) {
                throw new IllegalArgumentException("Invalid FloatRange: " + min + ".." + max);
            }
        }

        static FloatRange fixed(float value) {
            return new FloatRange(value, value);
        }

        boolean isFixed() {
            return Float.compare(min, max) == 0;
        }

        float sample(long seed) {
            if (isFixed()) return min;
            return min + (float) (OneBlockProgress.toUnitDouble(seed) * (max - min));
        }
    }

    /** Precompiled Adventure sound specification with optional volume/pitch ranges and cached Sound when fixed. */
    record SoundSpec(
            Key key,
            Sound.Source source,
            FloatRange volume,
            FloatRange pitch,
            @Nullable Sound cached
    ) {
        SoundSpec {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(source, "source");
            Objects.requireNonNull(volume, "volume");
            Objects.requireNonNull(pitch, "pitch");
        }

        static SoundSpec of(Key key, Sound.Source source, FloatRange volume, FloatRange pitch) {
            Sound cached = volume.isFixed() && pitch.isFixed()
                    ? Sound.sound(key, source, volume.min(), pitch.min())
                    : null;
            return new SoundSpec(key, source, volume, pitch, cached);
        }

        Sound resolve(long seed) {
            if (cached != null) return cached;
            float vol = volume.sample(seed);
            float pit = pitch.sample(OneBlockProgress.splitMix64(seed ^ 0x9E3779B97F4A7C15L));
            return Sound.sound(key, source, vol, pit);
        }
    }

    private OneBlockRanges() {}

    static YamlCodec<IntRange> intRange(int boundMin, int boundMax) {
        YamlCodec<Integer> scalar = YamlCodec.intRange(boundMin, boundMax);
        return (node, diag) -> {
            if (node instanceof YamlNode.Scalar) {
                Integer v = scalar.decode(node, diag);
                return v == null ? null : IntRange.fixed(v);
            }
            if (!(node instanceof YamlNode.Mapping map)) {
                diag.error(node.span(), node.path(), "Expected integer or { min, max } mapping");
                return null;
            }
            OneBlockFxCodec.rejectUnknownKeys(map, RANGE_KEYS, diag);
            YamlFieldReader r = map.reader(diag);
            Integer min = r.req("min", scalar);
            Integer max = r.req("max", scalar);
            if (min == null || max == null) return null;
            if (max < min) {
                diag.error(map.span(), map.path(), "'max' (" + max + ") must be >= 'min' (" + min + ")");
                return null;
            }
            return new IntRange(min, max);
        };
    }

    static YamlCodec<FloatRange> floatRange(float boundMin, float boundMax) {
        YamlCodec<Float> scalar = YamlCodec.floatRange(boundMin, boundMax);
        return (node, diag) -> {
            if (node instanceof YamlNode.Scalar) {
                Float v = scalar.decode(node, diag);
                return v == null ? null : FloatRange.fixed(v);
            }
            if (!(node instanceof YamlNode.Mapping map)) {
                diag.error(node.span(), node.path(), "Expected number or { min, max } mapping");
                return null;
            }
            OneBlockFxCodec.rejectUnknownKeys(map, RANGE_KEYS, diag);
            YamlFieldReader r = map.reader(diag);
            Float min = r.req("min", scalar);
            Float max = r.req("max", scalar);
            if (min == null || max == null) return null;
            if (max < min) {
                diag.error(map.span(), map.path(), "'max' (" + max + ") must be >= 'min' (" + min + ")");
                return null;
            }
            return new FloatRange(min, max);
        };
    }

    static FloatRange sectionFloatRange(YamlSection parent, String key, float boundMin, float boundMax, float fallback) {
        if (!parent.contains(key)) return FloatRange.fixed(fallback);
        return OneBlockContent.field(parent, key, floatRange(boundMin, boundMax));
    }

    static @Nullable Color parseHexColor(String raw, YamlNode node, ConfigDiagnostics diag) {
        Integer rgb = parseRgbOrNull(raw);
        if (rgb == null) {
            diag.error(node.span(), node.path(), "Invalid hex color (expected #RRGGBB): " + raw);
            return null;
        }
        return Color.fromRGB(rgb);
    }

    static Color parseHexColor(YamlSection y, String key, String raw) {
        Integer rgb = parseRgbOrNull(raw);
        if (rgb == null) throw OneBlockContent.error(y, key, "无效颜色值（需要 #RRGGBB） " + raw);
        return Color.fromRGB(rgb);
    }

    private static @Nullable Integer parseRgbOrNull(String raw) {
        String s = raw.strip();
        if (s.startsWith("#")) s = s.substring(1);
        else if (s.startsWith("0x") || s.startsWith("0X")) s = s.substring(2);
        else return null;
        if (s.length() != 6) return null;
        try {
            return Integer.parseInt(s, 16);
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
