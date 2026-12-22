package com.aether.pets.app.action;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlFieldReader;
import com.aether.core.config.YamlInheritance;
import com.aether.core.config.YamlNode;
import com.aether.core.config.YamlSection;
import com.aether.engine.particle.ParticleFx;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.scene.EntityStatePatch;
import com.aether.pets.api.PetAction;
import com.aether.pets.app.appearance.PetTemplateLoader;
import com.aether.pets.app.appearance.SpeciesTraitCatalog;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.entity.EntityType;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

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

    /** Immutable AOT-compiled action script ready for allocation-lean shard execution. */
    public record CompiledAction(
            String id,
            PetAction.Category category,
            int priority,
            String description,
            int durationTicks,
            boolean suppressBobbing,
            boolean blockingMovement,
            boolean stopOnOwnerMove,
            @Nullable Set<EntityType> allowedEntities,
            int[] timelineTicks,
            ActionOp[][] timelineOps,
            ActionOp.RepeatRule[] repeats,
            ActionMotion[] motions,
            @Nullable NativeSpec nativeSpec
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

        private TraitPatchTable(Map<EntityType, Map<SpeciesTraitCatalog.PetTrait, EntityStatePatch>> table) {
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

        public @Nullable CompiledAction find(@Nullable String actionId) {
            return actionId == null ? null : byId.get(actionId.toLowerCase(Locale.ROOT));
        }
    }

    private ActionDslCompiler() {}

    /** Compiles an action pack (excluding {@code triggers.yml}) into an {@link ActionCatalog}. */
    public static ActionCatalog compilePack(
            Map<String, YamlSection> fileSections, long revision, ConfigDiagnostics diag
    ) {
        YamlSection triggerSec = fileSections.get("triggers");
        if (triggerSec == null) {
            triggerSec = fileSections.get("triggers.yml");
        }
        ActionTriggers triggers = triggerSec != null
                ? ActionTriggers.CODEC.decode(triggerSec, diag) : ActionTriggers.DEFAULT;
        if (triggers == null) {
            triggers = ActionTriggers.DEFAULT;
        }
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
    public static CompletableFuture<TraitPatchTable> compileTraitPatchesAsync(
            AetherScheduler scheduler, @Nullable World world, ActionCatalog catalog, Consumer<String> warnings
    ) {
        List<EntityStatePatch.CompileRequest> requests = new ArrayList<>();
        List<TraitSlot> slots = new ArrayList<>();
        Map<EntityType, EnumSet<SpeciesTraitCatalog.PetTrait>> seen = new EnumMap<>(EntityType.class);
        for (CompiledAction action : catalog.byId().values()) {
            collectActionTraits(action, seen, requests, slots, warnings);
        }
        if (requests.isEmpty()) {
            return CompletableFuture.completedFuture(TraitPatchTable.EMPTY);
        }
        return EntityStatePatch.compileBatchAsync(scheduler, world, requests).thenApply(patches -> {
            EnumMap<EntityType, EnumMap<SpeciesTraitCatalog.PetTrait, EntityStatePatch>> built = new EnumMap<>(EntityType.class);
            int n = Math.min(patches.size(), slots.size());
            for (int i = 0; i < n; i++) {
                TraitSlot s = slots.get(i);
                built.computeIfAbsent(s.type(), k -> new EnumMap<>(SpeciesTraitCatalog.PetTrait.class)).put(s.trait(), patches.get(i));
            }
            Map<EntityType, Map<SpeciesTraitCatalog.PetTrait, EntityStatePatch>> imm = new EnumMap<>(EntityType.class);
            built.forEach((k, v) -> imm.put(k, Collections.unmodifiableMap(v)));
            return new TraitPatchTable(Collections.unmodifiableMap(imm));
        });
    }

    private static void collectActionTraits(
            CompiledAction action,
            Map<EntityType, EnumSet<SpeciesTraitCatalog.PetTrait>> seen,
            List<EntityStatePatch.CompileRequest> requests,
            List<TraitSlot> slots,
            Consumer<String> warnings
    ) {
        for (ActionOp[] ops : action.timelineOps()) {
            for (ActionOp op : ops) {
                if (op instanceof ActionOp.TraitOp traitOp && traitOp.trait() != null) {
                    queueTrait(action.allowedEntities(), traitOp.trait(), seen, requests, slots, warnings);
                }
            }
        }
        for (ActionOp.RepeatRule rule : action.repeats()) {
            if (rule.op() instanceof ActionOp.TraitOp traitOp && traitOp.trait() != null) {
                queueTrait(action.allowedEntities(), traitOp.trait(), seen, requests, slots, warnings);
            }
        }
    }

    private static void queueTrait(
            @Nullable Set<EntityType> actionEntities,
            SpeciesTraitCatalog.PetTrait trait,
            Map<EntityType, EnumSet<SpeciesTraitCatalog.PetTrait>> seen,
            List<EntityStatePatch.CompileRequest> requests,
            List<TraitSlot> slots,
            Consumer<String> warnings
    ) {
        Set<EntityType> targets = SpeciesTraitCatalog.allowedEntities(trait);
        if (targets == null) {
            targets = actionEntities;
        }
        if (targets == null) {
            return;
        }
        for (EntityType type : targets) {
            EnumSet<SpeciesTraitCatalog.PetTrait> set = seen.computeIfAbsent(type, k -> EnumSet.noneOf(SpeciesTraitCatalog.PetTrait.class));
            if (!set.add(trait)) {
                continue;
            }
            EntityStatePatch.Builder b = EntityStatePatch.builder(type).onWarning(warnings);
            SpeciesTraitCatalog.applyTrait(b, trait);
            requests.add(b.toRequest());
            slots.add(new TraitSlot(type, trait));
        }
    }

    private static @Nullable CompiledAction compileOne(
            String id, YamlNode.Mapping node, ActionTriggers.GlobalSettings global, ConfigDiagnostics diag
    ) {
        YamlFieldReader r = node.reader(diag);
        PetAction.Category category = r.opt("category", YamlCodec.enumOf(PetAction.Category.class), PetAction.Category.EMOTE);
        int priority = r.opt("priority", YamlCodec.intRange(0, 1_000), category.priority());
        String desc = r.opt("description", YamlCodec.STRING, "");
        int duration = r.opt("duration", YamlCodec.intRange(0, 12_000), 40);
        boolean suppressBobbing = r.opt("suppress-bobbing", YamlCodec.BOOL, false);
        boolean blocking = r.opt("blocking-movement", YamlCodec.BOOL, false);
        boolean stopOnMove = hasOwnerMoved(r.opt("stop-when", YamlCodec.STRING_LIST, List.of()));
        Set<EntityType> allowed = parseEntities(r.opt("entities", YamlCodec.STRING_LIST, List.of()));
        List<TimelineEntry> timeline = parseTimeline(id, r.optMapping("timeline"), global, diag);
        ActionOp.RepeatRule[] repeats = parseRepeats(id, r.optSeq("repeat"), global, diag);
        int motionDefaultEnd = duration > 0 ? duration : 40;
        ActionMotion[] motions = parseMotions(id, r.optSeq("motion"), motionDefaultEnd, diag);
        NativeSpec nativeSpec = parseNative(r, global, diag);
        int[] ticks = new int[timeline.size()];
        ActionOp[][] ops = new ActionOp[timeline.size()][];
        for (int idx = 0; idx < timeline.size(); idx++) {
            ticks[idx] = timeline.get(idx).tick();
            ops[idx] = timeline.get(idx).ops();
        }
        return new CompiledAction(id, category, priority, desc, duration, suppressBobbing, blocking,
                stopOnMove, allowed, ticks, ops, repeats, motions, nativeSpec);
    }

    private record TimelineEntry(int tick, ActionOp[] ops) {}

    private static boolean hasOwnerMoved(List<String> stopWhen) {
        for (String token : stopWhen) {
            if ("OWNER_MOVED".equalsIgnoreCase(token.trim())) {
                return true;
            }
        }
        return false;
    }

    private static @Nullable Set<EntityType> parseEntities(List<String> raw) {
        if (raw.isEmpty()) {
            return null;
        }
        EnumSet<EntityType> set = EnumSet.noneOf(EntityType.class);
        for (String name : raw) {
            EntityType type = PetTemplateLoader.resolveEntityType(name);
            if (type != null) {
                set.add(type);
            }
        }
        return set.isEmpty() ? null : Collections.unmodifiableSet(set);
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
                tick = Math.max(0, Integer.parseInt(e.getKey().trim()));
            } catch (NumberFormatException ignored) {
                diag.warn(e.getValue().span(), e.getValue().path(), "Invalid timeline tick '" + e.getKey() + "' in '" + id + "'");
                continue;
            }
            if (!(e.getValue() instanceof YamlNode.Seq seq)) {
                continue;
            }
            List<ActionOp> ops = new ArrayList<>(seq.size());
            for (int i = 0, n = seq.size(); i < n; i++) {
                if (seq.get(i) instanceof YamlNode.Scalar s) {
                    ActionOp op = ActionOp.compileLine(id, s.asString(), s.path(), s.span(), global, diag);
                    if (op != null) {
                        ops.add(op);
                    }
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
            if (!(seq.get(i) instanceof YamlNode.Mapping m)) {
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
            if (seq.get(i) instanceof YamlNode.Mapping m) {
                ActionMotion seg = ActionMotion.compile(id, m, defaultEnd, diag);
                if (seg != null) {
                    out.add(seg);
                }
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
            String rawSound = r.optNullable("sound", YamlCodec.STRING);
            Key sk = ActionOp.parseSoundKey(rawSound);
            Sound sound = (sk != null && global.soundEnabled() && global.soundVolumeScale() > 0.0F)
                    ? Sound.sound(sk, Sound.Source.NEUTRAL, 0.75F * global.soundVolumeScale(), 1.3F) : null;
            Particle p = ActionOp.resolveParticle(r.optNullable("particle", YamlCodec.STRING));
            ParticleFx.ParticleSpec pSpec = (p != null && global.particleEnabled() && global.particleCountScale() > 0.0F)
                    ? ParticleFx.ParticleSpec.of(p) : null;
            return new NativeSpec.DashStrike(
                    r.opt("windup", YamlCodec.intRange(1, 100), 6),
                    r.opt("strike", YamlCodec.intRange(2, 100), 10),
                    r.opt("recover", YamlCodec.intRange(1, 100), 10),
                    r.opt("lunge", YamlCodec.doubleRange(0.1D, 4.0D), 0.85D),
                    r.opt("lunge-ahead", YamlCodec.doubleRange(0.5D, 12.0D), 3.0D),
                    sound, pSpec
            );
        }
        diag.error(r.mapping().span(), r.mapping().fullPath("native"), "Unknown native action '" + name + "'");
        return null;
    }

    private record TraitSlot(EntityType type, SpeciesTraitCatalog.PetTrait trait) {}
}
