package com.aether.pets.app.action;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlFieldReader;
import com.aether.core.config.YamlInheritance;
import com.aether.core.config.YamlNode;
import com.aether.core.config.YamlSection;
import com.aether.engine.fx.YamlFxCodec;
import com.aether.engine.particle.ParticleBudget;
import com.aether.engine.particle.ParticleFx;
import com.aether.engine.scene.EntityStatePatch;
import com.aether.pets.api.PetAction;
import com.aether.pets.app.appearance.PetTemplateLoader;
import com.aether.pets.app.appearance.SpeciesTraitCatalog;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import org.bukkit.Particle;
import org.bukkit.entity.EntityType;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Compiles action YAML packs with {@link YamlInheritance#resolvePack} inheritance into immutable
 * {@link CompiledAction} plans and batches referenced species-trait {@link EntityStatePatch} overlays.
 */
public final class ActionDslCompiler {

    /** Native spatial/combat action descriptors configured from YAML. */
    public sealed interface NativeSpec permits NativeSpec.CuriousLook, NativeSpec.DashStrike {
        record CuriousLook(double radius) implements NativeSpec {}

        record DashStrike(
                int windupTicks, int strikeTicks, int recoverTicks,
                double lungeDistance, double lungeAhead,
                @Nullable Sound strikeSound, ParticleFx.@Nullable ParticleSpec strikeParticle
        ) implements NativeSpec {}
    }

    /** Movement rules fixed at action compilation. */
    public record MovementRules(boolean suppressBobbing, boolean blockingMovement, boolean stopOnOwnerMove) {}

    /** Operations and motion tracks indexed by playback tick. */
    public record Timeline(int[] timelineTicks, ActionOp[][] timelineOps, ActionOp.RepeatRule[] repeats,
                           ActionMotion[] motions, @Nullable NativeSpec nativeSpec) {}

    /** Immutable AOT-compiled action script ready for allocation-lean shard execution. */
    public record CompiledAction(
            String id,
            PetAction.Category category,
            int priority,
            Component description,
            int durationTicks,
            MovementRules movement,
            @Nullable Set<EntityType> allowedEntities,
            Timeline timeline
    ) {
        public boolean supports(EntityType type) {
            return allowedEntities == null || allowedEntities.contains(type);
        }

        public boolean isSustained() {
            return durationTicks == 0;
        }
    }

    /** Pre-compiled trait overlays keyed by {@link EntityType} and {@link SpeciesTraitCatalog.PetTrait}. */
    public static final class TraitPatchTable {
        public static final TraitPatchTable EMPTY = new TraitPatchTable(Map.of());

        private final Map<EntityType, Map<SpeciesTraitCatalog.PetTrait, EntityStatePatch>> table;

        TraitPatchTable(Map<EntityType, Map<SpeciesTraitCatalog.PetTrait, EntityStatePatch>> table) {
            this.table = table;
        }

        public @Nullable EntityStatePatch find(EntityType type, SpeciesTraitCatalog.PetTrait trait) {
            Map<SpeciesTraitCatalog.PetTrait, EntityStatePatch> inner = table.get(type);
            return inner != null ? inner.get(trait) : null;
        }
    }

    /** Immutable snapshot of all compiled actions paired with decoded {@link ActionTriggers}. */
    public record ActionCatalog(
            Map<String, CompiledAction> byId,
            ActionTriggers triggers,
            long revision
    ) {
        public static final ActionCatalog EMPTY = new ActionCatalog(Map.of(), ActionTriggers.DEFAULT, 0L);

        public @Nullable CompiledAction find(String actionId) {
            return byId.get(actionId.toLowerCase(Locale.ROOT));
        }
    }

    private ActionDslCompiler() {}

    /** Compiles an action pack (excluding {@code triggers.yml}) into an {@link ActionCatalog}. */
    public static ActionCatalog compilePack(
            Map<String, YamlSection> fileSections, long revision, ConfigDiagnostics diag
    ) {
        return compilePack(fileSections, revision, diag, 0.02F);
    }

    public static ActionCatalog compilePack(Map<String, YamlSection> fileSections, long revision,
                                            ConfigDiagnostics diag, float speed) {
        YamlSection triggerSec = fileSections.get("triggers");
        if (triggerSec == null) {
            triggerSec = fileSections.get("triggers.yml");
        }
        ActionTriggers triggers = triggerSec != null
                ? ActionTriggers.CODEC.decode(triggerSec, diag) : ActionTriggers.DEFAULT;
        if (triggers == null) {
            triggers = ActionTriggers.DEFAULT;
        }
        var g = triggers.global();
        var global = new ActionTriggers.GlobalSettings(g.soundEnabled(), g.soundVolumeScale(),
                g.particleEnabled(), g.particleCountScale(), speed);
        triggers = new ActionTriggers(global, triggers.idle(), triggers.interaction(), triggers.reactions(), triggers.speciesRoutes());
        return compileFiles(fileSections, triggers, revision, diag);
    }

    private static ActionCatalog compileFiles(Map<String, YamlSection> fileSections, ActionTriggers triggers,
                                              long revision, ConfigDiagnostics diag) {
        Map<String, YamlSection> actionFiles = new LinkedHashMap<>(fileSections.size());
        for (var entry : fileSections.entrySet()) {
            String key = entry.getKey().toLowerCase(Locale.ROOT);
            if (!"triggers".equals(key) && !"triggers.yml".equals(key)) {
                actionFiles.put(entry.getKey(), entry.getValue());
            }
        }
        Map<String, YamlSection> resolved = YamlInheritance.resolvePack(actionFiles, "actions", true, diag);
        Map<String, CompiledAction> compiled = new LinkedHashMap<>(resolved.size());
        for (var entry : resolved.entrySet()) {
            YamlNode node = entry.getValue().asNode();
            if (!(node instanceof YamlNode.Mapping map)) {
                diag.error(node.span(), node.path(), "Expected YAML mapping for action '" + entry.getKey() + "'");
                continue;
            }
            CompiledAction action = compileOne(entry.getKey(), map, triggers.global(), diag);
            if (action != null) {
                compiled.put(entry.getKey(), action);
            }
        }
        return new ActionCatalog(
                compiled.isEmpty() ? Map.of() : Collections.unmodifiableMap(compiled), triggers, revision
        );
    }

    /** Batches all unique {@code (EntityType, PetTrait)} overlays used by {@code catalog} in one tick hop. */
    private static @Nullable CompiledAction compileOne(
            String id, YamlNode.Mapping node, ActionTriggers.GlobalSettings global, ConfigDiagnostics diag
    ) {
        YamlFieldReader r = node.reader(diag);
        PetAction.Category category = r.opt("category", YamlCodec.enumOf(PetAction.Category.class), PetAction.Category.EMOTE);
        int priority = r.opt("priority", YamlCodec.intRange(0, 1_000), category.priority());
        String description = r.opt("description", YamlCodec.STRING, "");
        Component desc = description.isBlank() ? Component.translatable("aether.pets.descriptions." + id).fallback(id)
                : Component.text(description);
        int duration = r.opt("duration", YamlCodec.intRange(0, 12_000), 40);
        boolean suppressBobbing = r.opt("suppress-bobbing", YamlCodec.BOOL, false);
        boolean blocking = r.opt("blocking-movement", YamlCodec.BOOL, false);
        boolean stopOnMove = hasOwnerMoved(id, r.opt("stop-when", YamlCodec.STRING_LIST, List.of()),
                node.span(), node.fullPath("stop-when"), diag);
        Set<EntityType> allowed = parseEntities(id, r.opt("entities", YamlCodec.STRING_LIST, List.of()),
                node.span(), node.fullPath("entities"), diag);
        List<TimelineEntry> timeline = parseTimeline(id, r.optMapping("timeline"), global, diag);
        ActionOp.RepeatRule[] repeats = parseRepeats(id, r.optSeq("repeat"), global, diag);
        int motionDefaultEnd = duration > 0 ? duration : Integer.MAX_VALUE;
        ActionMotion[] motions = parseMotions(id, r.optSeq("motion"), motionDefaultEnd, diag);
        NativeSpec nativeSpec = parseNative(r, global, diag);
        int[] ticks = new int[timeline.size()];
        ActionOp[][] ops = new ActionOp[timeline.size()][];
        for (int idx = 0; idx < timeline.size(); idx++) {
            ticks[idx] = timeline.get(idx).tick();
            ops[idx] = timeline.get(idx).ops();
        }
        return new CompiledAction(id, category, priority, desc, duration,
                new MovementRules(suppressBobbing, blocking, stopOnMove), allowed,
                new Timeline(ticks, ops, repeats, motions, nativeSpec));
    }

    private record TimelineEntry(int tick, ActionOp[] ops) {}

    private static boolean hasOwnerMoved(
            String id, List<String> stopWhen, com.aether.core.config.SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        boolean stopOnMove = false;
        for (String token : stopWhen) {
            if ("OWNER_MOVED".equalsIgnoreCase(token.trim())) {
                stopOnMove = true;
            } else {
                diag.error(span, path, "Unknown stop-when token '" + token + "' in action '" + id + "'");
            }
        }
        return stopOnMove;
    }

    private static @Nullable Set<EntityType> parseEntities(
            String id, List<String> raw, com.aether.core.config.SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        if (raw.isEmpty()) {
            return null;
        }
        EnumSet<EntityType> set = EnumSet.noneOf(EntityType.class);
        for (String name : raw) {
            EntityType type = PetTemplateLoader.resolveEntityType(name);
            if (type == null) {
                diag.error(span, path, "Unknown entity type '" + name + "' in action '" + id + "'");
            } else {
                set.add(type);
            }
        }
        return set.isEmpty() ? Set.of() : Collections.unmodifiableSet(set);
    }

    private static List<TimelineEntry> parseTimeline(
            String id, YamlNode.@Nullable Mapping node, ActionTriggers.GlobalSettings global, ConfigDiagnostics diag
    ) {
        if (node == null || node.isEmpty()) {
            return List.of();
        }
        List<TimelineEntry> out = new ArrayList<>(node.entries().size());
        for (var e : node.entries().entrySet()) {
            int tick;
            try {
                tick = Integer.parseInt(e.getKey().trim());
            } catch (NumberFormatException ignored) {
                diag.error(e.getValue().span(), e.getValue().path(), "Invalid timeline tick '" + e.getKey() + "' in '" + id + "'");
                continue;
            }
            if (tick < 0) {
                diag.error(e.getValue().span(), e.getValue().path(), "Timeline tick must be >= 0 in '" + id + "': " + tick);
                continue;
            }
            if (!(e.getValue() instanceof YamlNode.Seq seq)) {
                diag.error(e.getValue().span(), e.getValue().path(), "Expected timeline list for tick " + tick + " in '" + id + "'");
                continue;
            }
            List<ActionOp> ops = new ArrayList<>(seq.size());
            for (int i = 0, n = seq.size(); i < n; i++) {
                YamlNode item = seq.get(i);
                if (!(item instanceof YamlNode.Scalar s)) {
                    diag.error(item.span(), item.path(), "Expected scalar action directive in '" + id + "'");
                    continue;
                }
                ActionOp op = ActionOp.compileLine(id, s.asString(), s.path(), s.span(), global, diag);
                if (op != null) {
                    ops.add(op);
                }
            }
            if (!ops.isEmpty()) {
                out.add(new TimelineEntry(tick, ops.toArray(ActionOp[]::new)));
            }
        }
        out.sort(Comparator.comparingInt(TimelineEntry::tick));
        return out;
    }

    private static ActionOp.RepeatRule[] parseRepeats(
            String id, YamlNode.@Nullable Seq seq, ActionTriggers.GlobalSettings global, ConfigDiagnostics diag
    ) {
        if (seq == null || seq.isEmpty()) {
            return new ActionOp.RepeatRule[0];
        }
        List<ActionOp.RepeatRule> out = new ArrayList<>(seq.size());
        for (int i = 0, n = seq.size(); i < n; i++) {
            YamlNode item = seq.get(i);
            if (!(item instanceof YamlNode.Mapping m)) {
                diag.error(item.span(), item.path(), "Expected mapping for repeat entry in '" + id + "'");
                continue;
            }
            YamlFieldReader r = m.reader(diag);
            int every = r.opt("every", YamlCodec.intRange(1, 1_200), 10);
            double orbitR = r.opt("orbit-radius", YamlCodec.DOUBLE, 0.0D);
            double orbitSpd = r.opt("orbit-speed", YamlCodec.DOUBLE, 0.25D);
            String rawDo = r.opt("do", YamlCodec.STRING, "");
            ActionOp op = ActionOp.compileLine(id, rawDo, m.fullPath("do"), m.span(), global, diag);
            if (op != null) {
                out.add(new ActionOp.RepeatRule(every, orbitR, orbitSpd, op));
            }
        }
        return out.toArray(ActionOp.RepeatRule[]::new);
    }

    private static ActionMotion[] parseMotions(
            String id, YamlNode.@Nullable Seq seq, int defaultEnd, ConfigDiagnostics diag
    ) {
        if (seq == null || seq.isEmpty()) {
            return new ActionMotion[0];
        }
        List<ActionMotion> out = new ArrayList<>(seq.size());
        for (int i = 0, n = seq.size(); i < n; i++) {
            YamlNode item = seq.get(i);
            if (!(item instanceof YamlNode.Mapping m)) {
                diag.error(item.span(), item.path(), "Expected mapping for motion entry in '" + id + "'");
                continue;
            }
            ActionMotion seg = ActionMotion.compile(id, m, defaultEnd, diag);
            if (seg != null) {
                out.add(seg);
            }
        }
        return out.toArray(ActionMotion[]::new);
    }

    private static @Nullable NativeSpec parseNative(
            YamlFieldReader r, ActionTriggers.GlobalSettings global, ConfigDiagnostics diag
    ) {
        String name = r.optNullable("native", YamlCodec.NON_BLANK_STRING);
        if (name == null) {
            return null;
        }
        String norm = name.trim().toLowerCase(Locale.ROOT);
        if ("curious_look".equals(norm)) {
            return new NativeSpec.CuriousLook(r.opt("radius", YamlCodec.doubleRange(1.5D, 32.0D), 6.0D));
        }
        if ("dash_strike".equals(norm)) {
            return parseDashStrike(r, global, diag);
        }
        diag.error(r.mapping().span(), r.mapping().fullPath("native"), "Unknown native action '" + name + "'");
        return null;
    }

    private static NativeSpec.DashStrike parseDashStrike(
            YamlFieldReader r, ActionTriggers.GlobalSettings global, ConfigDiagnostics diag
    ) {
        String rawSound = r.optNullable("sound", YamlCodec.STRING);
        Key sk = com.aether.pets.app.config.PetsVisualConfig.parseSoundKey(rawSound);
        if (rawSound != null && !rawSound.isBlank() && sk == null) {
            diag.error(r.mapping().span(), r.mapping().fullPath("sound"), "Invalid dash_strike sound key '" + rawSound + "'");
        }
        Sound sound = (sk != null && global.soundEnabled() && global.soundVolumeScale() > 0.0F)
                ? Sound.sound(sk, Sound.Source.NEUTRAL, 0.75F * global.soundVolumeScale(), 1.3F) : null;
        String rawParticle = r.optNullable("particle", YamlCodec.STRING);
        Particle p = YamlFxCodec.matchParticle(rawParticle);
        if (rawParticle != null && !rawParticle.isBlank() && p == null) {
            diag.error(r.mapping().span(), r.mapping().fullPath("particle"), "Invalid dash_strike particle '" + rawParticle + "'");
        }
        ParticleFx.ParticleSpec pSpec = (p != null && global.particleEnabled() && global.particleCountScale() > 0.0F)
                ? new ParticleFx.ParticleSpec(p, null, 24.0D, ParticleBudget.Priority.DECORATIVE) : null;
        return new NativeSpec.DashStrike(
                r.opt("windup", YamlCodec.intRange(1, 100), 6),
                r.opt("strike", YamlCodec.intRange(2, 100), 10),
                r.opt("recover", YamlCodec.intRange(1, 100), 10),
                r.opt("lunge", YamlCodec.doubleRange(0.1D, 4.0D), 0.85D),
                r.opt("lunge-ahead", YamlCodec.doubleRange(0.5D, 12.0D), 3.0D),
                sound, pSpec
        );
    }

}
