package com.aether.sky.app.blueprint;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.engine.item.ItemCustomData;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.scene.SceneOverlayKit;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.world.ChunkRegionScanner.RegionBox;
import com.aether.engine.world.ChunkRegionScanner;
import com.aether.engine.world.ChunkTemplate;
import com.aether.engine.world.ChunkTemplateImporters;
import com.aether.sky.api.GameModeProfile.Blueprint;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import com.aether.sky.app.i18n.SkyFeedback;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Handles blueprint selection and capture by administrators. */
public final class BlueprintEditor {
    private record Selection(UUID worldId, RegionBox box) {}

    private static final class BlueprintSessionState {
        final SceneOverlayKit.Slot overlay = new SceneOverlayKit.Slot();
        volatile @Nullable Location start;
        volatile @Nullable Selection box;
    }

    private final AetherPlugin plugin;
    private final SkyService sky;
    private final SkyFeedback feedback;
    private final BlueprintCatalog catalog;
    private final SessionRegistry sessions;
    private final BackgroundIoExecutor disk;
    private SessionKey<BlueprintSessionState> stateKey;

    public BlueprintEditor(AetherPlugin plugin, SkyService sky, SkyFeedback feedback, BlueprintCatalog catalog) {
        this.plugin = plugin;
        this.sky = sky;
        this.feedback = feedback;
        this.catalog = catalog;
        sessions = plugin.get(SessionRegistry.class);
        disk = plugin.io(BackgroundIoExecutor.IoDomain.DISK);
    }

    public void install(com.aether.core.kernel.ResourceScope scope) {
        stateKey = sessions.keys().register("aethersky:blueprint_state",
                ignored -> new BlueprintSessionState(), state -> state.overlay.close(), true, scope);
    }

    private @Nullable BlueprintSessionState state(UUID id) {
        AetherSession session = sessions.find(id);
        return session == null ? null : session.get(stateKey);
    }

    private @Nullable BlueprintSessionState stateOrCreate(UUID id) {
        AetherSession session = sessions.find(id);
        return session == null ? null : session.getOrCreate(stateKey);
    }

    public void selection(Player player, RegionBox box, int ticks) {
        var state = stateOrCreate(player.getUniqueId());
        if (state != null) plugin.get(SceneOverlayKit.class).selection(
            state.overlay, player.getUniqueId(), player.getWorld(), box, ticks);
    }

    public void preview(Player player, String id) {
        UUID uid = player.getUniqueId();
        BlueprintSessionState state = stateOrCreate(uid);
        if (state == null) return;
        if ("exit".equals(id)) {
            state.overlay.clear();
            return;
        }
        List<Blueprint> options = catalog.options();
        int selected = 0;
        if (!id.isBlank()) {
            while (selected < options.size() && !options.get(selected).id().equals(id)) selected++;
        }
        if (selected == options.size()) throw new SkyProblem("errors.blueprint", id);
        Blueprint option = options.get(selected);
        Blueprint next = options.get((selected + 1) % options.size());
        player.closeInventory();
        Location anchor = player.getEyeLocation();
        anchor.add(anchor.getDirection().multiply(4));
        var links = feedback.link(sky.message("choose"), "create", option.id())
            .append(feedback.link(sky.message("next"), "preview", next.id()))
            .append(feedback.link(sky.message("exit"), "preview", "exit"));
        var kit = plugin.get(SceneOverlayKit.class);
        var overlay = state.overlay.replace();
        catalog.template(option.id(), World.Environment.NORMAL)
            .thenAcceptAsync(t -> kit.preview(overlay, uid, anchor, t, 600), disk)
            .whenComplete((ignored, failure) -> {
                if (!state.overlay.owns(overlay) || failure == null && overlay.isClosed()) return;
                if (failure != null) {
                    overlay.close();
                    feedback.failure(player, failure);
                } else {
                    player.sendMessage(links);
                }
            });
    }

    public void stop(Player player) {
        BlueprintSessionState state = state(player.getUniqueId());
        if (state != null) state.overlay.clear();
    }

    public void wand(Player player) {
        var item = ItemCustomData.update(ItemStack.of(Material.BLAZE_ROD), w -> w.putBoolean("sky_wand", true));
        player.getInventory().addItem(item);
        player.sendMessage(sky.message("wand"));
    }

    public Listener wandListener() {
        return new Listener() {
            @EventHandler public void onPlayerInteract(PlayerInteractEvent event) { select(event); }
        };
    }

    private void select(PlayerInteractEvent event) {
        if (event.getMaterial() != Material.BLAZE_ROD || event.getHand() != EquipmentSlot.HAND
                || event.getClickedBlock() == null) return;
        Player player = event.getPlayer();
        if (!player.hasPermission("aethersky.admin")) return;
        if (!ItemCustomData.readBoolean(event.getItem(), "sky_wand", false)) return;
        event.setCancelled(true);
        UUID id = player.getUniqueId();
        BlueprintSessionState state = stateOrCreate(id);
        if (state == null) return;
        Location pos = event.getClickedBlock().getLocation();
        if (event.getAction().isLeftClick()) {
            state.start = pos;
            state.box = null;
            player.sendMessage(sky.message("start"));
            return;
        }
        Location start = state.start;
        if (start == null || !start.getWorld().getUID().equals(pos.getWorld().getUID())) {
            player.sendMessage(sky.message("start"));
            return;
        }
        var box = new RegionBox(start.getBlockX(), start.getBlockY(), start.getBlockZ(),
                pos.getBlockX(), pos.getBlockY(), pos.getBlockZ());
        state.box = new Selection(pos.getWorld().getUID(), box);
        selection(player, box, 300);
    }

    public void save(Player player, String id) {
        catalog.validateName(id);
        BlueprintSessionState state = state(player.getUniqueId());
        Selection selection = state == null ? null : state.box;
        if (selection == null) throw new SkyProblem("errors.selection");
        World world = Bukkit.getWorld(selection.worldId());
        if (world == null) throw new SkyProblem("errors.world");
        RegionBox box = selection.box();
        int width = box.maxX() - box.minX() + 1;
        int depth = box.maxZ() - box.minZ() + 1;
        int height = box.maxY() - box.minY() + 1;
        if ((long) width * height * depth > 1_048_576L) throw new SkyProblem("errors.volume");
        var builder = ChunkTemplate.builder(width, height, depth, width / 2, 0, depth / 2);
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (int cx = box.minX() >> 4; cx <= box.maxX() >> 4; cx++) {
            for (int cz = box.minZ() >> 4; cz <= box.maxZ() >> 4; cz++) {
                int x = cx, z = cz;
                chain = chain.thenCompose(v -> capture(world, box, x, z, builder));
            }
        }
        chain.thenCompose(v -> catalog.save(id, builder.build()))
                .thenRun(() -> player.sendMessage(sky.message("saved", id)))
                .exceptionally(ex -> feedback.failure(player, ex));
    }

    private CompletableFuture<Void> capture(World world, RegionBox box, int cx, int cz, ChunkTemplate.Builder builder) {
        int x0 = Math.max(cx << 4, box.minX()), z0 = Math.max(cz << 4, box.minZ());
        var slice = new RegionBox(x0, box.minY(), z0, Math.min((cx << 4) + 15, box.maxX()), box.maxY(), Math.min((cz << 4) + 15, box.maxZ()));
        return world.getChunkAtAsync(cx, cz)
                .thenCompose(chunk -> plugin.scheduler().supplyAtChunk(world, cx, cz,
                        () -> ChunkRegionScanner.captureRegion(world, slice, x0, box.minY(), z0)))
                .thenAcceptAsync(t -> {
                    for (int i = 0; i < t.volume(); i++) {
                        int x = i % t.sizeX(), y = i / (t.sizeX() * t.sizeZ()), z = (i / t.sizeX()) % t.sizeZ();
                        String state = t.stateAt(x, y, z);
                        if ("minecraft:air".equals(state) || "minecraft:void_air".equals(state) || "minecraft:cave_air".equals(state)) continue;
                        int dx = x + x0 - box.minX(), dz = z + z0 - box.minZ();
                        builder.set(dx, y, dz, state);
                        byte[] nbt = t.blockEntityNbtAt(x, y, z);
                        if (nbt != null) builder.setBlockEntityNbt(dx, y, dz, nbt);
                    }
                }, disk);
    }

    public void importFile(Player player, String name) {
        Path input = catalog.importPath(name);
        String id = name.substring(0, name.indexOf('.'));
        catalog.validateName(id);
        plugin.get(ChunkTemplateImporters.class).load(input)
                .thenCompose(template -> catalog.save(id, template))
                .thenRun(() -> player.sendMessage(sky.message("imported", id)))
                .exceptionally(ex -> feedback.failure(player, ex));
    }
}
