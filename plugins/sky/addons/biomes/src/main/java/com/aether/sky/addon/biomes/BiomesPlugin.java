package com.aether.sky.addon.biomes;

import com.aether.core.config.ConfigHandle;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlSync;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.item.ItemCustomData;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.scene.SceneOverlayKit;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.world.ChunkRegionScanner.RegionBox;
import com.aether.engine.world.WorldEditEngine;
import com.aether.gameplay.permission.PermissionService;
import com.aether.sky.api.GameModeProfile;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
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
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/** Applies aligned biome changes safely without fabricating empty void chunks. */
public final class BiomesPlugin extends AetherPlugin {
    private static final String CHANGE = "sky_biomes:change";
    private static final Pattern SPACE_SPLIT = Pattern.compile(" +");
    private static final WorldEditEngine.BiomeFillOptions SAFE_FILL = new WorldEditEngine.BiomeFillOptions(false, true, 8);
    private static final List<String> CATEGORIES = List.of("all", "forest", "desert", "snow", "ocean", "nether", "end");
    private static final Map<String, List<String>> CATEGORY_KEYWORDS = Map.of(
            "forest", List.of("forest", "taiga", "jungle", "grove", "cherry", "woods", "birch"),
            "desert", List.of("desert", "badlands", "savanna", "mesa"),
            "snow", List.of("snow", "ice", "frozen", "glacier", "peaks"),
            "ocean", List.of("ocean", "river", "beach", "swamp", "mangrove"),
            "nether", List.of("nether", "crimson", "warped", "soul_sand", "basalt"),
            "end", List.of("end")
    );
    private record IconRule(Material material, List<String> keywords) {}
    private static final List<IconRule> BIOME_ICONS = List.of(
            new IconRule(Material.SAND, CATEGORY_KEYWORDS.get("desert")),
            new IconRule(Material.SNOW_BLOCK, CATEGORY_KEYWORDS.get("snow")),
            new IconRule(Material.CHERRY_SAPLING, List.of("cherry")),
            new IconRule(Material.WATER_BUCKET, CATEGORY_KEYWORDS.get("ocean")),
            new IconRule(Material.NETHERRACK, CATEGORY_KEYWORDS.get("nether")),
            new IconRule(Material.END_STONE, CATEGORY_KEYWORDS.get("end"))
    );

    private record DimFilters(List<String> nether, List<String> end, List<String> normal) {}
    private record Config(long defaultRate, Set<String> blacklist, Object2LongMap<String> prices,
                          Map<String, String> permissions, Map<String, World.Environment> filters) {
        long priceFor(String key) { return prices.getLong(key); }
    }

    private static final YamlCodec<DimFilters> DIM_CODEC = YamlCodec.record(
            YamlCodec.STRING_LIST.optional("nether", List.of()),
            YamlCodec.STRING_LIST.optional("end", List.of()),
            YamlCodec.STRING_LIST.optional("normal", List.of()),
            DimFilters::new);
    private static final YamlCodec<Config> CONFIG_CODEC = YamlCodec.record(
            YamlCodec.longRange(0L, Long.MAX_VALUE).optional("cost-per-chunk", 100L),
            YamlCodec.STRING_LIST.optional("blacklist", List.of()),
            YamlCodec.mapOf(YamlCodec.longRange(0L, Long.MAX_VALUE)).optional("prices", Map.of()),
            YamlCodec.mapOf(YamlCodec.STRING).optional("permissions", Map.of()),
            DIM_CODEC.optional("dimensions", new DimFilters(List.of(), List.of(), List.of())),
            (rate, blacklist, pricesMap, perms, dims) -> {
                Object2LongOpenHashMap<String> prices = new Object2LongOpenHashMap<>(pricesMap.size());
                prices.defaultReturnValue(rate);
                for (var entry : pricesMap.entrySet()) prices.put(entry.getKey(), entry.getValue().longValue());
                Map<String, World.Environment> filters = new HashMap<>();
                dims.nether.forEach(k -> filters.put(k, World.Environment.NETHER));
                dims.end.forEach(k -> filters.put(k, World.Environment.THE_END));
                dims.normal.forEach(k -> filters.put(k, World.Environment.NORMAL));
                return new Config(rate, Set.copyOf(blacklist), Object2LongMaps.unmodifiable(prices),
                        Map.copyOf(perms), Map.copyOf(filters));
            });

    private record Selection(UUID worldId, BiomeArea area) {}
    private record StartPos(UUID worldId, int x, int z) {}
    private record BiomeMeta(NamespacedKey key, String keyStr, String value, Material icon) {}

    private static final class BiomeWandState {
        volatile @Nullable StartPos start;
        volatile @Nullable Selection selection;
        volatile @Nullable Registration overlay;

        @Nullable Registration swapOverlay(@Nullable Registration next) {
            synchronized (this) {
                Registration prev = overlay;
                overlay = next;
                return prev;
            }
        }

        boolean clearOverlay(Registration expected) {
            synchronized (this) {
                if (overlay != expected) return false;
                overlay = null;
                return true;
            }
        }

        void closeOverlay() {
            Registration prev = swapOverlay(null);
            if (prev != null) prev.close();
        }
    }

    private SessionRegistry sessions;
    private SessionKey<BiomeWandState> wandKey;
    private volatile @Nullable List<BiomeMeta> cachedBiomes;
    private ConfigHandle<Config> configHandle;
    private SkyService sky;

    @Override protected List<Object> components() { return List.of((ComponentLifecycle) this::install); }

    private void install(ComponentContext ctx) {
        sky = get(SkyService.class);
        sky.permission(CHANGE, "manage");
        configHandle = ConfigHandle.ofCodec("sky-biomes", getDataPath().resolve("config.yml"), CONFIG_CODEC)
                .defaultResource(() -> getResource("config.yml"))
                .syncMode(YamlSync.SyncMode.MERGE_MISSING)
                .build();
        ctx.registerReloadable(configHandle);
        ctx.scope().own(sky.registerReloadable(configHandle));
        ctx.scope().own(sky.commands().player("biome", this::command));
        ctx.scope().own(sky.views().register(this, "biome"));
        ctx.scope().own(sky.views().register(this, "biome_search"));
        ctx.scope().own(sky.views().submission("search_biome", (p, args) -> {
            String q = args.getOrDefault("query", "").strip().toLowerCase(Locale.ROOT);
            sky.commands().run(p, "biome", q.isEmpty() ? "" : "cat:" + q);
        }));
        ctx.scope().own(sky.views().extension(this, CHANGE, Material.GRASS_BLOCK, "addons.biomes", "biome"));
        sessions = get(SessionRegistry.class);
        wandKey = sessions.keys().register("aethersky_biomes:wand_state",
                ignored -> new BiomeWandState(), BiomeWandState::closeOverlay, false, ctx.scope());
        registerListener(new WandListener());
    }

    private boolean matches(NamespacedKey key, World.Environment env) {
        Config cfg = configHandle.get();
        if (cfg.blacklist().contains(key.toString())) return false;
        var fallback = "minecraft".equals(key.getNamespace()) ? World.Environment.NORMAL : env;
        return cfg.filters().getOrDefault(key.toString(), fallback) == env;
    }

    private static boolean matchesCategory(String biomeValue, String filter) {
        if (filter.isEmpty()) return true;
        List<String> keywords = CATEGORY_KEYWORDS.get(filter);
        if (keywords == null) return biomeValue.contains(filter);
        for (String kw : keywords) {
            if (biomeValue.contains(kw)) return true;
        }
        return false;
    }

    private static long safeCost(long rate, long chunks) {
        if (rate == 0L || chunks == 0L) return 0L;
        return rate > Long.MAX_VALUE / chunks ? Long.MAX_VALUE : rate * chunks;
    }

    private void command(Player p, String args) {
        var island = sky.require(p, CHANGE);
        if ("wand".equalsIgnoreCase(args.strip())) {
            var wand = ItemCustomData.update(ItemStack.of(Material.STICK), w -> w.putBoolean("sky_biome_wand", true));
            var leftovers = p.getInventory().addItem(wand);
            if (!leftovers.isEmpty()) leftovers.values().forEach(i -> p.getWorld().dropItemNaturally(p.getLocation(), i));
            p.sendMessage(sky.text(p, "addons.biome-wand"));
            return;
        }
        var pos = p.getLocation();
        var world = pos.getWorld();
        int x = pos.getBlockX(), z = pos.getBlockZ();
        if (!island.sameIsland(sky.at(world.getUID(), x, z))) throw new SkyProblem("addons.biome-region");
        var dim = sky.dimension(world);
        if (dim == null) throw new SkyProblem("errors.world");
        var registry = RegistryAccess.registryAccess().getRegistry(RegistryKey.BIOME);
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

    private List<BiomeMeta> biomeCatalog(Registry<Biome> registry) {
        List<BiomeMeta> cached = cachedBiomes;
        if (cached != null) return cached;
        List<BiomeMeta> built = new ArrayList<>();
        for (var biome : registry) {
            var key = registry.getKeyOrThrow(biome);
            String value = key.value();
            built.add(new BiomeMeta(key, key.toString(), value, biomeIcon(value)));
        }
        List<BiomeMeta> immutable = List.copyOf(built);
        cachedBiomes = immutable;
        return immutable;
    }

    private void openPicker(Player p, Island island, Registry<Biome> registry,
                            GameModeProfile.Dimension dim, String filter) {
        Config cfg = configHandle.get();
        Predicate<String> permCheck = get(PermissionService.class).batchChecker(p);
        NamespacedKey defaultKey = registry.getKeyOrThrow(dim.biome());
        long areaChunks = (long) island.area().sizeChunks() * island.area().sizeChunks();
        List<Entry> entries = new ArrayList<>();
        entries.add(sky.views().button(Material.SPYGLASS, sky.text(p, "addons.biome-search"), "",
                () -> sky.views().open(p, "biome_search", Map.of())));
        addResetButton(entries, p, cfg, permCheck, dim.environment(), defaultKey, areaChunks);
        for (String cat : CATEGORIES) {
            String cmd = "all".equals(cat) ? "" : "cat:" + cat;
            entries.add(sky.views().button(biomeIcon(cat), sky.text(p, "addons.biome-cat-" + cat), "",
                    () -> sky.commands().run(p, "biome", cmd)));
        }
        for (BiomeMeta meta : biomeCatalog(registry)) {
            if (!canUseBiome(cfg, permCheck, dim.environment(), meta.key(), meta.keyStr())
                    || !matchesCategory(meta.value(), filter)) continue;
            String est = sky.formatMoney(safeCost(cfg.priceFor(meta.keyStr()), areaChunks));
            entries.add(sky.views().button(meta.icon(), meta.keyStr(),
                    sky.text(p, "addons.biome-est", est), () -> sky.commands().run(p, "biome", meta.keyStr())));
        }
        sky.views().list(p, sky.text(p, "addons.biomes"), entries);
    }

    private void addResetButton(List<Entry> entries, Player p, Config cfg, Predicate<String> permCheck,
                                World.Environment env, NamespacedKey defaultKey, long areaChunks) {
        String keyStr = defaultKey.toString();
        if (!canUseBiome(cfg, permCheck, env, defaultKey, keyStr)) return;
        entries.add(sky.views().button(Material.WATER_BUCKET,
                sky.text(p, "addons.reset-biome", defaultKey),
                sky.text(p, "addons.biome-est", sky.formatMoney(safeCost(cfg.priceFor(keyStr), areaChunks))),
                () -> sky.commands().run(p, "biome", keyStr)));
    }

    private boolean canUseBiome(Config cfg, Predicate<String> permCheck,
                                World.Environment env, NamespacedKey key, String keyStr) {
        if (!matches(key, env)) return false;
        String reqPerm = cfg.permissions().get(keyStr);
        return reqPerm == null || reqPerm.isEmpty() || permCheck.test(reqPerm);
    }

    private static Material biomeIcon(String name) {
        for (IconRule rule : BIOME_ICONS) {
            for (String kw : rule.keywords) {
                if (name.contains(kw)) return rule.material;
            }
        }
        return Material.GRASS_BLOCK;
    }

    private void handleApply(Player p, Island island, World world, World.Environment env, String args, int x, int z,
                             Registry<Biome> registry) {
        String[] parts = SPACE_SPLIT.split(args);
        NamespacedKey key = NamespacedKey.fromString(parts[0]);
        if (key == null || !matches(key, env) || registry.get(key) == null) throw new SkyProblem("addons.biome-error");
        String reqPerm = configHandle.get().permissions().get(key.toString());
        if (reqPerm != null && !reqPerm.isEmpty() && !get(PermissionService.class).hasPermission(p, reqPerm)) {
            throw new SkyProblem("errors.unlock");
        }
        if (parts.length == 1) {
            openBiomeDialog(p, world, key, x, z);
            return;
        }
        confirmBiomeApply(p, island, world, key, parts, x, z, registry.getOrThrow(key));
    }

    private void openBiomeDialog(Player p, World world, NamespacedKey key, int x, int z) {
        AetherSession session = sessions.find(p.getUniqueId());
        BiomeWandState state = session == null ? null : session.get(wandKey);
        Selection sel = state == null ? null : state.selection;
        boolean same = sel != null && sel.worldId.equals(world.getUID());
        sky.views().open(p, "biome", Map.of("biome", key.toString(),
                "x", String.valueOf(same ? sel.area.x() : x),
                "z", String.valueOf(same ? sel.area.z() : z),
                "x2", String.valueOf(same ? sel.area.endX() : x),
                "z2", String.valueOf(same ? sel.area.endZ() : z)));
    }

    private void confirmBiomeApply(Player p, Island island, World world, NamespacedKey key, String[] parts,
                                   int x, int z, Biome target) {
        BiomeArea region = BiomeArea.select(island.area(), parts, x, z);
        long[] chunks = region.chunks();
        long cost = safeCost(configHandle.get().priceFor(key.toString()), chunks.length);
        String detail = sky.text(p, "addons.biome-confirm", key, chunks.length, sky.formatMoney(cost));
        var box = new RegionBox(region.x(), world.getMinHeight(), region.z(), region.endX(), world.getMaxHeight() - 1, region.endZ());
        UUID actor = p.getUniqueId();
        var edits = get(WorldEditEngine.class);
        sky.commands().confirm(p, sky.text(p, "addons.biomes"), detail, () ->
                sky.commands().done(p, sky.exclusive(island, actor, CHANGE, () ->
                        sky.spend(actor, island.id(), cost, "biome", () ->
                                edits.fillBiomes(world, box, target, SAFE_FILL).thenCompose(result -> {
                                    if (result.chunksTouched() == 0) throw new SkyProblem("errors.paste");
                                    return sky.dirty(island.id(), world, result.affectedChunkKeys(), true)
                                            .thenRun(() -> sky.changed(island, SkyEvents.Changed.Kind.BIOME, actor));
                                })))));
    }

    private final class WandListener implements Listener {
        @EventHandler
        public void select(PlayerInteractEvent e) {
            if (!isWandClick(e)) return;
            Player p = e.getPlayer();
            var block = e.getClickedBlock();
            World world = block.getWorld();
            int bx = block.getX(), bz = block.getZ();
            if (!canEditWandAt(p, world, bx, bz)) return;
            e.setCancelled(true);
            AetherSession session = sessions.find(p.getUniqueId());
            if (session == null) return;
            BiomeWandState state = session.getOrCreate(wandKey);
            if (e.getAction().isLeftClick()) {
                state.start = new StartPos(world.getUID(), bx, bz);
                state.selection = null;
                p.sendMessage(sky.text(p, "start"));
                return;
            }
            finishWandSelection(p, session.playerId(), state, world, bx, bz);
        }

        private static boolean isWandClick(PlayerInteractEvent e) {
            return e.getMaterial() == Material.STICK
                    && e.getHand() == EquipmentSlot.HAND
                    && e.getClickedBlock() != null
                    && ItemCustomData.readBoolean(e.getItem(), "sky_biome_wand", false);
        }

        private boolean canEditWandAt(Player p, World world, int bx, int bz) {
            if (sky.dimension(world) == null) return false;
            Island island = sky.at(world.getUID(), bx, bz);
            return island != null && sky.allowed(island.id(), p.getUniqueId(), CHANGE);
        }

        private void finishWandSelection(Player p, UUID uid, BiomeWandState state, World world, int bx, int bz) {
            StartPos start = state.start;
            if (start == null || !start.worldId().equals(world.getUID())) return;
            BiomeArea area = new BiomeArea(
                    Math.min(start.x(), bx) & ~3, Math.min(start.z(), bz) & ~3,
                    Math.max(start.x(), bx) | 3, Math.max(start.z(), bz) | 3
            );
            state.selection = new Selection(world.getUID(), area);
            int y = NumberConversions.floor(p.getY());
            var box = new RegionBox(area.x(), y - 1, area.z(), area.endX(), y + 4, area.endZ());
            Registration reg = get(SceneOverlayKit.class).selection(uid, world, box)::close;
            Registration prev = state.swapOverlay(reg);
            if (prev != null) prev.close();
            scheduler().runAsyncDelayed(10_000L, () -> {
                if (state.clearOverlay(reg)) reg.close();
            });
        }
    }
}
