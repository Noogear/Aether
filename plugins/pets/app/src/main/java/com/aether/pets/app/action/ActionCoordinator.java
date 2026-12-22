package com.aether.pets.app.action;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.ConfigDirectoryHandle;
import com.aether.core.config.YamlSection;
import com.aether.core.config.YamlSync;
import com.aether.core.registry.TypeRegistry;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.pets.api.PetAction;
import com.aether.pets.app.action.ActionDslCompiler.ActionCatalog;
import com.aether.pets.app.action.ActionDslCompiler.CompiledAction;
import com.aether.pets.app.action.ActionDslCompiler.TraitPatchTable;
import com.aether.pets.app.appearance.SpeciesTraitCatalog;
import com.aether.engine.scene.EntityStatePatch;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.EntityType;
import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Owns reloadable {@code actions/*.yml} and {@code triggers.yml} packs, compiled trait overlays,
 * species routing lookup, and resolution against custom {@link TypeRegistry} {@link PetAction}s.
 */
public final class ActionCoordinator {

    /** Categorized action IDs supported by a target entity type for commands and listings. */
    public record EntityActionList(List<String> speciesActions, List<String> generalActions) {}

    private final AetherPlugin owner;
    private final TypeRegistry<PetAction> spiRegistry;
    private final ConfigDirectoryHandle<YamlSection> handle;
    private final AtomicLong revision = new AtomicLong(0L);

    private volatile ActionCatalog catalog = ActionCatalog.EMPTY;
    private volatile TraitPatchTable traitPatches = TraitPatchTable.EMPTY;

    public ActionCoordinator(AetherPlugin owner, Path dataDir, TypeRegistry<PetAction> spiRegistry) {
        this.owner = owner;
        this.spiRegistry = spiRegistry;
        this.handle = ConfigDirectoryHandle.<YamlSection>builder("pets-actions", dataDir.resolve("actions"), (id, root, diag) -> root)
                .defaultFile("general.yml", () -> owner.getResource("actions/general.yml"))
                .defaultFile("species.yml", () -> owner.getResource("actions/species.yml"))
                .defaultFile("reactions.yml", () -> owner.getResource("actions/reactions.yml"))
                .defaultFile("custom.yml", () -> owner.getResource("actions/custom.yml"))
                .defaultFile("triggers.yml", () -> owner.getResource("actions/triggers.yml"))
                .syncMode(YamlSync.SyncMode.MERGE_MISSING)
                .errorPolicy(ConfigDirectoryHandle.ErrorPolicy.SKIP_INVALID)
                .onCommit(this::rebuild)
                .build();
        rebuild(handle.get());
    }

    public ConfigDirectoryHandle<YamlSection> directoryHandle() { return handle; }
    public ActionCatalog catalog() { return catalog; }
    public ActionTriggers triggers() { return catalog.triggers(); }
    public Set<String> actionIds() { return catalog.byId().keySet(); }

    public @Nullable EntityStatePatch traitPatch(EntityType type, SpeciesTraitCatalog.PetTrait trait) {
        return traitPatches.find(type, trait);
    }

    /** Resolves a possibly species-routed action ID for {@code entityType}. */
    public String resolveRoutedId(String requestedId, EntityType entityType) {
        return catalog.triggers().resolveRoute(requestedId, entityType, ThreadLocalRandom.current());
    }

    /** Looks up a compiled action by ID, applying species routing for {@code entityType}. */
    public @Nullable CompiledAction findCompiled(String requestedId, EntityType entityType) {
        ActionCatalog snap = this.catalog;
        String routed = snap.triggers().resolveRoute(requestedId, entityType, ThreadLocalRandom.current());
        CompiledAction found = snap.find(routed);
        return found != null ? found : snap.find(requestedId);
    }

    public @Nullable PetAction findSpi(String actionId) {
        return spiRegistry.find(actionId);
    }

    /** Returns {@code true} if {@code actionId} exists and supports {@code entityType}. */
    public boolean canExecute(String actionId, EntityType entityType) {
        CompiledAction compiled = findCompiled(actionId, entityType);
        if (compiled != null) {
            return compiled.supports(entityType);
        }
        PetAction spi = spiRegistry.find(actionId);
        return spi != null && spi.supports(entityType);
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
        for (String spiId : spiRegistry.primaryKeys()) {
            PetAction spi = spiRegistry.find(spiId);
            if (spi != null && spi.supports(entityType)) {
                general.add(spiId);
            }
        }
        Collections.sort(species);
        Collections.sort(general);
        return new EntityActionList(List.copyOf(species), List.copyOf(general));
    }

    private void rebuild(Map<String, YamlSection> fileSections) {
        long rev = revision.incrementAndGet();
        ConfigDiagnostics diag = new ConfigDiagnostics();
        ActionCatalog next = ActionDslCompiler.compilePack(fileSections, rev, diag);
        if (!diag.isEmpty()) {
            owner.getSLF4JLogger().warn("Pet action diagnostics:\n{}", diag.formatReport());
        }
        this.catalog = next;
        List<World> worlds = Bukkit.getServer() != null ? Bukkit.getWorlds() : List.of();
        ActionDslCompiler.compileTraitPatchesAsync(
                owner.scheduler(), worlds.isEmpty() ? null : worlds.getFirst(), next,
                msg -> owner.getSLF4JLogger().warn("Pet trait patch warning: {}", msg)
        ).thenAccept(table -> {
            if (this.catalog.revision() == rev) {
                this.traitPatches = table;
            }
        });
    }

    /** Convenience helper resolving a requested action ID case-insensitively. */
    public boolean exists(String actionId) {
        String lower = actionId.toLowerCase(Locale.ROOT);
        return catalog.find(lower) != null || spiRegistry.contains(lower);
    }
}
