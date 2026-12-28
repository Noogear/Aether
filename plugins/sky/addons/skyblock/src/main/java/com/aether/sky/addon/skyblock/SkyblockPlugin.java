package com.aether.sky.addon.skyblock;

import com.aether.core.config.ConfigHandle;
import com.aether.core.config.YamlCodec;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.text.CompiledNamespace;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.world.ChunkTemplate;
import com.aether.engine.world.ChunkTemplateImporters.SlotItem;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.player.PlayerVisibilityService;
import com.aether.sky.api.GameModeProfile;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyService;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Supplies the classic three-dimensional island profile and survival mechanics. */
public final class SkyblockPlugin extends AetherPlugin implements GameModeProfile {
    private static final List<BlockFace> CARDINAL_FACES = List.of(
            BlockFace.UP, BlockFace.DOWN, BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST
    );

    private record RawDimension(String name, World.Environment environment, String biome) {}
    private record RawBlueprint(String titleKey, String descriptionKey, String icon, long priceMinor, String currency,
                                Placement placement) {}
    private record RawChestItem(int slot, String item, int amount) {}
    private record Config(Grid grid, List<Dimension> dimensions, Blueprint blueprint,
                          Starter starter, boolean lavaReclaim, WelcomeDisplays.Settings welcome) {}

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
            BlueprintSettings.CODEC.optional("placement", BlueprintSettings.DEFAULT),
            RawBlueprint::new);
    private static final YamlCodec<RawChestItem> CHEST_CODEC = YamlCodec.record(
            YamlCodec.intRange(0, 26).required("slot"),
            YamlCodec.NON_BLANK_STRING.required("item"),
            YamlCodec.intRange(1, 64).optional("amount", 1),
            RawChestItem::new);

    private static final YamlCodec<Config> CONFIG_CODEC = YamlCodec.record(
            GRID_CODEC.optional("grid", new Grid(32, 3, 25, 80)),
            YamlCodec.listOf(DIM_CODEC).optional("dimensions", List.of()),
            BP_CODEC.optional("blueprint", new RawBlueprint("addons.classic", "addons.classic-desc", "GRASS_BLOCK", 0L, "coins", BlueprintSettings.DEFAULT)),
            YamlCodec.listOf(CHEST_CODEC).optional("starter-chest", List.of()),
            YamlCodec.BOOL.optional("lava-reclaim", true),
            YamlCodec.BOOL.optional("welcome-hologram", true),
            YamlCodec.doubleRange(-2048, 2048).optional("welcome-hologram-offset-y", 5.1),
            YamlCodec.STRING_LIST.optional("welcome-hologram-lines", List.of()),
            SkyblockPlugin::build);

    private static Config build(
            Grid grid, List<Dimension> rawDims, RawBlueprint bp,
            List<RawChestItem> rawChest, boolean lavaReclaim, boolean welcomeHologram,
            double hologramOffset, List<String> hologramLines
    ) {
        List<Dimension> dims = rawDims.isEmpty() ? defaultDimensions() : List.copyOf(rawDims);
        Map<World.Environment, Biome> biomes = new LinkedHashMap<>();
        for (Dimension d : dims) biomes.put(d.environment(), d.biome());
        String cur = bp.currency().strip();
        Blueprint blueprint = new Blueprint("classic",
                new Display(bp.titleKey(), bp.descriptionKey(), bp.icon()), "",
                new Pricing(bp.priceMinor(), cur.isEmpty() ? null : CurrencyId.of(cur), 0),
                biomes, bp.placement());
        List<SlotItem> chest = rawChest.isEmpty() ? Starter.DEFAULT_CHEST
                : rawChest.stream().map(i -> new SlotItem(i.slot, i.item, i.amount)).toList();
        return new Config(grid, dims, blueprint, new Starter(chest), lavaReclaim,
                WelcomeDisplays.Settings.compile(welcomeHologram, hologramOffset, hologramLines));
    }

    private static List<Dimension> defaultDimensions() {
        return List.of(
                new Dimension("sky_islands", World.Environment.NORMAL, Biome.PLAINS),
                new Dimension("sky_nether", World.Environment.NETHER, Biome.NETHER_WASTES),
                new Dimension("sky_end", World.Environment.THE_END, Biome.THE_END)
        );
    }

    private KeyedCoalescer.Loads<Starter.Slot, ChunkTemplate> loads;
    private WelcomeDisplays welcomes;
    private ResetStats resets;
    private ConfigHandle<Config> configHandle;
    private SkyService sky;

    @Override protected List<Object> components() { return List.of((ComponentLifecycle) this::install); }

    private void install(ComponentContext ctx) {
        sky = get(SkyService.class);
        configHandle = sky.registerConfig(this, ctx, "skyblock-config", "config.yml", CONFIG_CODEC,
                builder -> builder.validateReload((previous, next) -> {
                    if (!previous.grid().equals(next.grid()) || !previous.dimensions().equals(next.dimensions())) {
                        throw new IllegalArgumentException("Island grid and dimension changes require restart");
                    }
                }).afterCommit(next -> welcomes.reload(next.welcome())));
        loads = new KeyedCoalescer.Loads<>(io(BackgroundIoExecutor.IoDomain.DISK));
        ctx.scope().own(sky.bind(this));
        resets = new ResetStats(get(SessionRegistry.class), sky, ctx.scope());
        ctx.scope().own(get(PlaceholderService.class).registerNamespace(CompiledNamespace.builder("skyblock")
                .exact("resets", p -> p == null ? "0" : String.valueOf(resets.cached(p.getUniqueId())))
                .build(), true));
        ctx.scope().own(sky.commands().admin("resets", this::resetsCommand,
                get(PlayerVisibilityService.class)::visibleNames));
        welcomes = new WelcomeDisplays(this, sky, configHandle.get().welcome());
        welcomes.install(ctx.scope());
        registerListener(new Mechanics());
    }

    private void resetsCommand(CommandSender sender, String args) {
        Player viewer = sender instanceof Player p ? p : null;
        String[] parts = args.isBlank() ? new String[0] : args.split(" +");
        String targetName = parts.length > 0 ? parts[0] : (viewer != null ? viewer.getName() : "");
        boolean clear = parts.length > 1 && "clear".equalsIgnoreCase(parts[1]);
        if (targetName.isEmpty()) {
            sender.sendMessage(sky.message("player-only"));
            return;
        }
        sky.findPlayerByName(targetName).thenCompose(uid -> {
            if (uid == null) return CompletableFuture.completedFuture(sky.message("errors.player", targetName));
            return (clear ? resets.clear(uid) : resets.read(uid)).thenApply(count ->
                    clear ? sky.message("done") : sky.message("addons.resets", count));
        }).exceptionally(error -> {
            getSLF4JLogger().warn("Failed to run resets command for {}", targetName, error);
            return sky.message("errors.failed");
        }).thenAccept(scheduler().replyTo(sender));
    }

    @Override public int clearTemplateCache() { return configHandle.get().starter().clearCache(); }
    @Override public String id() { return "skyblock"; }
    @Override public Grid grid() { return configHandle.get().grid(); }
    @Override public List<Dimension> dimensions() { return configHandle.get().dimensions(); }
    @Override public List<Blueprint> blueprints() { return List.of(configHandle.get().blueprint()); }

    @Override
    public CompletableFuture<ChunkTemplate> template(String id, World.Environment env) {
        if (!"classic".equals(id)) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Unknown blueprint: " + id));
        }
        return configHandle.get().starter().load(getDataPath(), env, loads);
    }

    @Override
    public CompletableFuture<ChunkTemplate> customIslandTemplate(World.Environment dimension) {
        return template("classic", dimension);
    }

    private boolean clearOfPortals(Block block) {
        World w = block.getWorld();
        int bx = block.getX(), by = block.getY(), bz = block.getZ();
        for (BlockFace face : CARDINAL_FACES) {
            int x = bx + face.getModX(), y = by + face.getModY(), z = bz + face.getModZ();
            if (y < w.getMinHeight() || y >= w.getMaxHeight()) continue;
            if (((x >> 4) != (bx >> 4) || (z >> 4) != (bz >> 4))
                    && (!scheduler().isOnBlockThread(w, x, z) || !w.isChunkLoaded(x >> 4, z >> 4))) return false;
            if (w.getType(x, y, z) == Material.NETHER_PORTAL) return false;
        }
        return true;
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
            return scheduler().isOnBlockThread(block.getWorld(), block.getX(), block.getZ())
                    && block.getType() == Material.OBSIDIAN && clearOfPortals(block);
        }

        private boolean allowedReclaim(Player player, Block block) {
            var island = sky.at(block.getWorld().getUID(), block.getX(), block.getZ());
            if (island == null) return false;
            return sky.bypass(player)
                    || sky.allowedBoth(island.id(), block.getWorld(), player.getUniqueId(), "bucket", "break");
        }

        private void exchange(Player player, Block block, EquipmentSlot hand, ItemStack bucket) {
            if (bucket.getAmount() > 1 && player.getInventory().firstEmpty() < 0) {
                player.sendMessage(sky.message("addons.space"));
                return;
            }
            block.setType(Material.AIR, true);
            ItemStack lava = ItemStack.of(Material.LAVA_BUCKET);
            if (bucket.getAmount() == 1) player.getInventory().setItem(hand, lava);
            else {
                bucket.setAmount(bucket.getAmount() - 1);
                player.getInventory().setItem(hand, bucket);
                player.getInventory().addItem(lava);
            }
            var loc = block.getLocation().add(0.5, 0.5, 0.5);
            loc.getWorld().playSound(loc, Sound.ITEM_BUCKET_FILL_LAVA, 0.9F, 1.0F);
            loc.getWorld().spawnParticle(Particle.LAVA, loc, 8, 0.25, 0.25, 0.25);
        }

        @EventHandler
        public void welcome(SkyEvents.Changed event) {
            if (event.kind() == SkyEvents.Changed.Kind.RESET) recordReset(event.island().owner());
            welcomes.changed(event);
        }

        private void recordReset(UUID owner) {
            resets.increment(owner).exceptionally(ex -> {
                getSLF4JLogger().warn("Failed to increment resets stat for {}", owner, ex);
                return null;
            });
        }
    }
}
