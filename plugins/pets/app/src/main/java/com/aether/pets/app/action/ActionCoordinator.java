package com.aether.pets.app.action;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.ConfigDirectoryHandle;
import com.aether.core.config.YamlSection;
import com.aether.core.config.YamlSync;
import com.aether.core.registry.AetherRegistry;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.scene.EntityStatePatch;
import com.aether.pets.api.PetAction;
import com.aether.pets.app.action.ActionDslCompiler.ActionCatalog;
import com.aether.pets.app.action.ActionDslCompiler.CompiledAction;
import com.aether.pets.app.action.ActionDslCompiler.TraitPatchTable;
import com.aether.pets.app.appearance.SpeciesTraitCatalog;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Pose;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;

/**
 * Owns reloadable {@code actions/*.yml} and {@code triggers.yml} packs, compiled trait overlays,
 * species routing lookup, and resolution against custom {@link AetherRegistry} {@link PetAction}s.
 */
public final class ActionCoordinator {

    /** Categorized action IDs supported by a target entity type for commands and listings. */
    public record EntityActionList(List<String> speciesActions, List<String> generalActions) {}

    private final AetherRegistry<PetAction.Factory> spiRegistry;
    private final ConfigDirectoryHandle<YamlSection> handle;
    private final com.aether.gameplay.player.PlayerVisibilityService visibility;

    private volatile ActionCatalog catalog = ActionCatalog.EMPTY;
    private volatile TraitPatchTable traitPatches = TraitPatchTable.EMPTY;

    public ActionCoordinator(AetherPlugin owner, Path dataDir, AetherRegistry<PetAction.Factory> spiRegistry, float speed,
                             com.aether.gameplay.player.PlayerVisibilityService visibility) {
        this.visibility = visibility;
        this.spiRegistry = spiRegistry;
        this.handle = ConfigDirectoryHandle.<YamlSection>builder("pets-actions", dataDir.resolve("actions"), (id, root, diag) -> root)
                .defaultFile("general.yml", () -> owner.getResource("actions/general.yml"))
                .defaultFile("species.yml", () -> owner.getResource("actions/species.yml"))
                .defaultFile("reactions.yml", () -> owner.getResource("actions/reactions.yml"))
                .defaultFile("custom.yml", () -> owner.getResource("actions/custom.yml"))
                .defaultFile("triggers.yml", () -> owner.getResource("actions/triggers.yml"))
                .syncMode(YamlSync.SyncMode.MERGE_MISSING)
                .errorPolicy(ConfigDirectoryHandle.ErrorPolicy.FAIL_FAST_ALL)
                .build();
        ConfigDiagnostics diagnostics = new ConfigDiagnostics();
        this.catalog = ActionDslCompiler.compilePack(handle.get(), 1, diagnostics, speed);
        diagnostics.throwIfErrors("pet actions");
        if (diagnostics.hasWarnings()) throw new IllegalArgumentException(diagnostics.formatReport());
    }

    public ConfigDirectoryHandle<YamlSection> directoryHandle() { return handle; }
    public ActionCatalog catalog() { return catalog; }
    public ActionTriggers triggers() { return catalog.triggers(); }
    public Set<String> actionIds() { return catalog.byId().keySet(); }

    public @Nullable EntityStatePatch traitPatch(EntityType type, SpeciesTraitCatalog.PetTrait trait) {
        return traitPatches.find(type, trait);
    }

    /** Resolves exactly one candidate for both scripted and extension actions. */
    public PetAction.Result start(ActionStateMachine machine, String id, EntityType type, int priority) {
        String routed = catalog.triggers().resolveRoute(id, type, ThreadLocalRandom.current());
        var action = catalog.find(routed);
        if (action != null) return machine.startCompiled(action, priority);
        var factory = spiRegistry.find(routed);
        if (factory == null) return PetAction.Result.NOT_FOUND;
        return factory.supports(type) ? machine.startSpi(factory.create(type), priority) : PetAction.Result.UNSUPPORTED;
    }

    public boolean canExecute(String id, EntityType type) {
        var routes = catalog.triggers().speciesRoutes().get(id.toLowerCase(java.util.Locale.ROOT));
        var pool = routes == null ? null : routes.get(type);
        if (pool == null || pool.isEmpty()) return supports(id, type);
        for (int i = 0; i < pool.size(); i++) {
            if (!supports(pool.idAt(i), type)) return false;
        }
        return true;
    }

    public boolean supports(String id, EntityType type) {
        var action = catalog.find(id);
        if (action != null) return action.supports(type);
        var factory = spiRegistry.find(id);
        return factory != null && factory.supports(type);
    }

    /** Lists all compiled and SPI actions compatible with {@code entityType}. */
    public EntityActionList actionsForEntity(EntityType entityType) {
        List<String> species = new ArrayList<>();
        List<String> general = new ArrayList<>();
        for (CompiledAction action : catalog.byId().values()) {
            if (!action.supports(entityType)) {
                continue;
            }
            if (action.allowedEntities() != null) {
                species.add(action.id());
            } else {
                general.add(action.id());
            }
        }
        for (String spiId : spiRegistry.primaryKeyPaths()) {
            PetAction.Factory spi = spiRegistry.find(spiId);
            if (spi != null && spi.supports(entityType)) {
                general.add(spiId);
            }
        }
        Collections.sort(species);
        Collections.sort(general);
        return new EntityActionList(List.copyOf(species), List.copyOf(general));
    }

    /** Convenience helper resolving a requested action ID case-insensitively. */
    public boolean exists(String actionId) {
        String lower = actionId.toLowerCase(Locale.ROOT);
        return catalog.find(lower) != null || spiRegistry.contains(lower);
    }

    /** Appends the action overlays to the revision's single native compilation batch. */
    public Consumer<List<EntityStatePatch>> prepare(List<EntityStatePatch.CompileRequest> requests, Consumer<String> warnings) {
        int offset = requests.size();
        List<TraitSlot> slots = new ArrayList<>();
        Map<EntityType, EnumSet<SpeciesTraitCatalog.PetTrait>> seen = new EnumMap<>(EntityType.class);
        for (CompiledAction action : catalog.byId().values()) {
            collectActionTraits(action, seen, requests, slots, warnings);
        }
        for (var type : EntityType.values()) {
            var trait = SpeciesTraitCatalog.poseTrait(type, org.bukkit.entity.Pose.SLEEPING);
            if (trait != null) queueTrait(null, trait, seen, requests, slots, warnings);
            var sit = SpeciesTraitCatalog.poseTrait(type, org.bukkit.entity.Pose.SITTING);
            if (sit != null) queueTrait(null, sit, seen, requests, slots, warnings);
        }
        return patches -> {
            EnumMap<EntityType, EnumMap<SpeciesTraitCatalog.PetTrait, EntityStatePatch>> built = new EnumMap<>(EntityType.class);
            int n = slots.size();
            for (int i = 0; i < n; i++) {
                TraitSlot s = slots.get(i);
                built.computeIfAbsent(s.type(), k -> new EnumMap<>(SpeciesTraitCatalog.PetTrait.class)).put(s.trait(), patches.get(offset + i));
            }
            Map<EntityType, Map<SpeciesTraitCatalog.PetTrait, EntityStatePatch>> imm = new EnumMap<>(EntityType.class);
            built.forEach((k, v) -> imm.put(k, Collections.unmodifiableMap(v)));
            traitPatches = new TraitPatchTable(Collections.unmodifiableMap(imm));
        };
    }

    private static void collectActionTraits(
            CompiledAction action,
            Map<EntityType, EnumSet<SpeciesTraitCatalog.PetTrait>> seen,
            List<EntityStatePatch.CompileRequest> requests,
            List<TraitSlot> slots,
            Consumer<String> warnings
    ) {
        for (ActionOp[] ops : action.timeline().timelineOps()) {
            for (ActionOp op : ops) {
                if (op instanceof ActionOp.TraitOp traitOp && traitOp.trait() != null) {
                    queueTrait(action.allowedEntities(), traitOp.trait(), seen, requests, slots, warnings);
                }
            }
        }
        for (ActionOp.RepeatRule rule : action.timeline().repeats()) {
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

    private record TraitSlot(EntityType type, SpeciesTraitCatalog.PetTrait trait) {}

    public @Nullable EntityStatePatch overlay(EntityType type, ActionHost.ActionVisualState state) {
        var trait = state.trait == null ? SpeciesTraitCatalog.poseTrait(type, state.pose) : state.trait;
        return trait == null ? null : traitPatch(type, trait);
    }

    private volatile Map<ItemSpec, ItemStack> equipment = Map.of();

    boolean visible(UUID viewer, UUID candidate) {
        return visibility.isPubliclyVisibleAsync(candidate) && visibility.canSeeAsync(viewer, candidate);
    }

    @Nullable ItemStack item(ItemSpec spec) { return equipment.get(spec); }

    public void prepareItems(ItemRegistry items) {
        var next = new java.util.IdentityHashMap<ItemSpec, ItemStack>();
        for (var action : catalog.byId().values()) {
            for (var timeline : action.timeline().timelineOps()) {
                for (var op : timeline) prepareItem(op, items, next);
            }
            for (var rule : action.timeline().repeats()) prepareItem(rule.op(), items, next);
        }
        equipment = next;
    }

    private void prepareItem(ActionOp op, ItemRegistry registry, Map<ItemSpec, ItemStack> next) {
        if (!(op instanceof ActionOp.EquipOp equip) || equip.item() == null) return;
        var spec = equip.item();
        ItemStack stack = spec.customItemId() == null ? equipment.get(spec) : null;
        if (stack == null) stack = spec.build(registry, null, null, null);
        if (stack.isEmpty()) throw new IllegalArgumentException("Unknown equipment " + spec.customItemId());
        next.put(spec, stack);
    }
}
