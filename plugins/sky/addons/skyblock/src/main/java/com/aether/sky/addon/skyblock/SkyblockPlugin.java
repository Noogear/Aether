package com.aether.sky.addon.skyblock;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.scene.SceneEngine;
import com.aether.engine.scene.SceneSpec;
import com.aether.engine.text.CompiledNamespace;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.world.ChunkTemplate;
import com.aether.sky.api.GameModeProfile;
import com.aether.sky.api.SkyChangeEvent;
import com.aether.sky.api.SkyService;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** Supplies the classic three-dimensional island and survival mechanics. */
public final class SkyblockPlugin extends AetherPlugin implements GameModeProfile {
    private final Grid grid = new Grid(32, 3, 25, 80);

    @Override protected List<Object> components() { return List.of((ComponentLifecycle) this::install); }

    private void install(ComponentContext ctx) {
        var sky = get(SkyService.class);
        ctx.scope().own(sky.bind(this));
        ctx.scope().own(get(PlaceholderService.class).registerNamespace(CompiledNamespace.builder("skyblock")
                .exact("resets", p -> p == null ? "0" : String.valueOf(sky.resets(p.getUniqueId()))).build(), true));
        ctx.scope().own(sky.commands().admin("resets", (player, args) -> {
            String[] parts = args.split(" ");
            var target = args.isBlank() ? player : Bukkit.getPlayerExact(parts[0]);
            if (target == null) {
                player.sendMessage(sky.text(player, "addons.offline"));
                return;
            }
            if (parts.length > 1 && "clear".equalsIgnoreCase(parts[1])) {
                sky.commands().done(player, sky.clearResets(target.getUniqueId()));
            } else player.sendMessage(sky.text(player, "addons.resets", sky.resets(target.getUniqueId())));
        }));
        registerListener(new Mechanics(sky));
    }

    @Override public String id() { return "skyblock"; }
    @Override public Grid grid() { return grid; }

    @Override
    public List<Dimension> dimensions() {
        return List.of(new Dimension("sky_islands", World.Environment.NORMAL, Biome.PLAINS),
                new Dimension("sky_nether", World.Environment.NETHER, Biome.NETHER_WASTES),
                new Dimension("sky_end", World.Environment.THE_END, Biome.THE_END));
    }

    @Override
    public List<Blueprint> blueprints() {
        return List.of(new Blueprint("classic", "@addons.classic", "@addons.classic-desc",
                "", 0, 0, List.of(), Map.of(World.Environment.NORMAL, Biome.PLAINS,
                World.Environment.NETHER, Biome.NETHER_WASTES, World.Environment.THE_END, Biome.THE_END)));
    }

    @Override
    public CompletableFuture<ChunkTemplate> template(String id, World.Environment env) {
        var file = getDataPath().resolve("classic_" + env.name().toLowerCase(java.util.Locale.ROOT) + ".aeth");
        return io(BackgroundIoExecutor.IoDomain.DISK).supply(() -> Starter.load(file, env));
    }

    private final class Mechanics implements Listener {
        private final SkyService sky;
        Mechanics(SkyService sky) { this.sky = sky; }

        @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
        public void reclaim(PlayerInteractEvent event) {
            var player = event.getPlayer();
            var block = event.getClickedBlock();
            if (event.getAction() != Action.RIGHT_CLICK_BLOCK || event.getHand() != EquipmentSlot.HAND || block == null) return;
            if (player.getGameMode() != GameMode.SURVIVAL || block.getType() != Material.OBSIDIAN) return;
            var bucket = player.getInventory().getItemInMainHand();
            if (bucket.getType() != Material.BUCKET) return;
            var island = sky.at(block.getWorld().getUID(), block.getX(), block.getZ());
            if (island == null || !sky.allowed(island.id(), player.getUniqueId(), "bucket")
                    || !sky.allowed(island.id(), player.getUniqueId(), "break")) return;
            event.setCancelled(true);
            exchange(player, block, bucket);
        }

        private void exchange(org.bukkit.entity.Player player, org.bukkit.block.Block block, ItemStack bucket) {
            if (bucket.getAmount() > 1 && player.getInventory().firstEmpty() < 0) {
                player.sendMessage(sky.text(player, "addons.space"));
                return;
            }
            block.setType(Material.AIR, false);
            ItemStack lava = ItemStack.of(Material.LAVA_BUCKET);
            if (bucket.getAmount() == 1) player.getInventory().setItemInMainHand(lava);
            else {
                bucket.setAmount(bucket.getAmount() - 1);
                player.getInventory().addItem(lava);
            }
        }

        @EventHandler
        public void welcome(SkyChangeEvent event) {
            if (!sky.welcomeEnabled()) return;
            if (event.kind() != SkyChangeEvent.Kind.CREATE && event.kind() != SkyChangeEvent.Kind.RESET) return;
            var island = event.island();
            var area = island.area();
            for (World world : sky.worlds()) {
                if (sky.dimension(world).environment() != World.Environment.NORMAL) continue;
                var text = SceneSpec.TextNode.simple(Component.text(sky.text(Bukkit.getPlayer(island.owner()), "addons.welcome", island.name())));
                var scene = get(SceneEngine.class).spawnGroup(world, area.anchorX() + 2.5, area.baseY() + 5.1,
                        area.anchorZ() + 0.5, 0, 0, List.of(text), 32, p -> p.getUniqueId().equals(island.owner()));
                var registration = container().scope().register(scene);
                scheduler().runGlobalDelayed(600, registration::close);
            }
        }
    }
}
