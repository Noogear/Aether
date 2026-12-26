package com.aether.sky.addon.skyblock;

import com.aether.core.config.ConfigHandle;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlSync;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.scene.SceneEngine;
import com.aether.engine.scene.SceneSpec;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionListener;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.text.CompiledNamespace;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.world.ChunkTemplate;
import com.aether.engine.world.ChunkTemplateImporters.SlotItem;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.sky.api.GameModeProfile;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyService;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** Supplies the classic three-dimensional island profile and survival mechanics. */
public final class SkyblockPlugin extends AetherPlugin implements GameModeProfile {
    private static final String STAT_RESETS = "skyblock_resets";
    private static final List<BlockFace> CARDINAL_FACES = List.of(
            BlockFace.UP, BlockFace.DOWN, BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST
    );

    private record RawDimension(String name, World.Environment environment, String biome) {}
    private record RawBlueprint(String titleKey, String descriptionKey, String icon, long priceMinor, String currency) {}
    private record RawChestItem(int slot, String item, int amount) {}
    private record Config(Grid grid, List<Dimension> dimensions, Blueprint blueprint,
                          Starter starter, boolean lavaReclaim, boolean welcomeHologram) {}

    private static final YamlCodec<Grid> GRID_CODEC = YamlCodec.record(
            YamlCodec.intRange(4, 8192).optional("spacing", 32),
            YamlCodec.intRange(1, 255).optional("initial", 3),
            YamlCodec.intRange(1, 255).optional("maximum", 25),
            YamlCodec.intRange(-2032, 2031).optional("base-y", 80),
            Grid::new);
    private static final YamlCodec<Dimension> DIM_CODEC = YamlCodec.record(
            YamlCodec.NON_BLANK_STRING.required("name"),
            YamlCodec.enumOf(World.Environment.class).required("environment"),
            YamlCodec.NON_BLANK_STRING.optional("biome", "plains"),
            RawDimension::new
    ).flatMap((rd, node, diag) -> {
        String raw = rd.biome.toLowerCase(Locale.ROOT);
        NamespacedKey key = raw.contains(":") ? NamespacedKey.fromString(raw) : NamespacedKey.minecraft(raw);
        var reg = RegistryAccess.registryAccess().getRegistry(RegistryKey.BIOME);
        Biome biome = key == null ? null : reg.get(key);
        if (biome == null) {
            diag.error(node.span(), node.path(), "Unknown biome: " + rd.biome);
            return null;
        }
        return new Dimension(rd.name, rd.environment, biome);
    });
    private static final YamlCodec<RawBlueprint> BP_CODEC = YamlCodec.record(
            YamlCodec.NON_BLANK_STRING.optional("title-key", "addons.classic"),
            YamlCodec.NON_BLANK_STRING.optional("description-key", "addons.classic-desc"),
            YamlCodec.NON_BLANK_STRING.optional("icon", "GRASS_BLOCK"),
            YamlCodec.longRange(0L, Long.MAX_VALUE).optional("price-minor", 0L),
            YamlCodec.STRING.optional("currency", "coins"),
            RawBlueprint::new);
    private static final YamlCodec<RawChestItem> CHEST_CODEC = YamlCodec.record(
            YamlCodec.intRange(0, 26).required("slot"),
            YamlCodec.NON_BLANK_STRING.required("item"),
            YamlCodec.intRange(1, 64).optional("amount", 1),
            RawChestItem::new);

    private static final YamlCodec<Config> CONFIG_CODEC = YamlCodec.record(
            GRID_CODEC.optional("grid", new Grid(32, 3, 25, 80)),
            YamlCodec.listOf(DIM_CODEC).optional("dimensions", List.of()),
            BP_CODEC.optional("blueprint", new RawBlueprint("addons.classic", "addons.classic-desc", "GRASS_BLOCK", 0L, "coins")),
            YamlCodec.listOf(CHEST_CODEC).optional("starter-chest", List.of()),
            YamlCodec.BOOL.optional("lava-reclaim", true),
            YamlCodec.BOOL.optional("welcome-hologram", true),
            SkyblockPlugin::build);

    private static Config build(
            Grid grid, List<Dimension> rawDims, RawBlueprint bp,
            List<RawChestItem> rawChest, boolean lavaReclaim, boolean welcomeHologram
    ) {
        List<Dimension> dims = rawDims.isEmpty() ? defaultDimensions() : List.copyOf(rawDims);
        Map<World.Environment, Biome> biomes = new LinkedHashMap<>();
        for (Dimension d : dims) biomes.put(d.environment(), d.biome());
        String cur = bp.currency().strip();
        Blueprint blueprint = new Blueprint("classic",
                new Display(bp.titleKey(), bp.descriptionKey(), bp.icon()), "",
                new Pricing(bp.priceMinor(), cur.isEmpty() ? null : CurrencyId.of(cur), 0),
                biomes);
        List<SlotItem> chest = rawChest.isEmpty() ? Starter.DEFAULT_CHEST
                : rawChest.stream().map(i -> new SlotItem(i.slot, i.item, i.amount)).toList();
        return new Config(grid, dims, blueprint, new Starter(chest), lavaReclaim, welcomeHologram);
    }

    private static List<Dimension> defaultDimensions() {
        return List.of(
                new Dimension("sky_islands", World.Environment.NORMAL, Biome.PLAINS),
                new Dimension("sky_nether", World.Environment.NETHER, Biome.NETHER_WASTES),
                new Dimension("sky_end", World.Environment.THE_END, Biome.THE_END)
        );
    }

    private final Map<UUID, List<Registration>> welcomes = new ConcurrentHashMap<>();
    private SessionRegistry sessions;
    private SessionKey<AtomicInteger> resetKey;
    private ConfigHandle<Config> configHandle;
    private SkyService sky;

    @Override protected List<Object> components() { return List.of((ComponentLifecycle) this::install); }

    private void install(ComponentContext ctx) {
        sky = get(SkyService.class);
        configHandle = ConfigHandle.ofCodec("skyblock-config", getDataPath().resolve("config.yml"), CONFIG_CODEC)
                .defaultResource(() -> getResource("config.yml"))
                .syncMode(YamlSync.SyncMode.MERGE_MISSING)
                .validateReload((previous, next) -> {
                    if (!previous.grid().equals(next.grid()) || !previous.dimensions().equals(next.dimensions())) {
                        throw new IllegalArgumentException("Island grid and dimension changes require restart");
                    }
                })
                .build();
        ctx.registerReloadable(configHandle);
        ctx.scope().own(sky.registerReloadable(configHandle));
        ctx.scope().own(sky.bind(this));
        sessions = get(SessionRegistry.class);
        resetKey = sessions.keys().register("aethersky_skyblock:resets", ignored -> new AtomicInteger(), null, false, ctx.scope());
        sessions.addListener(new SessionListener() {
            @Override
            public void onJoin(AetherSession session, Player player) {
                UUID id = session.playerId();
                sky.playerStat(id, STAT_RESETS).thenAccept(v -> setCachedResets(id, v)).exceptionally(ex -> {
                    getSLF4JLogger().warn("Failed to load resets stat for {}", id, ex);
                    return null;
                });
            }
        }, ctx.scope());
        ctx.scope().own(get(PlaceholderService.class).registerNamespace(CompiledNamespace.builder("skyblock")
                .exact("resets", p -> {
                    if (p == null) return "0";
                    AetherSession s = sessions.find(p.getUniqueId());
                    AtomicInteger c = s == null ? null : s.get(resetKey);
                    return c == null ? "0" : String.valueOf(c.get());
                })
                .build(), true));
        ctx.scope().own(sky.commands().admin("resets", this::resetsCommand,
                sender -> Bukkit.getOnlinePlayers().stream().map(Player::getName).toList()));
        registerListener(new Mechanics());
        ctx.scope().onClose(() -> {
            welcomes.values().forEach(list -> list.forEach(Registration::close));
            welcomes.clear();
        });
    }

    private void setCachedResets(UUID uid, int value) {
        AetherSession session = sessions.find(uid);
        if (session != null) session.getOrCreate(resetKey).set(value);
    }

    private void resetsCommand(CommandSender sender, String args) {
        Player viewer = sender instanceof Player p ? p : null;
        String[] parts = args.isBlank() ? new String[0] : args.split(" +");
        String targetName = parts.length > 0 ? parts[0] : (viewer != null ? viewer.getName() : "");
        boolean clear = parts.length > 1 && "clear".equalsIgnoreCase(parts[1]);
        if (targetName.isEmpty()) {
            sender.sendMessage(sky.text(null, "player-only"));
            return;
        }
        resolvePlayer(targetName).thenCompose(uid -> {
            if (uid == null) {
                sender.sendMessage(sky.text(viewer, "errors.player", targetName));
                return CompletableFuture.completedFuture(null);
            }
            if (clear) {
                return sky.clearPlayerStat(uid, STAT_RESETS).thenRun(() -> {
                    setCachedResets(uid, 0);
                    sender.sendMessage(sky.text(viewer, "done"));
                });
            }
            return sky.playerStat(uid, STAT_RESETS).thenAccept(count -> {
                setCachedResets(uid, count);
                sender.sendMessage(sky.text(viewer, "addons.resets", count));
            });
        }).exceptionally(ex -> {
            getSLF4JLogger().warn("Failed to run resets command for {}", targetName, ex);
            sender.sendMessage(sky.text(viewer, "errors.failed"));
            return null;
        });
    }

    private CompletableFuture<@Nullable UUID> resolvePlayer(String name) {
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) return CompletableFuture.completedFuture(online.getUniqueId());
        return sky.findPlayerByName(name);
    }

    @Override public String id() { return "skyblock"; }
    @Override public Grid grid() { return configHandle.get().grid(); }
    @Override public List<Dimension> dimensions() { return configHandle.get().dimensions(); }
    @Override public List<Blueprint> blueprints() { return List.of(configHandle.get().blueprint()); }

    @Override
    public CompletableFuture<ChunkTemplate> template(String id, World.Environment env) {
        if (!"classic".equals(id)) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Unknown blueprint: " + id));
        }
        Starter starter = configHandle.get().starter();
        ChunkTemplate cached = starter.getCached(env);
        if (cached != null) return CompletableFuture.completedFuture(cached);
        var file = getDataPath().resolve("classic_" + env.name().toLowerCase(Locale.ROOT) + ".aeth");
        return io(BackgroundIoExecutor.IoDomain.DISK).supply(() -> starter.load(file, env));
    }

    private static boolean adjacentToPortal(Block block) {
        World w = block.getWorld();
        int bx = block.getX(), by = block.getY(), bz = block.getZ();
        for (BlockFace face : CARDINAL_FACES) {
            if (w.getType(bx + face.getModX(), by + face.getModY(), bz + face.getModZ()) == Material.NETHER_PORTAL) {
                return true;
            }
        }
        return false;
    }

    private void closeWelcomes(UUID islandId) {
        List<Registration> prev = welcomes.remove(islandId);
        if (prev != null) prev.forEach(Registration::close);
    }

    private final class Mechanics implements Listener {
        @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
        public void reclaim(PlayerInteractEvent event) {
            if (!canReclaimObsidian(event)) return;
            Block block = Objects.requireNonNull(event.getClickedBlock());
            EquipmentSlot hand = Objects.requireNonNull(event.getHand());
            ItemStack item = Objects.requireNonNull(event.getItem());
            Player player = event.getPlayer();
            if (!allowedReclaim(player, block)) return;
            event.setCancelled(true);
            exchange(player, block, hand, item);
        }

        private boolean canReclaimObsidian(PlayerInteractEvent event) {
            if (event.getAction() != Action.RIGHT_CLICK_BLOCK || !configHandle.get().lavaReclaim()) return false;
            if (event.getMaterial() != Material.BUCKET) return false;
            EquipmentSlot hand = event.getHand();
            if (hand != EquipmentSlot.HAND && hand != EquipmentSlot.OFF_HAND) return false;
            Player player = event.getPlayer();
            if (player.getGameMode() != GameMode.SURVIVAL) return false;
            Block block = event.getClickedBlock();
            if (block == null) return false;
            var dim = sky.dimension(block.getWorld());
            if (dim == null || dim.environment() != World.Environment.NORMAL) return false;
            return block.getType() == Material.OBSIDIAN && !adjacentToPortal(block);
        }

        private boolean allowedReclaim(Player player, Block block) {
            var island = sky.at(block.getWorld().getUID(), block.getX(), block.getZ());
            if (island == null) return false;
            return player.hasPermission("aethersky.bypass")
                    || (sky.allowed(island.id(), block.getWorld(), player.getUniqueId(), "bucket")
                    && sky.allowed(island.id(), block.getWorld(), player.getUniqueId(), "break"));
        }

        private void exchange(Player player, Block block, EquipmentSlot hand, ItemStack bucket) {
            if (bucket.getAmount() > 1 && player.getInventory().firstEmpty() < 0) {
                player.sendMessage(sky.text(player, "addons.space"));
                return;
            }
            block.setType(Material.AIR, true);
            ItemStack lava = ItemStack.of(Material.LAVA_BUCKET);
            if (bucket.getAmount() == 1) player.getInventory().setItem(hand, lava);
            else {
                bucket.setAmount(bucket.getAmount() - 1);
                player.getInventory().addItem(lava);
            }
            var loc = block.getLocation().add(0.5, 0.5, 0.5);
            loc.getWorld().playSound(loc, Sound.ITEM_BUCKET_FILL_LAVA, 0.9F, 1.0F);
            loc.getWorld().spawnParticle(Particle.LAVA, loc, 8, 0.25, 0.25, 0.25);
        }

        @EventHandler
        public void welcome(SkyEvents.Changed event) {
            var island = event.island();
            var kind = event.kind();
            if (kind == SkyEvents.Changed.Kind.DELETE || kind == SkyEvents.Changed.Kind.PURGE) {
                closeWelcomes(island.id());
                return;
            }
            if (kind != SkyEvents.Changed.Kind.CREATE && kind != SkyEvents.Changed.Kind.RESET) return;
            if (kind == SkyEvents.Changed.Kind.RESET) recordReset(island.owner());
            if (configHandle.get().welcomeHologram()) spawnWelcome(island);
        }

        private void recordReset(UUID owner) {
            sky.incrementPlayerStat(owner, STAT_RESETS, 1).thenAccept(v -> setCachedResets(owner, v)).exceptionally(ex -> {
                getSLF4JLogger().warn("Failed to increment resets stat for {}", owner, ex);
                return null;
            });
        }

        private void spawnWelcome(com.aether.sky.api.Island island) {
            closeWelcomes(island.id());
            var area = island.area();
            List<Registration> spawned = new ArrayList<>();
            for (World world : sky.worlds()) {
                var dim = Objects.requireNonNull(sky.dimension(world));
                if (dim.environment() != World.Environment.NORMAL) continue;
                var text = SceneSpec.TextNode.simple(sky.message(Bukkit.getPlayer(island.owner()), "addons.welcome", island.name()));
                var scene = get(SceneEngine.class).spawn(world, area.anchorX() + 0.5, area.baseY() + 5.1,
                        area.anchorZ() + 0.5, 0, 0, List.of(text),
                        com.aether.engine.scene.SceneOptions.DEFAULT.withViewRadius(32)
                                .withVisibilityFilter(p -> p.getUniqueId().equals(island.owner())));
                spawned.add(container().scope().register(scene));
            }
            if (spawned.isEmpty()) return;
            List<Registration> immutable = List.copyOf(spawned);
            welcomes.put(island.id(), immutable);
            scheduler().runAsyncDelayed(30_000L, () -> {
                if (welcomes.remove(island.id(), immutable)) immutable.forEach(Registration::close);
            });
        }
    }
}
