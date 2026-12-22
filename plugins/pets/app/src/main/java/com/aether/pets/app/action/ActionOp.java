package com.aether.pets.app.action;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.SourceSpan;
import com.aether.engine.particle.ParticleFx;
import com.aether.engine.scene.SceneAction;
import com.aether.pets.app.appearance.EntityCapabilityTable;
import com.aether.pets.app.appearance.SpeciesTraitCatalog;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Pose;
import org.bukkit.inventory.EquipmentSlot;
import org.jspecify.annotations.Nullable;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Sealed hierarchy and load-time DSL compiler for the 9 atomic pet action verbs
 * ({@code sound}, {@code particle}, {@code pose}, {@code trait}, {@code status}, {@code anim},
 * {@code equip}, {@code limb}, {@code display}).
 */
public sealed interface ActionOp permits
        ActionOp.SoundOp, ActionOp.ParticleOp, ActionOp.PoseOp, ActionOp.TraitOp,
        ActionOp.StatusOp, ActionOp.AnimOp, ActionOp.EquipOp, ActionOp.LimbOp, ActionOp.DisplayOp {

    /** Six articulated joints supported by ArmorStand limb keyframes and timeline commands. */
    enum LimbPart { HEAD, BODY, LEFT_ARM, RIGHT_ARM, LEFT_LEG, RIGHT_LEG }

    /** Repeating timeline directive with optional circular particle orbit. */
    record RepeatRule(int everyTicks, double orbitRadius, double orbitSpeed, ActionOp op) {}

    /** Emits an Adventure sound strictly to the active scene's viewers. */
    record SoundOp(Sound sound) implements ActionOp {}

    /** Emits a pre-encoded particle burst at pet-local offset {@code (ox, oy, oz)}. */
    record ParticleOp(
            ParticleFx.ParticleSpec spec, ParticleFx.BurstStyle style,
            double ox, double oy, double oz
    ) implements ActionOp {}

    /** Applies or clears a temporary {@link Pose} override on supported species. */
    record PoseOp(@Nullable Pose pose) implements ActionOp {}

    /** Applies or clears a semantic species trait or elytra fall-flying flag. */
    record TraitOp(
            SpeciesTraitCatalog.@Nullable PetTrait trait, boolean elytraFlying, boolean reset
    ) implements ActionOp {}

    /** Emits a whitelisted vanilla {@link SceneAction.EntityEvent} guarded by entity type. */
    record StatusOp(SceneAction.EntityEvent event, @Nullable Set<EntityType> allowedEntities) implements ActionOp {
        public boolean supports(EntityType type) {
            return allowedEntities == null || allowedEntities.contains(type);
        }
    }

    /** Emits a one-shot {@link SceneAction} pulse (swing, hurt, crit, wake-up). */
    record AnimOp(SceneAction action) implements ActionOp {}

    /** Temporarily overrides or clears an entity equipment slot during an action. */
    record EquipOp(EquipmentSlot slot, @Nullable Material material, @Nullable String customItemId) implements ActionOp {}

    /** Sets Euler rotation degrees on one ArmorStand limb joint. */
    record LimbOp(LimbPart part, float x, float y, float z) implements ActionOp {}

    /** Temporarily applies or resets scale, quaternion rotation, and interpolation ticks on Display nodes. */
    record DisplayOp(
            float sx, float sy, float sz,
            float rx, float ry, float rz, float rw,
            int interpolationTicks, boolean reset
    ) implements ActionOp {}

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
    static @Nullable Sound parseCompactSound(@Nullable String spec) {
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
    static @Nullable Particle resolveParticle(@Nullable String rawName) {
        return CompilerTables.resolveParticle(rawName);
    }

    /** Compiles one DSL line into an immutable {@link ActionOp}, reporting issues to {@code diag}. */
    static @Nullable ActionOp compileLine(
            String actionId,
            String rawLine,
            String path,
            SourceSpan span,
            ActionTriggers.GlobalSettings global,
            ConfigDiagnostics diag
    ) {
        if (rawLine == null || rawLine.isBlank()) {
            return null;
        }
        String[] tokens = rawLine.trim().split("\\s+");
        String verb = tokens[0].toLowerCase(Locale.ROOT);
        VerbParser parser = CompilerTables.VERBS.get(verb);
        if (parser == null) {
            diag.warn(span, path, "Action '" + actionId + "' unknown script verb '" + verb + "'");
            return null;
        }
        return parser.parse(tokens, new ParseCtx(actionId, path, span, global, diag));
    }

    /** Bundled compilation context passed into verb parser handlers. */
    record ParseCtx(String actionId, String path, SourceSpan span, ActionTriggers.GlobalSettings global, ConfigDiagnostics diag) {}

    private static float parseFloat(String raw, float fallback) {
        try {
            return Float.parseFloat(raw.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static int parseInt(String raw, int fallback) {
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static double parseDouble(String raw, double fallback) {
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    @FunctionalInterface
    interface VerbParser {
        @Nullable ActionOp parse(String[] tokens, ParseCtx ctx);
    }

    /** Immutable static lookup tables shared by {@link ActionOp#compileLine}. */
    final class CompilerTables {

        private record StatusDef(byte eventId, @Nullable Set<EntityType> allowed) {}

        static final Map<String, VerbParser> VERBS = Map.ofEntries(
                Map.entry("sound", CompilerTables::parseSound),
                Map.entry("particle", CompilerTables::parseParticle),
                Map.entry("pose", CompilerTables::parsePose),
                Map.entry("trait", CompilerTables::parseTrait),
                Map.entry("status", CompilerTables::parseStatus),
                Map.entry("anim", CompilerTables::parseAnim),
                Map.entry("equip", CompilerTables::parseEquip),
                Map.entry("limb", CompilerTables::parseLimb),
                Map.entry("display", CompilerTables::parseDisplay)
        );

        private static final Map<String, Particle> PARTICLES = buildParticleIndex();

        private static final Map<String, StatusDef> STATUSES = Map.ofEntries(
                Map.entry("WOLF_SHAKE", new StatusDef((byte) 8, Set.of(EntityType.WOLF))),
                Map.entry("WARDEN_TENDRIL", new StatusDef((byte) 61, Set.of(EntityType.WARDEN))),
                Map.entry("WARDEN_SONIC", new StatusDef((byte) 62, Set.of(EntityType.WARDEN))),
                Map.entry("IRON_GOLEM_OFFER_FLOWER", new StatusDef((byte) 11, Set.of(EntityType.IRON_GOLEM))),
                Map.entry("IRON_GOLEM_ATTACK", new StatusDef((byte) 4, Set.of(EntityType.IRON_GOLEM))),
                Map.entry("RAVAGER_ATTACK", new StatusDef((byte) 4, Set.of(EntityType.RAVAGER))),
                Map.entry("SQUID_INK", new StatusDef((byte) 19, Set.of(EntityType.SQUID, EntityType.GLOW_SQUID))),
                Map.entry("SHEEP_EAT", new StatusDef((byte) 10, Set.of(EntityType.SHEEP))),
                Map.entry("FOX_CHEW", new StatusDef((byte) 45, Set.of(EntityType.FOX)))
        );

        private static final Map<String, SceneAction> ANIMS = Map.ofEntries(
                Map.entry("SWING_MAIN_ARM", SceneAction.swingMainHand()),
                Map.entry("SWING_MAIN", SceneAction.swingMainHand()),
                Map.entry("SWING_OFF_HAND", SceneAction.swingOffHand()),
                Map.entry("SWING_OFF", SceneAction.swingOffHand()),
                Map.entry("HURT", SceneAction.hurt()),
                Map.entry("CRIT", SceneAction.criticalHit()),
                Map.entry("CRITICAL_HIT", SceneAction.criticalHit()),
                Map.entry("MAGIC_CRIT", SceneAction.magicCriticalHit()),
                Map.entry("MAGIC_CRITICAL_HIT", SceneAction.magicCriticalHit()),
                Map.entry("WAKE_UP", SceneAction.wakeUp())
        );

        private CompilerTables() {}

        private static Map<String, Particle> buildParticleIndex() {
            Particle[] values = Particle.values();
            Map<String, Particle> map = new HashMap<>(values.length * 2);
            for (Particle p : values) {
                map.put(p.name().toLowerCase(Locale.ROOT), p);
            }
            return Map.copyOf(map);
        }

        static @Nullable Particle resolveParticle(@Nullable String rawName) {
            if (rawName == null || rawName.isBlank()) {
                return null;
            }
            String norm = rawName.trim().toLowerCase(Locale.ROOT);
            if (norm.startsWith("minecraft:")) {
                norm = norm.substring("minecraft:".length());
            }
            return PARTICLES.get(norm);
        }

        private static @Nullable ActionOp parseSound(String[] t, ParseCtx ctx) {
            if (!ctx.global().soundEnabled() || ctx.global().soundVolumeScale() <= 0.0F) {
                return null;
            }
            if (t.length < 2) {
                ctx.diag().warn(ctx.span(), ctx.path(), "Action '" + ctx.actionId() + "' sound directive missing sound name");
                return null;
            }
            Key key = parseSoundKey(t[1]);
            if (key == null) {
                ctx.diag().warn(ctx.span(), ctx.path(), "Action '" + ctx.actionId() + "' invalid sound key '" + t[1] + "'");
                return null;
            }
            float vol = (t.length >= 3 ? parseFloat(t[2], 0.7F) : 0.7F) * ctx.global().soundVolumeScale();
            float pitch = t.length >= 4 ? parseFloat(t[3], 1.0F) : 1.0F;
            return new SoundOp(Sound.sound(key, Sound.Source.NEUTRAL, Math.max(0.0F, vol), Math.max(0.1F, Math.min(2.0F, pitch))));
        }

        private static @Nullable ActionOp parseParticle(String[] t, ParseCtx ctx) {
            if (!ctx.global().particleEnabled() || ctx.global().particleCountScale() <= 0.0F) {
                return null;
            }
            if (t.length < 2) {
                ctx.diag().warn(ctx.span(), ctx.path(), "Action '" + ctx.actionId() + "' particle directive missing type");
                return null;
            }
            Particle particle = resolveParticle(t[1]);
            if (particle == null) {
                ctx.diag().warn(ctx.span(), ctx.path(), "Action '" + ctx.actionId() + "' unknown particle '" + t[1] + "'");
                return null;
            }
            double[] vec = {0.0D, 0.25D, 0.0D};
            float[] cs = {1.0F, 0.1F};
            for (int i = 2; i < t.length; i++) {
                parseParticleArg(t[i], vec, cs);
            }
            int scaled = Math.max(1, Math.round(cs[0] * ctx.global().particleCountScale()));
            return new ParticleOp(ParticleFx.ParticleSpec.of(particle),
                    new ParticleFx.BurstStyle(scaled, cs[1], cs[1], cs[1], 0.02F), vec[0], vec[1], vec[2]);
        }

        private static void parseParticleArg(String arg, double[] vec, float[] cs) {
            if (arg.startsWith("count=")) {
                cs[0] = Math.max(1, parseInt(arg.substring(6), 1));
            } else if (arg.startsWith("spread=")) {
                cs[1] = Math.max(0.0F, parseFloat(arg.substring(7), 0.1F));
            } else if (arg.indexOf(',') >= 0) {
                String[] xyz = arg.split(",");
                if (xyz.length >= 3) {
                    vec[0] = parseDouble(xyz[0], 0.0D);
                    vec[1] = parseDouble(xyz[1], 0.25D);
                    vec[2] = parseDouble(xyz[2], 0.0D);
                }
            }
        }

        private static @Nullable ActionOp parsePose(String[] t, ParseCtx ctx) {
            if (t.length < 2) {
                return null;
            }
            if ("reset".equalsIgnoreCase(t[1])) {
                return new PoseOp(null);
            }
            try {
                return new PoseOp(Pose.valueOf(t[1].toUpperCase(Locale.ROOT)));
            } catch (IllegalArgumentException ignored) {
                ctx.diag().warn(ctx.span(), ctx.path(), "Action '" + ctx.actionId() + "' unknown pose '" + t[1] + "'");
                return null;
            }
        }

        private static @Nullable ActionOp parseTrait(String[] t, ParseCtx ctx) {
            if (t.length < 2) {
                return null;
            }
            String token = t[1].trim().toLowerCase(Locale.ROOT);
            if ("reset".equals(token)) {
                return new TraitOp(null, false, true);
            }
            if ("elytra_flying".equals(token) || "elytra=true".equals(token)) {
                return new TraitOp(null, true, false);
            }
            SpeciesTraitCatalog.PetTrait trait = SpeciesTraitCatalog.lookup(token);
            if (trait == null) {
                ctx.diag().warn(ctx.span(), ctx.path(), "Action '" + ctx.actionId() + "' unknown semantic trait '" + t[1] + "'");
                return null;
            }
            return new TraitOp(trait, false, false);
        }

        private static @Nullable ActionOp parseStatus(String[] t, ParseCtx ctx) {
            if (t.length < 2) {
                return null;
            }
            StatusDef def = STATUSES.get(t[1].trim().toUpperCase(Locale.ROOT));
            if (def == null) {
                ctx.diag().warn(ctx.span(), ctx.path(), "Action '" + ctx.actionId() + "' unknown entity status '" + t[1] + "'");
                return null;
            }
            return new StatusOp(SceneAction.entityEvent(def.eventId()), def.allowed());
        }

        private static @Nullable ActionOp parseAnim(String[] t, ParseCtx ctx) {
            if (t.length < 2) {
                return null;
            }
            SceneAction anim = ANIMS.get(t[1].trim().toUpperCase(Locale.ROOT));
            if (anim == null) {
                ctx.diag().warn(ctx.span(), ctx.path(), "Action '" + ctx.actionId() + "' unknown animation '" + t[1] + "'");
                return null;
            }
            return new AnimOp(anim);
        }

        private static @Nullable ActionOp parseEquip(String[] t, ParseCtx ctx) {
            if (t.length < 3) {
                return null;
            }
            EquipmentSlot slot = EntityCapabilityTable.parseEquipmentSlot(t[1]);
            if (slot == null) {
                ctx.diag().warn(ctx.span(), ctx.path(), "Action '" + ctx.actionId() + "' invalid equip slot '" + t[1] + "'");
                return null;
            }
            String token = t[2].trim();
            if ("clear".equalsIgnoreCase(token)) {
                return new EquipOp(slot, null, null);
            }
            if (token.indexOf(':') >= 0) {
                return new EquipOp(slot, null, token);
            }
            Material mat = Material.matchMaterial(token);
            if (mat == null) {
                ctx.diag().warn(ctx.span(), ctx.path(), "Action '" + ctx.actionId() + "' unknown equip material '" + token + "'");
                return null;
            }
            return new EquipOp(slot, mat, null);
        }

        private static @Nullable ActionOp parseLimb(String[] t, ParseCtx ctx) {
            if (t.length < 3) {
                return null;
            }
            try {
                LimbPart part = LimbPart.valueOf(t[1].trim().toUpperCase(Locale.ROOT));
                String[] xyz = t[2].split(",");
                if (xyz.length < 3) {
                    return null;
                }
                return new LimbOp(part, parseFloat(xyz[0], 0.0F), parseFloat(xyz[1], 0.0F), parseFloat(xyz[2], 0.0F));
            } catch (IllegalArgumentException ignored) {
                ctx.diag().warn(ctx.span(), ctx.path(), "Action '" + ctx.actionId() + "' invalid limb directive '" + t[1] + "'");
                return null;
            }
        }

        private static ActionOp parseDisplay(String[] t, ParseCtx ctx) {
            float[] sr = {1.0F, 1.0F, 1.0F, 0.0F, 0.0F, 0.0F, 1.0F};
            int interp = 4;
            boolean reset = false;
            for (int i = 1; i < t.length; i++) {
                String arg = t[i];
                if ("reset".equalsIgnoreCase(arg)) {
                    reset = true;
                } else if (arg.startsWith("interp=")) {
                    interp = Math.max(0, Math.min(40, parseInt(arg.substring(7), 4)));
                } else {
                    parseDisplayVec(arg, sr);
                }
            }
            return new DisplayOp(sr[0], sr[1], sr[2], sr[3], sr[4], sr[5], sr[6], interp, reset);
        }

        private static void parseDisplayVec(String arg, float[] sr) {
            if (arg.startsWith("scale=")) {
                String[] s = arg.substring(6).split(",");
                sr[0] = parseFloat(s[0], 1.0F);
                sr[1] = s.length >= 3 ? parseFloat(s[1], 1.0F) : sr[0];
                sr[2] = s.length >= 3 ? parseFloat(s[2], 1.0F) : sr[0];
            } else if (arg.startsWith("rot=")) {
                String[] r = arg.substring(4).split(",");
                if (r.length >= 4) {
                    sr[3] = parseFloat(r[0], 0.0F);
                    sr[4] = parseFloat(r[1], 0.0F);
                    sr[5] = parseFloat(r[2], 0.0F);
                    sr[6] = parseFloat(r[3], 1.0F);
                }
            }
        }
    }
}
