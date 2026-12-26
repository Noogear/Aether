package com.aether.pets.app.headless;

import com.aether.engine.text.SafeMiniMessage;
import com.aether.engine.text.MessageBundle;
import com.aether.core.config.ConfigDirectoryHandle;
import com.aether.core.config.YamlSync;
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
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Optional declarative YAML view host gated strictly by {@code menus.enabled}. Uses pure
 * {@code player: aetherpets -s ...} commands and {@code MenuRefreshBus} with zero {@code call:} actions.
 */
public final class PetMenuCoordinator {

    public static final String DEFAULT_VIEW = "pets";
    public static final String SETTINGS_VIEW = "pet_settings";

    private final PetManagerImpl manager;
    private final @Nullable ViewNavHub navHub;
    public PetMenuCoordinator(PetManagerImpl manager, @Nullable ViewNavHub navHub) {
        this.manager = manager;
        this.navHub = navHub;
    }

    public boolean isEnabled() { return manager.configHandle().get().core().menus().enabled(); }
    public Set<String> registeredViewIds() { return manager.views().registeredIds(); }
    public ViewCatalog viewCatalog() { return manager.views(); }

    public boolean openDefault(Player viewer) { return openView(viewer, DEFAULT_VIEW); }

    public boolean openView(Player viewer, String viewId) {
        return isEnabled() && manager.views().open(viewer, viewId, null, Map.of());
    }

    public ViewCatalog prepare(Path dataDir, com.aether.pets.app.config.PetsConfig config) {
        var interpolation = com.aether.core.config.ConfigInterpolator.of(key -> switch (key) {
            case "pets_command" -> config.core().commands().primary();
            default -> System.getenv(key);
        });
        var handle = ConfigDirectoryHandle.<ViewTemplate>builder(
                        "pets-views", dataDir.resolve("views"), (id, root, diag) -> {
                            String limit = "inputs.nickname.display.max-length";
                            var source = root.contains(limit) ? root.withValue(limit, config.core().nickname().maxLength()) : root;
                            return ViewTemplates.parse(source, diag);
                        })
                .defaultFile("pets.yml", () -> manager.plugin().getResource("views/pets.yml"))
                .defaultFile("pet_settings.yml", () -> manager.plugin().getResource("views/pet_settings.yml"))
                .interpolator(interpolation)
                .syncMode(YamlSync.SyncMode.MERGE_MISSING)
                .errorPolicy(ConfigDirectoryHandle.ErrorPolicy.FAIL_FAST_ALL)
                .build();
        ViewCatalog catalog = new ViewCatalog("aetherpets");
        for (var entry : handle.get().entrySet()) {
            ViewTemplate tpl = entry.getValue();
            String id = tpl.id().isEmpty() ? entry.getKey() : tpl.id();
            catalog.register(id, tpl, this::openTemplate);
        }
        var warnings = catalog.validateOpenTargets();
        if (!warnings.isEmpty()) throw new IllegalArgumentException(String.join(", ", warnings));
        return catalog;
    }

    private boolean openTemplate(ViewCatalog.OpenRequest request) {
        Player viewer = request.viewer();
        ViewTemplate tpl = request.template();
        if (tpl instanceof ContainerTemplate) {
            if (manager.unlockedDefinitions(viewer).isEmpty()) manager.messages().send(viewer, "pet.empty");
            return ContainerView.from(request)
                    .source("pets:unlocked", unlockedSource())
                    .placeholders(manager.placeholders())
                    .items(manager.items())
                    .scheduler(manager.plugin().scheduler())
                    .navHub(navHub)
                    .refreshBus(manager.refreshBus())
                    .refreshOn(PetManagerImpl.playerRefreshTopic(viewer.getUniqueId()), PetManagerImpl.ITEM_REFRESH)
                    .open(viewer) != null;
        }
        if (tpl instanceof DialogTemplate) {
            var mode = manager.effectiveMode(viewer.getUniqueId());
            return DialogView.from(request)
                    .var("initial.mode", mode.id())
                    .placeholders(manager.placeholders())
                    .items(manager.items())
                    .scheduler(manager.plugin().scheduler())
                    .navHub(navHub)
                    .open(viewer) != null;
        }
        return false;
    }

    private ViewDataSource unlockedSource() {
        return ViewDataSource.syncSliced((ctx, offset, limit) -> {
            Player viewer = ctx.viewer();
            PetUserData data = manager.userData(viewer.getUniqueId()).orElse(null);
            String selected = data != null ? data.selectedPetId() : "";
            List<PetDefinition> unlocked = manager.unlockedDefinitions(viewer);
            return ViewDataSource.mapPage(unlocked, offset, limit, def -> buildPetEntry(viewer, def, selected));
        });
    }

    private ViewDataSource.Entry buildPetEntry(Player viewer, PetDefinition def, String selected) {
        CompiledPetTemplate tpl = manager.catalog().find(def.id());
        ItemStack icon = tpl != null && tpl.menuItem() != null
                ? tpl.menuItem().build(manager.items(), null, viewer, null)
                : ItemStack.of(Material.AMETHYST_SHARD);
        if (tpl != null) {
            applyMenuSkull(tpl, viewer, icon);
        }
        Map<String, String> params = new HashMap<>(8);
        params.put("pet.id", def.id());
        var name = MessageBundle.localized(viewer, def.displayName());
        String plain = SafeMiniMessage.plainText(name);
        params.put("pet.name", plain);
        params.put("pet.plain_name", plain);
        params.put("pet.selected", Boolean.toString(def.id().equalsIgnoreCase(selected)));
        params.put("pet.entity", def.appearance().entityType().name().toLowerCase(Locale.ROOT));
        params.put("pet.archetype", EntityCapabilityTable.archetype(def.appearance().entityType()).name().toLowerCase(Locale.ROOT));
        return ViewDataSource.Entry.of(icon, TextParams.layered(TextParams.ofComponents(Map.of("pet.name", name)), TextParams.ofMap(params)));
    }

    private void applyMenuSkull(CompiledPetTemplate tpl, Player viewer, ItemStack icon) {
        var skinSrc = tpl.menuSkullSource();
        if (skinSrc == null) {
            return;
        }
        var resolved = manager.skins().resolveSync(skinSrc, viewer);
        if (resolved.isPresent()) {
            resolved.get().applyTo(icon);
            return;
        }
        UUID viewerId = viewer.getUniqueId();
        manager.skins().resolveAsync(skinSrc, viewer).thenAccept(opt -> {
            if (opt.isPresent()) {
                manager.refreshBus().publish(PetManagerImpl.playerRefreshTopic(viewerId));
            }
        });
    }
}
