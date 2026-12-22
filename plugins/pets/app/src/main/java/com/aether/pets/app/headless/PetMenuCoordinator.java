package com.aether.pets.app.headless;

import com.aether.core.config.ConfigDirectoryHandle;
import com.aether.core.config.YamlSync;
import com.aether.engine.text.SafeMiniMessage;
import com.aether.engine.text.TextParams;
import com.aether.engine.ui.view.ViewTemplates;
import com.aether.engine.ui.view.container.ContainerTemplate;
import com.aether.engine.ui.view.container.ContainerView;
import com.aether.engine.ui.view.core.ViewCatalog;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.engine.ui.view.core.ViewTemplate;
import com.aether.engine.ui.view.dialog.DialogTemplate;
import com.aether.engine.ui.view.dialog.DialogView;
import com.aether.pets.api.PetDefinition;
import com.aether.pets.api.PetUserData;
import com.aether.pets.app.appearance.EntityCapabilityTable;
import com.aether.pets.app.appearance.PetTemplateLoader.CompiledPetTemplate;
import com.aether.pets.app.pet.PetManagerImpl;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Optional declarative YAML view host gated strictly by {@code menus.enabled}. Uses pure
 * {@code player: aetherpets -s ...} commands and {@code MenuRefreshBus} with zero {@code call:} actions.
 */
public final class PetMenuCoordinator {

    public static final String DEFAULT_VIEW = "pets";
    public static final String SETTINGS_VIEW = "pet_settings";

    private final PetManagerImpl manager;
    private final @Nullable ViewNavHub navHub;
    private final ViewCatalog catalog = new ViewCatalog("aetherpets");
    private final ConfigDirectoryHandle<ViewTemplate> handle;

    public PetMenuCoordinator(PetManagerImpl manager, Path dataDir, @Nullable ViewNavHub navHub) {
        this.manager = manager;
        this.navHub = navHub;
        this.handle = ConfigDirectoryHandle.<ViewTemplate>builder(
                        "pets-views", dataDir.resolve("views"), (id, root, diag) -> ViewTemplates.parse(root, diag))
                .defaultFile("pets.yml", () -> manager.plugin().getResource("views/pets.yml"))
                .defaultFile("pet_settings.yml", () -> manager.plugin().getResource("views/pet_settings.yml"))
                .syncMode(YamlSync.SyncMode.MERGE_MISSING)
                .errorPolicy(ConfigDirectoryHandle.ErrorPolicy.SKIP_INVALID)
                .onDiagnostics(diag -> {
                    if (!diag.isEmpty()) {
                        manager.plugin().getSLF4JLogger().warn("Pet view config diagnostics:\n{}", diag.formatReport());
                    }
                })
                .onCommit(this::syncCatalog)
                .build();
        syncCatalog(handle.get());
    }

    public ConfigDirectoryHandle<ViewTemplate> directoryHandle() { return handle; }
    public boolean isEnabled() { return manager.configHandle().get().core().menus().enabled(); }
    public Set<String> registeredViewIds() { return catalog.registeredIds(); }
    public ViewCatalog viewCatalog() { return catalog; }

    /** Re-syncs registered views after {@code config.yml} changes (e.g. {@code menus.enabled}). */
    public void onConfigReloaded() {
        syncCatalog(handle.get());
    }

    public boolean openDefault(Player viewer) {
        return openView(viewer, DEFAULT_VIEW);
    }

    public boolean openView(Player viewer, String viewId) {
        if (!isEnabled()) {
            return false;
        }
        return catalog.open(viewer, viewId, null, Map.of());
    }

    private void syncCatalog(Map<String, ViewTemplate> templates) {
        catalog.clear();
        if (!isEnabled()) {
            return;
        }
        for (var entry : templates.entrySet()) {
            ViewTemplate tpl = entry.getValue();
            String id = tpl.id().isEmpty() ? entry.getKey() : tpl.id();
            catalog.register(id, tpl, req -> openTemplate(req.viewer(), tpl));
        }
        List<String> warnings = catalog.validateOpenTargets();
        for (String warning : warnings) {
            manager.plugin().getSLF4JLogger().warn("Pet view diagnostic: {}", warning);
        }
    }

    private boolean openTemplate(Player viewer, ViewTemplate tpl) {
        if (tpl instanceof ContainerTemplate container) {
            return ContainerView.of(container)
                    .catalog(catalog)
                    .source("pets:unlocked", unlockedSource())
                    .placeholders(manager.placeholders())
                    .items(manager.items())
                    .scheduler(manager.plugin().scheduler())
                    .navHub(navHub)
                    .refreshBus(manager.refreshBus())
                    .refreshOn(PetManagerImpl.playerRefreshTopic(viewer.getUniqueId()))
                    .open(viewer) != null;
        }
        if (tpl instanceof DialogTemplate dialog) {
            return DialogView.of(dialog)
                    .catalog(catalog)
                    .placeholders(manager.placeholders())
                    .items(manager.items())
                    .scheduler(manager.plugin().scheduler())
                    .navHub(navHub)
                    .open(viewer) != null;
        }
        return false;
    }

    private ViewDataSource unlockedSource() {
        return ViewDataSource.sync(ctx -> {
            Player viewer = ctx.viewer();
            if (viewer == null) {
                return List.of();
            }
            PetUserData data = manager.userData(viewer.getUniqueId()).orElse(null);
            String selected = data != null ? data.selectedPetId() : "";
            List<PetDefinition> unlocked = manager.unlockedDefinitions(viewer);
            List<ViewDataSource.Entry> entries = new ArrayList<>(unlocked.size());
            for (PetDefinition def : unlocked) {
                CompiledPetTemplate tpl = manager.catalog().find(def.id());
                ItemStack icon = tpl != null && tpl.menuItem() != null
                        ? tpl.menuItem().build(manager.items(), null, viewer, null)
                        : ItemStack.of(Material.AMETHYST_SHARD);
                if (tpl != null && tpl.menuSkullSource() != null) {
                    manager.skins().resolveSync(tpl.menuSkullSource(), viewer).ifPresent(skin -> skin.applyTo(icon));
                }
                Map<String, String> params = new HashMap<>(8);
                params.put("pet.id", def.id());
                params.put("pet.name", def.displayName());
                params.put("pet.plain_name", SafeMiniMessage.plainText(SafeMiniMessage.deserialize(SafeMiniMessage.SafeProfile.SAFE_USER, def.displayName())));
                params.put("pet.selected", Boolean.toString(def.id().equalsIgnoreCase(selected)));
                params.put("pet.entity", def.appearance().entityType().name().toLowerCase(Locale.ROOT));
                params.put("pet.archetype", EntityCapabilityTable.archetype(def.appearance().entityType()).name().toLowerCase(Locale.ROOT));
                entries.add(ViewDataSource.Entry.of(icon, TextParams.ofMap(params)));
            }
            return entries;
        });
    }
}
