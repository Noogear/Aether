package com.aether.pets.app.pet;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.ConfigDirectoryHandle;
import com.aether.core.config.ConfigHandle;
import com.aether.core.config.YamlSection;
import com.aether.core.config.YamlSync;
import com.aether.core.registry.AetherRegistry;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.scene.EntityStatePatch;
import com.aether.engine.text.MessageCatalog;
import com.aether.engine.ui.view.core.ViewCatalog;
import com.aether.pets.api.PetAction;
import com.aether.pets.api.PetMode;
import com.aether.pets.api.PetService;
import com.aether.pets.api.PetUserData;
import com.aether.pets.app.action.ActionCoordinator;
import com.aether.pets.app.action.PetPreviewController;
import com.aether.pets.app.appearance.PetAppearanceCompiler;
import com.aether.pets.app.appearance.PetTemplateLoader.PetCatalog;
import com.aether.pets.app.appearance.PetTemplateLoader;
import com.aether.pets.app.config.PetsConfig;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** One validated content revision. Existing scenes retain their original bindings until replaced. */
public record PetPack(ConfigHandle<PetsConfig> config, MessageCatalog messages, ViewCatalog views,
                      PetTemplateLoader.PetCatalog catalog, PetAppearanceCompiler.CompiledPatchSet patches,
                      ActionCoordinator actions, PetPreviewController previews, PetEquipmentController equipment) {

    static PetPack load(AetherPlugin owner, ConfigHandle<PetsConfig> config, PetManagerImpl.Services services,
                        MessageCatalog messages, ViewCatalog views, AetherRegistry<PetAction.Factory> registry,
                        AetherRegistry<PetService.AppearanceFactory> appearances, long rev,
                        com.aether.engine.session.SessionKey<PetPreviewController.PreviewSlot> previewSlot) {
        var path = owner.getDataPath();
        var cfg = config.get();
        var engine = services.engine();
        var actions = new ActionCoordinator(owner, path, registry, cfg.visual().visual().particleSpeed(),
                services.gameplay().visibility());
        var catalog = templates(owner, cfg, rev, appearances);
        validate(catalog, actions, cfg);
        actions.prepareItems(engine.items());
        var equipment = new PetEquipmentController();
        var global = actions.triggers().global();
        equipment.prepare(cfg.visual().interaction(), engine.items(), global.soundEnabled() ? global.soundVolumeScale() : 0);
        var patches = compileModels(owner, catalog, actions);
        var preview = new PetPreviewController(new PetPreviewController.Deps(engine.scenes(), engine.spatial(),
                engine.loops(), actions, services.hud(), config::get, engine.sessions(), previewSlot), messages);
        return new PetPack(config, messages, views, catalog, patches, actions, preview, equipment);
    }

    private static PetAppearanceCompiler.CompiledPatchSet compileModels(
            AetherPlugin owner, PetCatalog catalog, ActionCoordinator actions
    ) {
        var requests = new ArrayList<EntityStatePatch.CompileRequest>();
        Consumer<String> fail = message -> { throw new IllegalArgumentException(message); };
        var traits = actions.prepare(requests, fail);
        var models = PetAppearanceCompiler.prepareCatalog(requests, catalog, fail);
        var ready = awaitCompilation(owner, EntityStatePatch.compileBatchAsync(owner.scheduler(), null, requests));
        traits.accept(ready);
        return models.apply(ready);
    }

    private static <T> T awaitCompilation(AetherPlugin owner, CompletableFuture<T> future) {
        if (future.isDone()) return future.join();
        if (owner.scheduler().isTickThread()) throw new IllegalStateException("Native compilation did not inline");
        // Only reload preparation runs on the managed DISK executor. No wait under the commit gate.
        return future.orTimeout(30, TimeUnit.SECONDS).join();
    }

    private static PetTemplateLoader.PetCatalog templates(AetherPlugin owner, PetsConfig cfg, long revision,
            AetherRegistry<PetService.AppearanceFactory> appearances) {
        var handle = ConfigDirectoryHandle.<YamlSection>builder("pets-templates",
                        owner.getDataPath().resolve("pets"), (id, root, diagnostics) -> root)
                .defaultFile("mobs.yml", () -> owner.getResource("pets/mobs.yml"))
                .defaultFile("cosmetics.yml", () -> owner.getResource("pets/cosmetics.yml"))
                .syncMode(YamlSync.SyncMode.MERGE_MISSING)
                .errorPolicy(ConfigDirectoryHandle.ErrorPolicy.FAIL_FAST_ALL).build();
        var diagnostics = new ConfigDiagnostics();
        var catalog = PetTemplateLoader.compilePack(handle.get(), cfg, revision, diagnostics, appearances::find);
        diagnostics.throwIfErrors("pet templates");
        if (diagnostics.hasWarnings()) throw new IllegalArgumentException(diagnostics.formatReport());
        return catalog;
    }

    static void validate(PetTemplateLoader.PetCatalog catalog, ActionCoordinator actions, PetsConfig cfg) {
        if (catalog.find(cfg.core().settings().defaultPet()) == null) {
            throw new IllegalArgumentException("Unknown default pet " + cfg.core().settings().defaultPet());
        }
        for (var template : catalog.byId().values()) {
            var def = template.definition();
            var type = def.appearance().entityType();
            String spawn = def.behavior().defaultAction();
            if (spawn != null && !actions.canExecute(spawn, type)) throw new IllegalArgumentException(def.id() + "/" + spawn);
            for (var id : template.idlePool().ids()) {
                if (!actions.canExecute(id, type)) throw new IllegalArgumentException(def.id() + "/" + id);
            }
        }
        actions.triggers().validate(actions::exists);
        actions.triggers().speciesRoutes().forEach((route, types) -> types.forEach((type, pool) -> {
            for (var id : pool.ids()) {
                if (!actions.supports(id, type)) throw new IllegalArgumentException(route + "/" + id);
            }
        }));
    }

    PetMode mode(@Nullable PetUserData data) {
        if (data != null && data.preferences().explicitMode()) return data.mode();
        var template = data == null ? null : catalog.find(data.selectedPetId());
        var mode = template == null ? null : template.definition().movement().mode();
        return mode == null ? config.get().core().settings().defaultMode() : mode;
    }
}
