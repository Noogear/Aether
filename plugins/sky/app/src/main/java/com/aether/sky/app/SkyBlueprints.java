package com.aether.sky.app;

import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyProblem;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.item.ItemCustomData;
import com.aether.engine.scene.SceneOverlayKit;
import com.aether.engine.world.BlockEditBatch;
import com.aether.engine.world.ChunkRegionScanner;
import com.aether.engine.world.ChunkRegionScanner.RegionBox;
import com.aether.engine.world.ChunkTemplate;
import com.aether.engine.world.ChunkTemplateImporters;
import com.aether.engine.world.WorldEditEngine;
import com.aether.sky.api.GameModeProfile.Blueprint;
import com.aether.sky.api.Island;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.structure.StructureRotation;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

final class SkyBlueprints implements Listener {
    private final SkyRuntime sky;
    private final Path folder;
    private final BackgroundIoExecutor disk;
    private final Map<String, Path> custom = new ConcurrentHashMap<>();
    private final Map<UUID, Registration> previews = new ConcurrentHashMap<>();
    private final Map<UUID, Location> starts = new ConcurrentHashMap<>();
    private final Map<UUID, RegionBox> boxes = new ConcurrentHashMap<>();

    SkyBlueprints(SkyRuntime sky) {
        this.sky = sky;
        folder = sky.plugin.getDataPath().resolve("blueprints");
        disk = sky.plugin.io(BackgroundIoExecutor.IoDomain.DISK);
        sky.plugin.container().scope().onClose(() -> previews.values().forEach(Registration::close));
    }

    CompletableFuture<Void> load() {
        return disk.run(() -> {
            try {
                Files.createDirectories(folder);
                try (var files = Files.list(folder)) {
                    files.filter(path -> path.getFileName().toString().matches("[a-z0-9_-]{1,40}\\.aeth"))
                            .filter(path -> !reserved(path.getFileName().toString().split("\\.")[0]))
                            .forEach(path -> custom.put(path.getFileName().toString().split("\\.")[0], path));
                }
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        });
    }

    private boolean reserved(String id) {
        return id.equals("exit") || id.startsWith("confirm-") || sky.mode().blueprints().stream().anyMatch(b -> b.id().equals(id));
    }

    List<Blueprint> catalog() {
        List<Blueprint> list = new ArrayList<>(sky.mode().blueprints());
        custom.keySet().stream().sorted().forEach(id -> list.add(new Blueprint(id, id, "@custom", "", 0, 0, List.of(), Map.of())));
        return list;
    }

    Blueprint blueprint(String id) {
        List<Blueprint> options = catalog();
        if (id.isBlank()) return options.getFirst();
        for (Blueprint option : options) if (option.id().equals(id)) return option;
        throw new SkyProblem("errors.blueprint", id);
    }

    void check(Player player, Blueprint blueprint, boolean reset) {
        var progress = sky.players.current(player).progress();
        if (!blueprint.permission().isEmpty() && !player.hasPermission(blueprint.permission())) throw new SkyProblem("errors.unlock");
        if (blueprint.maxUses() > 0 && progress.used(blueprint.id()) >= blueprint.maxUses()) throw new SkyProblem("errors.uses");
        long remaining = (reset ? progress.resetUntil() : progress.createUntil()) - System.currentTimeMillis();
        if (remaining > 0) throw new SkyProblem("errors.cooldown", (1 + remaining / 1000));
    }

    CompletableFuture<ChunkTemplate> template(String id, World.Environment env) {
        Path path = custom.get(id);
        if (path == null) return sky.mode().template(id, env);
        if (env == World.Environment.NORMAL) return ChunkTemplate.loadFromFileAsync(path, disk);
        return sky.mode().template(sky.mode().blueprints().getFirst().id(), env);
    }

    CompletableFuture<Void> paste(IslandData data, World world) {
        var edits = sky.plugin.get(WorldEditEngine.class);
        var plan = blueprint(data.blueprint);
        return template(data.blueprint, sky.dimension(world).environment()).thenApplyAsync(t -> prepare(data.area, world, t), disk)
                .thenCompose(batch -> sky.journal.record(data.id, world, batch.chunkKeys(), false)
                        .thenCompose(v -> edits.applyBatch(world, batch, WorldEditEngine.PasteOptions.ISLAND_PASTE))
                        .thenCompose(result -> {
                            if (result.chunksTouched() != batch.chunkCount()) throw new SkyProblem("errors.paste");
                            var biome = plan.biomes().get(sky.dimension(world).environment());
                            if (biome == null || biome.equals(sky.dimension(world).biome())) return CompletableFuture.completedFuture(null);
                            return edits.fillBiomes(world, batch.chunkKeys(), biome, WorldEditEngine.BiomeFillOptions.DEFAULT);
                        }))
                .thenCompose(v -> sky.mode().afterPaste(data.view(), world))
                .thenRun(() -> {
                    String dims = data.meta.getOrDefault("dimensions", "");
                    data.meta.put("dimensions", dims + "|" + sky.dimension(world).environment().name() + "|");
                    if (sky.dimension(world).environment() == World.Environment.NORMAL) {
                        data.homes.put("main", IslandSpot.at(anchor(data.view(), world)));
                    }
                });
    }

    private static BlockEditBatch prepare(Island.Area area, World world, ChunkTemplate t) {
        int ax = t.originX(), ay = t.originY(), az = t.originZ();
        for (int i = 0; i < t.volume(); i++) {
            int x = i % t.sizeX(), y = i / (t.sizeX() * t.sizeZ()), z = (i / t.sizeX()) % t.sizeZ();
            if ("minecraft:bedrock".equals(t.stateAt(x, y, z))) {
                ax = x;
                ay = y;
                az = z;
                break;
            }
        }
        int x = Math.subtractExact(area.anchorX(), ax), z = Math.subtractExact(area.anchorZ(), az);
        int y = Math.subtractExact(area.baseY(), ay);
        if (!area.contains(x, z) || !area.contains(x + t.sizeX() - 1, z + t.sizeZ() - 1)
                || y < world.getMinHeight() || (long) y + t.sizeY() > world.getMaxHeight()) throw new SkyProblem("errors.bounds");
        var batch = t.toEditBatch(x + t.originX(), y + t.originY(), z + t.originZ(), StructureRotation.NONE, true);
        if (batch.isEmpty()) throw new SkyProblem("errors.empty");
        return batch;
    }

    static Location anchor(Island island, World world) {
        var area = island.area();
        return new Location(world, area.anchorX() + 0.5, area.baseY() + 3, area.anchorZ() + 0.5);
    }

    void preview(Player player, String id) {
        stop(player);
        if ("exit".equals(id)) return;
        Blueprint option = blueprint(id);
        List<Blueprint> options = catalog();
        Blueprint next = options.get((options.indexOf(option) + 1) % options.size());
        player.closeInventory();
        var anchor = player.getEyeLocation();
        anchor.add(anchor.getDirection().multiply(4));
        UUID uid = player.getUniqueId();
        template(option.id(), World.Environment.NORMAL).thenApplyAsync(t ->
                sky.plugin.get(SceneOverlayKit.class).preview(uid, anchor, t), disk).thenAccept(scene ->
                sky.plugin.scheduler().runOnEntity(player, () -> {
                    if (!player.getWorld().equals(anchor.getWorld())) {
                        scene.close();
                        return;
                    }
                    display(player, scene, 600);
                    player.sendMessage(sky.commands.link(player, sky.text(player, "choose"), "create", option.id())
                            .append(sky.commands.link(player, sky.text(player, "next"), "preview", next.id())).append(sky.commands.link(player, sky.text(player, "exit"), "preview", "exit")));
                }, scene::close)).exceptionally(ex -> sky.commands.failure(player, ex));
    }

    private void display(Player player, Registration handle, int ticks) {
        UUID id = player.getUniqueId();
        stop(player);
        previews.put(id, handle);
        sky.plugin.scheduler().runGlobalDelayed(ticks, () -> {
            if (previews.remove(id, handle)) handle.close();
        });
    }

    void stop(Player player) {
        Registration previous = previews.remove(player.getUniqueId());
        if (previous != null) previous.close();
    }

    void wand(Player player) {
        var item = ItemCustomData.update(ItemStack.of(Material.BLAZE_ROD), w -> w.putBoolean("sky_wand", true));
        player.getInventory().addItem(item);
        player.sendMessage(sky.text(player, "wand"));
    }

    @EventHandler
    public void select(PlayerInteractEvent event) {
        Player player = event.getPlayer();
        if (event.getHand() != EquipmentSlot.HAND || event.getClickedBlock() == null || !player.hasPermission("aethersky.admin")) return;
        if (!ItemCustomData.readBoolean(event.getItem(), "sky_wand", false)) return;
        event.setCancelled(true);
        UUID id = player.getUniqueId();
        var pos = event.getClickedBlock().getLocation();
        if (event.getAction().isLeftClick()) {
            starts.put(id, pos);
            boxes.remove(id);
            player.sendMessage(sky.text(player, "start"));
            return;
        }
        var start = starts.get(id);
        if (start == null || start.getWorld() != pos.getWorld()) return;
        var box = new RegionBox(start.getBlockX(), start.getBlockY(), start.getBlockZ(), pos.getBlockX(), pos.getBlockY(), pos.getBlockZ());
        boxes.put(id, box);
        var scene = sky.plugin.get(SceneOverlayKit.class).selection(id, pos.getWorld(), box);
        display(player, scene::close, 300);
    }

    void save(Player player, String id) {
        if (!id.matches("[a-z0-9_-]{1,40}") || reserved(id)) {
            throw new SkyProblem("errors.blueprint-name");
        }
        var box = boxes.get(player.getUniqueId());
        if (box == null) throw new SkyProblem("errors.selection");
        int width = box.maxX() - box.minX() + 1, depth = box.maxZ() - box.minZ() + 1;
        int height = box.maxY() - box.minY() + 1;
        if ((long) width * height * depth > 1_048_576L) throw new SkyProblem("errors.volume");
        World world = player.getWorld();
        Path file = folder.resolve(id + ".aeth");
        var builder = ChunkTemplate.builder(width, height, depth, width / 2, 0, depth / 2);
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (int cx = box.minX() >> 4; cx <= box.maxX() >> 4; cx++) {
            for (int cz = box.minZ() >> 4; cz <= box.maxZ() >> 4; cz++) {
                int x = cx, z = cz;
                chain = chain.thenCompose(v -> capture(world, box, x, z, builder));
            }
        }
        chain.thenCompose(v -> builder.build().saveToFileAsync(file, disk)).thenRun(() -> {
            custom.put(id, file);
            player.sendMessage(sky.text(player, "saved", id));
        }).exceptionally(ex -> sky.commands.failure(player, ex));
    }

    private CompletableFuture<Void> capture(World world, RegionBox box, int cx, int cz, ChunkTemplate.Builder builder) {
        int x0 = Math.max(cx << 4, box.minX()), z0 = Math.max(cz << 4, box.minZ());
        var slice = new RegionBox(x0, box.minY(), z0, Math.min((cx << 4) + 15, box.maxX()), box.maxY(), Math.min((cz << 4) + 15, box.maxZ()));
        return world.getChunkAtAsync(cx, cz).thenCompose(chunk -> sky.plugin.scheduler().supplyAtChunk(world, cx, cz,
                () -> ChunkRegionScanner.captureRegion(world, slice, x0, box.minY(), z0))).thenAcceptAsync(t -> {
            for (int i = 0; i < t.volume(); i++) {
                int x = i % t.sizeX(), y = i / (t.sizeX() * t.sizeZ()), z = (i / t.sizeX()) % t.sizeZ();
                int dx = x + x0 - box.minX(), dz = z + z0 - box.minZ();
                builder.set(dx, y, dz, t.stateAt(x, y, z));
                var nbt = t.blockEntityNbtAt(x, y, z);
                if (nbt != null) builder.setBlockEntityNbt(dx, y, dz, nbt);
            }
        }, disk);
    }

    void importFile(Player player, String name) {
        if (!name.matches("[a-z0-9_-]{1,40}\\.(schem|nbt)")) throw new SkyProblem("errors.file");
        String id = name.substring(0, name.indexOf('.'));
        if (reserved(id)) throw new SkyProblem("errors.blueprint-name");
        Path output = folder.resolve(id + ".aeth");
        sky.plugin.get(ChunkTemplateImporters.class).load(folder.resolve(name)).thenCompose(t -> t.saveToFileAsync(output, disk))
                .thenRun(() -> {
                    custom.put(id, output);
                    player.sendMessage(sky.text(player, "imported", id));
                }).exceptionally(ex -> sky.commands.failure(player, ex));
    }

    @EventHandler public void quit(PlayerQuitEvent event) { clear(event.getPlayer()); }
    @EventHandler public void world(PlayerChangedWorldEvent event) { clear(event.getPlayer()); }
    private void clear(Player player) {
        starts.remove(player.getUniqueId());
        boxes.remove(player.getUniqueId());
        stop(player);
    }
}
