package com.aether.pets.app.action;

import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import org.bukkit.Particle;
import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlFieldReader;
import com.aether.core.config.YamlNode;
import com.aether.core.math.CompiledFormula;
import com.aether.core.math.FormulaEngine;
import com.aether.engine.scene.SceneInterpolation.Keyframe3f;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * YAML compiler table building immutable {@link ActionMotion} segments
 * across all 18 kinematic primitives, keyframe tracks, Display gyro, and math expressions.
 */
public final class ActionMotionParser {

    @FunctionalInterface
    private interface SegmentCompiler {
        @Nullable ActionMotion compile(String id, String rawType, YamlFieldReader r, ActionMotion.Window w, ConfigDiagnostics diag);
    }

    private static final double TAU = Math.PI * 2.0D;

    private static final Map<String, SegmentCompiler> COMPILERS = Map.ofEntries(
            Map.entry("offset", (id, t, r, w, d) -> simple(ActionMotion.Kind.OFFSET, w,
                    r.opt("right", YamlCodec.DOUBLE, 0.0D), r.opt("up", YamlCodec.DOUBLE, 0.0D),
                    r.opt("forward", YamlCodec.DOUBLE, 0.0D), r.opt("yaw", YamlCodec.DOUBLE, 0.0D),
                    r.opt("pitch", YamlCodec.DOUBLE, 0.0D), 0.0D)),
            Map.entry("hop", (id, t, r, w, d) -> simple(ActionMotion.Kind.HOP, w,
                    r.opt("height", YamlCodec.DOUBLE, 0.35D), Math.PI * r.opt("bounces", YamlCodec.doubleRange(0.25D, 20.0D), 1.0D),
                    r.opt("forward", YamlCodec.DOUBLE, 0.0D), r.opt("spin", YamlCodec.DOUBLE, 0.0D), 0.0D, 0.0D)),
            Map.entry("lunge", (id, t, r, w, d) -> simple(ActionMotion.Kind.LUNGE, w,
                    r.opt("right", YamlCodec.DOUBLE, 0.0D), r.opt("height", YamlCodec.DOUBLE, 0.15D),
                    r.opt("forward", YamlCodec.DOUBLE, 0.5D), r.opt("pitch", YamlCodec.DOUBLE, 0.0D), 0.0D, 0.0D)),
            Map.entry("orbit", ActionMotionParser::compileOrbit),
            Map.entry("figure_eight", (id, t, r, w, d) -> simple(ActionMotion.Kind.FIGURE_EIGHT, w,
                    r.opt("width", YamlCodec.DOUBLE, 0.75D), r.opt("bob", YamlCodec.DOUBLE, 0.14D),
                    r.opt("depth", YamlCodec.DOUBLE, 0.38D), r.opt("face-direction", YamlCodec.BOOL, true) ? 1.0D : 0.0D, 0.0D, 0.0D)),
            Map.entry("spin", ActionMotionParser::compileSpin),
            Map.entry("sway", (id, t, r, w, d) -> simple(ActionMotion.Kind.SWAY, w,
                    r.opt("right", YamlCodec.DOUBLE, 0.16D), r.opt("up", YamlCodec.DOUBLE, 0.0D),
                    r.opt("forward", YamlCodec.DOUBLE, 0.0D), r.opt("freq", YamlCodec.DOUBLE, 0.35D),
                    r.opt("yaw", YamlCodec.DOUBLE, 0.0D), r.opt("pitch", YamlCodec.DOUBLE, 0.0D))),
            Map.entry("shiver", (id, t, r, w, d) -> simple(ActionMotion.Kind.SHIVER, w,
                    r.opt("right", YamlCodec.DOUBLE, 0.05D), r.opt("up", YamlCodec.DOUBLE, 0.0D),
                    r.opt("forward", YamlCodec.DOUBLE, 0.0D), r.opt("yaw", YamlCodec.DOUBLE, 0.0D),
                    r.opt("pitch", YamlCodec.DOUBLE, 0.0D), r.opt("interval", YamlCodec.intRange(1, 20), 1))),
            Map.entry("nod_shake", ActionMotionParser::compileNodShake),
            Map.entry("nod", ActionMotionParser::compileNodShake),
            Map.entry("shake", ActionMotionParser::compileNodShake),
            Map.entry("helix_ascent", ActionMotionParser::compileHelix),
            Map.entry("swoop_dive", (id, t, r, w, d) -> simple(ActionMotion.Kind.SWOOP_DIVE, w,
                    r.opt("depth", YamlCodec.DOUBLE, 0.42D), r.opt("forward", YamlCodec.DOUBLE, 0.65D),
                    r.opt("right", YamlCodec.DOUBLE, 0.14D), r.opt("pitch", YamlCodec.DOUBLE, 32.0D), 0.0D, 0.0D)),
            Map.entry("backflip_arc", (id, t, r, w, d) -> simple(ActionMotion.Kind.BACKFLIP_ARC, w,
                    r.opt("height", YamlCodec.DOUBLE, 0.65D), r.opt("back-kick", YamlCodec.DOUBLE, 0.18D),
                    360.0D * r.opt("turns", YamlCodec.DOUBLE, 1.0D), r.opt("pitch", YamlCodec.DOUBLE, 48.0D), 0.0D, 0.0D)),
            Map.entry("zigzag_dart", (id, t, r, w, d) -> simple(ActionMotion.Kind.ZIGZAG_DART, w,
                    r.opt("right", YamlCodec.DOUBLE, 0.55D), r.opt("height", YamlCodec.DOUBLE, 0.28D),
                    r.opt("back", YamlCodec.DOUBLE, -0.24D), Math.PI * r.opt("zigs", YamlCodec.DOUBLE, 3.0D),
                    r.opt("yaw", YamlCodec.DOUBLE, 35.0D), r.opt("pitch", YamlCodec.DOUBLE, -10.0D))),
            Map.entry("spring_bounce", (id, t, r, w, d) -> simple(ActionMotion.Kind.SPRING_BOUNCE, w,
                    r.opt("height", YamlCodec.DOUBLE, 0.52D), Math.PI * r.opt("bounces", YamlCodec.DOUBLE, 3.0D),
                    r.opt("decay", YamlCodec.DOUBLE, 1.6D), r.opt("pitch", YamlCodec.DOUBLE, 14.0D), 0.0D, 0.0D)),
            Map.entry("keyframes", (id, t, r, w, d) -> compileKeyframes(id, r, false, w, d)),
            Map.entry("limb_keyframes", (id, t, r, w, d) -> compileKeyframes(id, r, true, w, d)),
            Map.entry("display_gyro", ActionMotionParser::compileDisplayGyro),
            Map.entry("expr", ActionMotionParser::compileExpr)
    );

    private ActionMotionParser() {}

    static @Nullable ActionMotion compile(
            String actionId, YamlNode.Mapping node, int defaultEnd, ConfigDiagnostics diag
    ) {
        YamlFieldReader r = node.reader(diag);
        String rawType = r.req("type", YamlCodec.NON_BLANK_STRING);
        if (rawType == null) {
            return null;
        }
        String norm = rawType.trim().toLowerCase(Locale.ROOT);
        int from = Math.max(0, r.opt("from", YamlCodec.intRange(0, 12_000), 0));
        int to = Math.max(from + 1, r.opt("to", YamlCodec.intRange(1, 24_000), Math.max(1, defaultEnd)));
        int fadeIn = Math.max(0, r.opt("fade-in", YamlCodec.intRange(0, 200), 0));
        int fadeOut = Math.max(0, r.opt("fade-out", YamlCodec.intRange(0, 200), 0));
        SegmentCompiler compiler = COMPILERS.get(norm);
        if (compiler == null) {
            diag.error(node.span(), node.fullPath("type"), "Unknown motion type '" + rawType + "' in action '" + actionId + "'");
            return null;
        }
        return compiler.compile(actionId, norm, r, new ActionMotion.Window(from, to, fadeIn, fadeOut), diag);
    }

    private static ActionMotion simple(
            ActionMotion.Kind kind, ActionMotion.Window w,
            double a, double b, double c, double d, double e, double f
    ) {
        return new ActionMotion(kind, w, new ActionMotion.Params(a, b, c, d, e, f), ActionMotion.Extra.NONE);
    }

    private static ActionMotion compileOrbit(String id, String t, YamlFieldReader r, ActionMotion.Window w, ConfigDiagnostics d) {
        double turns = r.opt("turns", YamlCodec.doubleRange(-20.0D, 20.0D), 1.0D);
        double face = r.opt("face-direction", YamlCodec.BOOL, true) ? turns : 0.0D;
        return simple(ActionMotion.Kind.ORBIT, w,
                r.opt("radius", YamlCodec.DOUBLE, 0.65D), r.opt("bob", YamlCodec.DOUBLE, 0.12D),
                TAU * turns, face, r.opt("lift", YamlCodec.DOUBLE, 0.0D), 0.0D);
    }

    private static ActionMotion compileSpin(String id, String t, YamlFieldReader r, ActionMotion.Window w, ConfigDiagnostics d) {
        double turns = r.opt("turns", YamlCodec.doubleRange(-20.0D, 20.0D), 1.0D);
        return simple(ActionMotion.Kind.SPIN, w,
                360.0D * turns, r.opt("pitch", YamlCodec.DOUBLE, 0.0D), r.opt("lift", YamlCodec.DOUBLE, 0.0D), 0.0D, 0.0D, 0.0D);
    }

    private static ActionMotion compileNodShake(String id, String t, YamlFieldReader r, ActionMotion.Window w, ConfigDiagnostics d) {
        double angle = r.opt("angle", YamlCodec.DOUBLE, "shake".equals(t) ? 32.0D : 26.0D);
        double yaw = r.opt("yaw", YamlCodec.DOUBLE, "shake".equals(t) ? angle : 0.0D);
        double pitch = r.opt("pitch", YamlCodec.DOUBLE, "nod".equals(t) ? angle : 0.0D);
        double cycles = r.opt("cycles", YamlCodec.doubleRange(0.5D, 20.0D), 2.0D);
        return simple(ActionMotion.Kind.NOD_SHAKE, w, yaw, pitch, TAU * cycles, r.opt("bob", YamlCodec.DOUBLE, 0.0D), 0.0D, 0.0D);
    }

    private static ActionMotion compileHelix(String id, String t, YamlFieldReader r, ActionMotion.Window w, ConfigDiagnostics d) {
        double turns = r.opt("turns", YamlCodec.doubleRange(-20.0D, 20.0D), 2.0D);
        return simple(ActionMotion.Kind.HELIX_ASCENT, w,
                r.opt("radius", YamlCodec.DOUBLE, 0.38D), r.opt("height", YamlCodec.DOUBLE, 0.72D),
                TAU * turns, 360.0D * turns, r.opt("pitch", YamlCodec.DOUBLE, -18.0D), 0.0D);
    }

    private static ActionMotion compileDisplayGyro(String id, String t, YamlFieldReader r, ActionMotion.Window w, ConfigDiagnostics d) {
        double turns = r.opt("turns", YamlCodec.doubleRange(-20.0D, 20.0D), 1.0D);
        return simple(ActionMotion.Kind.DISPLAY_GYRO, w,
                r.opt("pulse-amp", YamlCodec.DOUBLE, 0.18D), TAU * turns, r.opt("pulse-cycles", YamlCodec.DOUBLE, 2.0D), 0.0D, 0.0D, 0.0D);
    }

    private static @Nullable ActionMotion compileKeyframes(
            String id, YamlFieldReader r, boolean limbTrack, ActionMotion.Window w, ConfigDiagnostics diag
    ) {
        ActionOp.LimbPart limb = null;
        if (limbTrack) {
            String rawLimb = r.req("limb", YamlCodec.NON_BLANK_STRING);
            if (rawLimb == null) {
                return null;
            }
            try {
                limb = ActionOp.LimbPart.valueOf(rawLimb.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                diag.error(r.mapping().span(), r.mapping().fullPath("limb"), "Invalid limb '" + rawLimb + "' in '" + id + "'");
                return null;
            }
        }
        List<String> lines = r.opt("frames", YamlCodec.STRING_LIST, List.of());
        List<Keyframe3f> list = new ArrayList<>(lines.size());
        for (String line : lines) {
            Keyframe3f frame = parseKeyframeLine(line);
            if (frame != null) {
                list.add(frame);
            } else {
                diag.warn(r.mapping().span(), r.mapping().fullPath("frames"), "Invalid keyframe '" + line + "' in '" + id + "'");
            }
        }
        if (list.isEmpty()) {
            return null;
        }
        list.sort(Comparator.comparingInt(Keyframe3f::tick));
        ActionMotion.Extra extra = new ActionMotion.Extra(limb, list.toArray(Keyframe3f[]::new), null, null, null, null, null);
        return new ActionMotion(limbTrack ? ActionMotion.Kind.LIMB_KEYFRAMES : ActionMotion.Kind.KEYFRAMES, w, ActionMotion.Params.ZERO, extra);
    }

    private static @Nullable Keyframe3f parseKeyframeLine(String line) {
        String[] parts = line.trim().split("[,\\s]+");
        if (parts.length < 4) {
            return null;
        }
        try {
            return new Keyframe3f(Integer.parseInt(parts[0]), Float.parseFloat(parts[1]),
                    Float.parseFloat(parts[2]), Float.parseFloat(parts[3]));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static @Nullable ActionMotion compileExpr(
            String id, String t, YamlFieldReader r, ActionMotion.Window w, ConfigDiagnostics diag
    ) {
        try {
            ActionMotion.Extra extra = new ActionMotion.Extra(null, null,
                    compileFormula(r, "right"), compileFormula(r, "up"), compileFormula(r, "forward"),
                    compileFormula(r, "yaw"), compileFormula(r, "pitch"));
            return new ActionMotion(ActionMotion.Kind.EXPR, w, ActionMotion.Params.ZERO, extra);
        } catch (IllegalArgumentException ex) {
            diag.error(r.mapping().span(), r.mapping().fullPath("type"),
                    "Math expression error in action '" + id + "': " + ex.getMessage());
            return null;
        }
    }

    private static @Nullable CompiledFormula compileFormula(YamlFieldReader r, String key) {
        String raw = r.optNullable(key, YamlCodec.STRING);
        return (raw == null || raw.isBlank()) ? null : FormulaEngine.compileSafe(raw, "t", "p", "env");
    }

    /** Shared parser helper converting Adventure sound keys without throwing. */
    static @Nullable Key parseSoundKey(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String norm = raw.strip().toLowerCase(Locale.ROOT);
        int colon = norm.indexOf(':');
        String ns = colon > 0 ? norm.substring(0, colon) : "minecraft";
        String val = colon > 0 ? norm.substring(colon + 1) : norm;
        return (Key.parseableNamespace(ns) && Key.parseableValue(val)) ? Key.key(ns, val) : null;
    }

    /** Parses {@code "key;volume;pitch"} feedback specs into an Adventure {@link Sound}. */
    public static @Nullable Sound parseCompactSound(@Nullable String spec) {
        if (spec == null || spec.isBlank()) {
            return null;
        }
        String[] parts = spec.split(";");
        Key key = parseSoundKey(parts[0]);
        if (key == null) {
            return null;
        }
        float vol = parts.length >= 2 ? parseFloat(parts[1], 0.75F) : 0.75F;
        float pitch = parts.length >= 3 ? parseFloat(parts[2], 1.0F) : 1.0F;
        return vol <= 0.0F ? null : Sound.sound(key, Sound.Source.NEUTRAL, vol, Math.max(0.1F, Math.min(2.0F, pitch)));
    }

    /** Resolves a Bukkit {@link Particle} by enum or vanilla key name across offline unit tests and Paper. */
    static float parseFloat(String raw, float fallback) {
        try {
            return Float.parseFloat(raw.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    static int parseInt(String raw, int fallback) {
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    static double parseDouble(String raw, double fallback) {
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

}
