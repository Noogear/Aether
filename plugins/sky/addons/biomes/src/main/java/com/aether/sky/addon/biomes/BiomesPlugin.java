package com.aether.sky.addon.biomes;

import com.aether.core.config.ConfigHandle;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.engine.item.ItemCustomData;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.scene.SceneOverlayKit;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.text.MessageBundle;
import com.aether.engine.text.TextParams;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.engine.world.ChunkRegionScanner.RegionBox;
import com.aether.gameplay.cooldown.CooldownStore;
import com.aether.gameplay.permission.PermissionService;
import com.aether.sky.api.GameModeProfile;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.NumberConversions;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/** Applies aligned biome changes safely without fabricating empty void chunks. */
public final class BiomesPlugin extends AetherPlugin {
    private static final String CHANGE = "sky_biomes:change";
    private static final Set<SkyEvents.Changed.Kind> CLEAR_WAND_KINDS = Set.of(
            SkyEvents.Changed.Kind.DELETE, SkyEvents.Changed.Kind.PURGE,
            SkyEvents.Changed.Kind.RESET, SkyEvents.Changed.Kind.RESTORE
    );
    private static final Set<SkyEvents.Changed.Kind> RECHECK_WAND_KINDS = Set.of(
            SkyEvents.Changed.Kind.TEAM, SkyEvents.Changed.Kind.SETTINGS, SkyEvents.Changed.Kind.TRANSFER
    );
    private static final Pattern SPACE_SPLIT = Pattern.compile(" +");
    private record Selection(UUID islandId, UUID worldId, BiomeArea area) {}
    private record StartPos(UUID islandId, UUID worldId, String worldKey, int x, int z) {}

    private static final class BiomeWandState {
        final AetherSession session;
        BiomeWandState(AetherSession session) { this.session = session; }
        boolean retired;
        volatile @Nullable StartPos start;
        volatile @Nullable Selection selection;
        final SceneOverlayKit.Slot overlay = new SceneOverlayKit.Slot();
    }

    // Reverse index only. The session key owns selection and overlay lifetimes.
    private final Map<UUID, Set<BiomeWandState>> selectionsByIsland = new ConcurrentHashMap<>();
    private SessionRegistry sessions;
    private SessionKey<BiomeWandState> wandKey;
    private List<BiomeMeta> catalog;
    private ConfigHandle<BiomePolicy> configHandle;
    private SkyService sky;
    private BiomeChanges changes;

    @Override protected List<Object> components() { return List.of((ComponentLifecycle) this::install); }

    private void install(ComponentContext ctx) {
        sky = get(SkyService.class);
        sky.worldPermission(CHANGE, "manage");
        configHandle = sky.registerConfig(this, ctx, "sky-biomes", "config.yml", BiomePolicy.CODEC, null);
        changes = new BiomeChanges(this, sky, get(CooldownStore.class).timer("sky:biome"));
        var registry = RegistryAccess.registryAccess().getRegistry(RegistryKey.BIOME);
        var commands = new BiomeAdmin(this, sky, changes, registry);
        catalog = BiomeMeta.catalog(registry);
        var names = catalog.stream().map(BiomeMeta::keyStr).toList();
        ctx.scope().own(sky.commands().player("biome", this::command, (p, args) -> suggest(p, args)));
        ctx.scope().own(sky.commands().admin("biomes", commands::execute,
                (sender, args) -> commands.suggest(sender, args, names)));
        sky.views().register(this, ctx.scope(), "biome", "biome_search");
        ctx.scope().own(sky.views().submission("search_biome", (p, args) -> {
            String q = args.getOrDefault("query", "").strip().toLowerCase(Locale.ROOT);
            sky.commands().run(p, "biome", q.isEmpty() ? "" : "cat:" + q);
        }));
        ctx.scope().own(sky.views().extension(this, CHANGE, Material.GRASS_BLOCK, "addons.biomes", "biome"));
        sessions = get(SessionRegistry.class);
        wandKey = sessions.keys().register("aethersky_biomes:wand_state",
                BiomeWandState::new, this::retire, true, ctx.scope());
        registerListener(new WandListener());
        registerListener(new LifecycleListener());
    }

    BiomePolicy policy() { return configHandle.get(); }

    private List<String> suggest(Player player, String args) {
        int split = args.indexOf(' ');
        if (split >= 0) {
            String first = args.substring(0, split);
            if (first.equals("info") || first.equals("wand")) return List.of();
            return List.of(first + " island", first + " chunk", first + " area");
        }
        var session = sessions.findOnline(player);
        if (session == null) return List.of();
        var world = session.clientWorldId();
        for (var candidate : sky.worlds()) {
            if (!candidate.getUID().equals(world)) continue;
            var dim = sky.dimension(candidate);
            if (dim != null) return suggestions(player, dim);
        }
        return List.of("info", "wand");
    }

    private List<String> suggestions(Player player, GameModeProfile.Dimension dim) {
        var cfg = policy();
        var permissions = get(PermissionService.class).batchChecker(player);
        var suggestions = new ArrayList<>(List.of("info", "wand"));
        for (var meta : catalog) {
            if (canUseBiome(cfg, permissions, dim.environment(), meta.key(), meta.keyStr())) suggestions.add(meta.keyStr());
        }
        return suggestions;
    }

    private void command(Player p, String args) {
        args = args.strip();
        var island = sky.require(p, CHANGE);
        if ("wand".equalsIgnoreCase(args)) {
            var wand = ItemCustomData.update(ItemStack.of(Material.STICK), w -> w.putBoolean("sky_biome_wand", true));
            var leftovers = p.getInventory().addItem(wand);
            if (!leftovers.isEmpty()) leftovers.values().forEach(i -> p.getWorld().dropItemNaturally(p.getLocation(), i));
            p.sendMessage(sky.message("addons.biome-wand", sky.commands().command("biome", "")));
            return;
        }
        var pos = p.getLocation();
        var world = pos.getWorld();
        int x = pos.getBlockX(), z = pos.getBlockZ();
        if (!island.sameIsland(sky.at(world.getUID(), x, z))) throw new SkyProblem("addons.biome-region");
        var dim = Objects.requireNonNull(sky.dimension(world));
        var registry = RegistryAccess.registryAccess().getRegistry(RegistryKey.BIOME);
        if ("info".equalsIgnoreCase(args)) {
            var current = registry.getKeyOrThrow(world.getBiome(x, pos.getBlockY(), z));
            p.sendMessage(sky.message("addons.biome-info", biomeName(current), changes.remaining(island.id())));
            return;
        }
        if (args.isEmpty()) {
            openPicker(p, island, registry, dim, "");
            return;
        }
        if (args.startsWith("cat:")) {
            openPicker(p, island, registry, dim, args.substring(4).strip().toLowerCase(Locale.ROOT));
            return;
        }
        handleApply(p, island, world, dim.environment(), args, x, z, registry);
    }

    private void openPicker(Player p, Island island, Registry<Biome> registry,
                            GameModeProfile.Dimension dim, String filter) {
        var cfg = policy();
        var permitted = get(PermissionService.class).batchChecker(p);
        var key = registry.getKeyOrThrow(dim.biome());
        var normal = new BiomeMeta(key, key.toString(), key.value(), Material.WATER_BUCKET);
        boolean reset = canUseBiome(cfg, permitted, dim.environment(), key, normal.keyStr());
        var choices = catalog.stream()
                .filter(meta -> meta.matchesCategory(filter))
                .filter(meta -> canUseBiome(cfg, permitted, dim.environment(), meta.key(), meta.keyStr())).toList();
        int header = 1 + BiomeMeta.CATEGORIES.size() + (reset ? 1 : 0);
        int count = header + choices.size();
        var source = ViewDataSource.syncSliced((context, offset, limit) -> {
            var current = sky.member(p.getUniqueId());
            if (policy() != cfg || !island.sameIsland(current)) return ViewDataSource.PageResult.EMPTY;
            List<Entry> page = new ArrayList<>(limit);
            for (int i = offset; i < count && page.size() < limit; i++) {
                if (i >= header) page.add(button(p, choices.get(i - header), cfg, false));
                else if (i == 1 && reset) page.add(button(p, normal, cfg, true));
                else page.add(control(p, reset && i > 0 ? i - 1 : i));
            }
            return new ViewDataSource.PageResult(page, count, count);
        });
        sky.views().list(p, sky.text(p, "addons.biomes"), source, island.id());
    }

    private Entry control(Player p, int index) {
        if (index == 0) return sky.views().button(Material.SPYGLASS, sky.text(p, "addons.biome-search"), "",
                () -> sky.views().open(p, "biome_search", Map.of()));
        String cat = BiomeMeta.CATEGORIES.get(index - 1);
        String cmd = "all".equals(cat) ? "" : "cat:" + cat;
        return sky.views().button(BiomeMeta.icon(cat), sky.text(p, "addons.biome-cat-" + cat), "",
                () -> sky.commands().run(p, "biome", cmd));
    }

    private Entry button(Player p, BiomeMeta meta, BiomePolicy cfg, boolean reset) {
        String estimate = sky.text(p, "addons.biome-est", sky.formatMoney(cfg.priceFor(meta.keyStr())));
        var name = biomeName(meta.key());
        Component title = reset ? MessageBundle.localized(p, sky.message("addons.reset-biome", name)) : name;
        return sky.views().button(meta.icon(), title, List.of(Component.text(estimate),
                Component.text(sky.text(p, "addons.biome-quote-hint"))),
                click -> sky.commands().run(p, "biome", meta.keyStr()));
    }

    static Component biomeName(NamespacedKey key) {
        return Component.translatable("biome." + key.getNamespace() + "." + key.getKey().replace('/', '.'))
                .fallback(key.toString());
    }

    private boolean canUseBiome(BiomePolicy cfg, Predicate<String> permCheck,
                                World.Environment env, NamespacedKey key, String keyStr) {
        if (!cfg.matches(key, keyStr, env)) return false;
        String reqPerm = cfg.permissions().get(keyStr);
        return reqPerm == null || reqPerm.isEmpty() || permCheck.test(reqPerm);
    }

    private void handleApply(Player p, Island island, World world, World.Environment env, String args, int x, int z,
                             Registry<Biome> registry) {
        String[] parts = SPACE_SPLIT.split(args);
        NamespacedKey key = NamespacedKey.fromString(parts[0]);
        if (key == null || !policy().matches(key, env) || registry.get(key) == null) throw new SkyProblem("addons.biome-error");
        requireUnlocked(p, key);
        if (parts.length == 1) {
            openBiomeDialog(p, island, world, key, x, z);
            return;
        }
        confirmBiomeApply(p, island, world, key, parts, x, z, registry.getOrThrow(key));
    }

    private void requireUnlocked(Player p, NamespacedKey key) {
        String permission = configHandle.get().permissions().get(key.toString());
        if (permission != null && !permission.isEmpty() && !get(PermissionService.class).hasPermission(p, permission)) {
            throw new SkyProblem("addons.biome-locked");
        }
    }

    private void openBiomeDialog(Player p, Island island, World world, NamespacedKey key, int x, int z) {
        AetherSession session = sessions.findOnline(p);
        BiomeWandState state = session == null ? null : session.get(wandKey);
        Selection sel = state == null ? null : state.selection;
        boolean same = sel != null && sel.islandId.equals(island.id()) && sel.worldId.equals(world.getUID());
        sky.views().open(p, "biome", Map.of("biome", key.toString(),
                "x", String.valueOf(same ? sel.area.x() : x),
                "z", String.valueOf(same ? sel.area.z() : z),
                "x2", String.valueOf(same ? sel.area.endX() : x),
                "z2", String.valueOf(same ? sel.area.endZ() : z)), TextParams.ofComponents(Map.of("biome.name", biomeName(key))));
    }

    private void confirmBiomeApply(Player p, Island island, World world, NamespacedKey key, String[] parts,
                                   int x, int z, Biome target) {
        BiomeArea region = BiomeArea.select(island.area(), parts, x, z);
        var edit = new BiomeChanges.Edit(island, world, key, target, region);
        long wait = changes.remaining(island.id());
        if (wait > 0L) throw new SkyProblem("errors.cooldown", wait);
        get(ViewNavHub.class).openAfter(p, scheduler(), changes.prepare(edit), plan -> confirm(p, plan))
                .whenComplete((v, error) -> {
                    if (error != null) sky.commands().done(p, CompletableFuture.failedFuture(error));
                });
    }

    private void confirm(Player p, BiomeChanges.Prepared prepared) {
        var edit = prepared.edit();
        var island = edit.island();
        var actor = p.getUniqueId();
        var quote = policy();
        var currency = sky.currency();
        int chunks = prepared.plan().chunkCount();
        long cost = BiomeChanges.cost(quote.priceFor(edit.key().toString()), chunks);
        Runnable validate = () -> {
            if (quote != policy() || sessions.onlinePlayer(actor) != p || !currency.equals(sky.currency())
                    || !island.equals(sky.member(actor)) || !sky.allowed(island.id(), edit.world(), actor, CHANGE)) {
                throw new SkyProblem("errors.stale");
            }
            requireUnlocked(p, edit.key());
        };
        validate.run();
        Component detail = sky.message("addons.biome-confirm", biomeName(edit.key()), chunks, sky.formatMoney(cost, currency));
        sky.commands().confirm(p, sky.text(p, "addons.biomes"), detail, viewer -> sky.commands().done(viewer,
                sky.exclusive(island, edit.world().getName(), actor, CHANGE,
                        () -> changes.apply(prepared, viewer, cost, currency, quote.style(), validate))));
    }

    private final class WandListener implements Listener {
        @EventHandler
        public void select(PlayerInteractEvent e) {
            if (!isWandClick(e)) return;
            Player p = e.getPlayer();
            var block = e.getClickedBlock();
            World world = block.getWorld();
            int bx = block.getX(), bz = block.getZ();
            AetherSession session = sessions.findOnline(p);
            if (session == null) return;
            BiomeWandState state = session.getOrCreate(wandKey);
            var start = state.start;
            Island island = e.getAction().isRightClick() && start != null && start.worldId().equals(world.getUID())
                    ? sky.island(start.islandId()) : sky.at(world.getUID(), bx, bz);
            if (island == null || !sky.allowed(island.id(), world, p.getUniqueId(), CHANGE)) return;
            e.setCancelled(true);
            if (e.getAction().isLeftClick()) {
                begin(p, state, island.id(), world, bx, bz);
                return;
            }
            finishWandSelection(p, session.playerId(), state, island, world, bx, bz);
        }

        private static boolean isWandClick(PlayerInteractEvent e) {
            return e.getMaterial() == Material.STICK
                    && e.getHand() == EquipmentSlot.HAND
                    && e.getClickedBlock() != null
                    && ItemCustomData.readBoolean(e.getItem(), "sky_biome_wand", false);
        }

        private void finishWandSelection(
                Player p, UUID uid, BiomeWandState state, Island island, World world, int bx, int bz
        ) {
            UUID islandId = island.id();
            StartPos start = state.start;
            if (start == null || !start.islandId().equals(islandId) || !start.worldId().equals(world.getUID())) {
                begin(p, state, islandId, world, bx, bz);
                return;
            }
            if (!island.area().contains(start.x(), start.z())) {
                clear(state);
                return;
            }
            BiomeArea area = BiomeArea.rectangle(start.x(), start.z(), bx, bz).clip(island.area());
            state.selection = new Selection(islandId, world.getUID(), area);
            int y = NumberConversions.floor(p.getY());
            var box = new RegionBox(area.x(), y - 1, area.z(), area.endX(), y + 4, area.endZ());
            get(SceneOverlayKit.class).selection(state.overlay, uid, world, box, 200);
        }
    }

    private void begin(Player p, BiomeWandState state, UUID island, World world, int x, int z) {
        clear(state);
        var start = new StartPos(island, world.getUID(), world.getName(), x, z);
        synchronized (state) {
            if (state.retired) return;
            state.start = start;
            selectionsByIsland.compute(island, (id, previous) -> {
                var active = previous == null ? ConcurrentHashMap.<BiomeWandState>newKeySet() : previous;
                active.add(state);
                return active;
            });
        }
        p.sendMessage(sky.message("start"));
    }

    private void retire(BiomeWandState state) {
        synchronized (state) { state.retired = true; }
        clear(state);
        state.overlay.close();
    }

    private void clear(BiomeWandState state) {
        var start = state.start;
        state.start = null;
        state.selection = null;
        if (start != null) selectionsByIsland.computeIfPresent(start.islandId(), (id, active) -> {
            active.remove(state);
            return active.isEmpty() ? null : active;
        });
        state.overlay.clear();
    }

    private final class LifecycleListener implements Listener {
        @EventHandler
        public void onChanged(SkyEvents.Changed event) {
            var kind = event.kind();
            boolean clearAll = CLEAR_WAND_KINDS.contains(kind);
            if (!clearAll && !RECHECK_WAND_KINDS.contains(kind)) return;
            UUID id = event.island().id();
            var active = selectionsByIsland.get(id);
            if (active == null) return;
            for (var state : active) {
                var start = state.start;
                if (start == null || !start.islandId().equals(id)) continue;
                if (!clearAll && sky.allowed(id, start.worldKey(), state.session.playerId(), CHANGE)) continue;
                var player = state.session.onlinePlayer();
                if (player != null) scheduler().runOnEntity(player, () -> {
                    if (state.start == start) clear(state);
                }, null);
            }
        }
    }
}
