package com.aether.shop.app;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.ConfigHandle;
import com.aether.core.config.YamlLoader;
import com.aether.core.config.YamlSync;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ReloadReport;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.shop.app.EmcRecipes.*;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.event.server.ServerResourcesReloadedEvent;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.inventory.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/** 仅在启动或全局调度器上读取配方。磁盘工作线程只接触不可变快照。 */
final class PaperRecipes implements Listener {
    private static final String FILE = "settings/emc_overrides.yml";
    private static final String CATALOG_LOCK = "catalog";
    private final AetherShopPlugin plugin;
    private final ItemRegistry items;
    private final KeyedCoalescer<String> refresh;
    private final ConfigHandle<Settings> settings;
    private java.util.function.Supplier<ShopCatalog> catalog;
    private final KeyedCoalescer.Ordered<String> reloads = new KeyedCoalescer.Ordered<>();

    PaperRecipes(AetherShopPlugin plugin) {
        this.plugin = plugin;
        items = plugin.get(ItemRegistry.class);
        refresh = plugin.scheduler().asyncCoalescer(250, KeyedCoalescer.Mode.DEBOUNCE_TRAILING);
        settings = ConfigHandle.ofCodec("shop-emc", plugin.getDataPath().resolve(FILE), EmcRecipes.CODEC)
                .defaultResource(() -> plugin.getResource(FILE)).syncMode(YamlSync.SyncMode.CREATE_ONLY).build();
    }

    void listen(java.util.function.Supplier<ShopCatalog> catalog) {
        this.catalog = catalog;
        plugin.registerListener(this);
        plugin.container().workScope().own(items.onContentChange(this::changed));
    }

    @EventHandler public void onResources(ServerResourcesReloadedEvent event) { changed(); }

    void changed() {
        if (catalog.get().observesRecipes()) refresh.submit(FILE, () -> reload().whenComplete((report, error) -> {
            if (error != null) plugin.getSLF4JLogger().error("Recipe refresh failed", error);
            else if (!(report instanceof ReloadReport.Success)) plugin.getSLF4JLogger().error("Recipe refresh failed {}", report);
        }));
    }

    ShopCatalog bind(ShopCatalog base, ConfigDiagnostics diagnostics) {
        var settings = read();
        var snapshot = settings.imports().isEmpty() && !settings.scan()
                ? new EmcRecipes(settings, Map.of())
                : plugin.scheduler().awaitCompilation(plugin.scheduler().supplyGlobal(() -> capture(settings)));
        return snapshot.bind(base, diagnostics);
    }

    private Settings read() {
        return EmcRecipes.CODEC.decodeOrThrow(YamlLoader.loadFile(settings.file()));
    }

    CompletableFuture<EmcRecipes> scan() {
        return plugin.io(BackgroundIoExecutor.IoDomain.DISK).supply(this::read)
                .thenCompose(current -> plugin.scheduler().supplyGlobal(() -> capture(current)));
    }

    CompletableFuture<ReloadReport> reload() { return serializeReload(plugin::reloadComponentsAsync); }

    CompletableFuture<ReloadReport> serializeReload(java.util.function.Supplier<CompletableFuture<ReloadReport>> action) {
        return reloads.submit(CATALOG_LOCK, action);
    }

    private EmcRecipes capture(Settings settings) {
        var recipes = new LinkedHashMap<String, Captured>();
        for (var id : settings.imports().values()) {
            var key = NamespacedKey.fromString(id);
            if (key == null || !id.equals(key.toString())) throw new IllegalArgumentException("Invalid recipe " + id);
            var recipe = Bukkit.getRecipe(key);
            if (recipe == null) throw new IllegalArgumentException("Unknown recipe " + id);
            var captured = capture(recipe);
            if (recipes.putIfAbsent(id, captured) != null) throw new IllegalArgumentException("Duplicate recipe " + id);
        }
        if (settings.scan()) discover(recipes);
        return new EmcRecipes(settings, Map.copyOf(recipes));
    }

    private Captured capture(Recipe recipe) {
        var result = recipe.getResult();
        if (result.isEmpty()) throw new IllegalArgumentException("Empty result");
        var slots = inputs(recipe).stream().map(this::parts).toList();
        if (slots.isEmpty() || slots.stream().anyMatch(List::isEmpty)) throw new IllegalArgumentException("Empty recipe slot");
        return new Captured(identify(result), result.getAmount(), slots);
    }

    private void discover(Map<String, Captured> recipes) {
        var all = Bukkit.recipeIterator();
        int skipped = 0;
        while (all.hasNext()) {
            var recipe = all.next();
            if (!(recipe instanceof org.bukkit.Keyed keyed)) continue;
            var key = keyed.getKey().toString();
            if (recipes.containsKey(key)) continue;
            try {
                recipes.put(key, capture(recipe));
            } catch (IllegalArgumentException unsupported) {
                skipped++;
                plugin.getSLF4JLogger().debug("Excluded {} from EMC scan: {}", key, unsupported.getMessage());
            }
        }
        plugin.getSLF4JLogger().info("EMC scanned {} recipes, skipped {} unsupported recipes", recipes.size(), skipped);
    }

    private static List<RecipeChoice> inputs(Recipe recipe) {
        return switch (recipe) {
            case ShapelessRecipe r -> r.getChoiceList();
            case ShapedRecipe r -> {
                var slots = new ArrayList<RecipeChoice>();
                var choices = r.getChoiceMap();
                for (String row : r.getShape()) {
                    for (char symbol : row.toCharArray()) {
                        if (symbol != ' ') slots.add(Objects.requireNonNull(choices.get(symbol)));
                    }
                }
                yield slots;
            }
            case CookingRecipe<?> r -> List.of(r.getInputChoice());
            case StonecuttingRecipe r -> List.of(r.getInputChoice());
            default -> throw new IllegalArgumentException("Unsupported recipe " + recipe);
        };
    }

    private List<Part> parts(RecipeChoice choice) {
        return switch (choice) {
            case RecipeChoice.ItemTypeChoice c -> c.itemTypes().resolve(Registry.ITEM).stream()
                    .map(type -> part(type.createItemStack())).toList();
            case RecipeChoice.ExactChoice c -> c.getChoices().stream().map(this::part).toList();
            case RecipeChoice.MaterialChoice c -> c.getChoices().stream().map(type -> part(ItemStack.of(type))).toList();
            default -> throw new IllegalArgumentException("Non-enumerable choice " + choice);
        };
    }

    private String identify(ItemStack item) {
        var id = items.identify(item);
        if (id != null) return id;
        if (!item.isSimilar(ItemStack.of(item.getType()))) throw new IllegalArgumentException("Unknown exact item " + item);
        return Objects.requireNonNull(item.getType().asItemType()).key().asString();
    }

    private Part part(ItemStack item) {
        String id = identify(item);
        var type = Objects.requireNonNull(item.getType().asItemType());
        var remainder = id.startsWith("minecraft:") ? type.getCraftingRemainingItem() : null;
        var durability = item.getData(DataComponentTypes.MAX_DAMAGE);
        var custom = id.startsWith("minecraft:") ? null : items.craftingRemainder(id);
        if (custom != null) return new Part(id, durability == null ? 0 : durability, custom.item(), custom.count());
        return new Part(id, durability == null ? 0 : durability, remainder == null ? null : remainder.key().asString(), 1);
    }
}
