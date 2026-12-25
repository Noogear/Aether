package com.aether.sky.app;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.item.ItemCustomData;
import com.aether.engine.scene.SceneOverlayKit;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.world.BlockEditBatch;
import com.aether.engine.world.ChunkRegionScanner;
import com.aether.engine.world.ChunkRegionScanner.RegionBox;
import com.aether.engine.world.ChunkTemplate;
import com.aether.engine.world.ChunkTemplateImporters;
import com.aether.engine.world.WorldEditEngine;
import com.aether.sky.api.GameModeProfile;
import com.aether.sky.api.GameModeProfile.Blueprint;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyProblem;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.structure.StructureRotation;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

final class SkyBlueprints implements Listener {
    private record Selection(UUID worldId, RegionBox box) {}

    private static final class BlueprintSessionState {
        final AtomicLong previewGen = new AtomicLong();
        volatile @Nullable Registration overlay;
        volatile @Nullable Location start;
        volatile @Nullable Selection box;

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

    private final SkyRuntime sky;
    private final SessionRegistry sessions;
    private final Path folder;
    private final BackgroundIoExecutor disk;
    private final Map<String, Path> custom = new ConcurrentHashMap<>();
    private final Cache<String, ChunkTemplate> cache = Caffeine.newBuilder()
            .maximumSize(32).expireAfterAccess(Duration.ofMinutes(30)).build();
    private SessionKey<BlueprintSessionState> stateKey;

    SkyBlueprints(SkyRuntime sky) {
        this.sky = sky;
        this.sessions = sky.plugin.get(SessionRegistry.class);
        folder = sky.plugin.getDataPath().resolve("blueprints");
        disk = sky.plugin.io(BackgroundIoExecutor.IoDomain.DISK);
    }

    void install(com.aether.core.kernel.ResourceScope scope) {
        stateKey = sessions.keys().register("aethersky:blueprint_state",
                ignored -> new BlueprintSessionState(), BlueprintSessionState::closeOverlay, true, scope);
    }

    CompletableFuture<Void> load() {
        return disk.run(() -> {
            try {
                Files.createDirectories(folder);
                Map<String, Path> found = new HashMap<>();
                try (var files = Files.list(folder)) {
                    files.filter(path -> path.getFileName().toString().matches("[a-z0-9_-]{1,40}\\.aeth"))
                            .forEach(path -> {
                                String id = path.getFileName().toString().split("\\.")[0];
                                if (!reserved(id)) found.put(id, path);
                            });
                }
                custom.clear();
                custom.putAll(found);
                cache.invalidateAll();
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        });
    }

    private boolean reserved(String id) {
        if (id.equals("exit") || id.startsWith("confirm-")) return true;
        GameModeProfile profile = sky.profile();
        if (profile == null) return false;
        for (Blueprint b : profile.blueprints()) {
            if (b.id().equals(id)) return true;
        }
        return false;
    }

    List<Blueprint> catalog() {
        List<Blueprint> list = new ArrayList<>(sky.mode().blueprints());
        custom.keySet().stream().sorted().forEach(id ->
                list.add(new Blueprint(id, new GameModeProfile.Display(id, "custom", "GRASS_BLOCK"),
                        "", new GameModeProfile.Pricing(0, null, 0), List.of(), Map.of())));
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
        if (env != World.Environment.NORMAL) {
            return sky.mode().template(sky.mode().blueprints().getFirst().id(), env);
        }
        ChunkTemplate cached = cache.getIfPresent(id);
        if (cached != null) return CompletableFuture.completedFuture(cached);
        return ChunkTemplate.loadFromFileAsync(path, disk).thenApply(tpl -> {
            cache.put(id, tpl);
            return tpl;
        });
    }

    CompletableFuture<Void> paste(IslandData data, World world) {
        var edits = sky.plugin.get(WorldEditEngine.class);
        var plan = blueprint(data.blueprint);
        var dim = sky.dimension(world);
        if (dim == null) return CompletableFuture.failedFuture(new SkyProblem("errors.world"));
        return template(data.blueprint, dim.environment())
                .thenApplyAsync(t -> prepare(data.area, world, t), disk)
                .thenCompose(batch -> sky.journal.record(data.id, world, batch.chunkKeys(), false)
                        .thenCompose(v -> edits.applyBatch(world, batch, WorldEditEngine.PasteOptions.ISLAND_PASTE))
                        .thenCompose(result -> {
                            if (result.chunksTouched() != batch.chunkCount()) throw new SkyProblem("errors.paste");
                            var biome = plan.biomes().get(dim.environment());
                            if (biome == null || biome.equals(dim.biome())) return CompletableFuture.completedFuture(null);
                            return edits.fillBiomes(world, batch.chunkKeys(), biome, WorldEditEngine.BiomeFillOptions.DEFAULT);
                        }))
                .thenCompose(v -> sky.mode().afterPaste(data.view(), world))
                .thenRun(() -> {
                    String dims = data.meta.getOrDefault("dimensions", "");
                    data.meta.put("dimensions", dims + "|" + dim.environment().name() + "|");
                    if (dim.environment() == World.Environment.NORMAL) {
                        data.homes.put("main", IslandSpot.at(anchor(data.view(), world)));
                    }
                });
    }

    private static BlockEditBatch prepare(Island.Area area, World world, ChunkTemplate t) {
        int ax = t.originX(), ay = t.originY(), az = t.originZ();
        int x = Math.subtractExact(area.anchorX(), ax);
        int z = Math.subtractExact(area.anchorZ(), az);
        int y = Math.subtractExact(area.baseY(), ay);
        if (!area.contains(x, z) || !area.contains(x + t.sizeX() - 1, z + t.sizeZ() - 1)
                || y < world.getMinHeight() || (long) y + t.sizeY() > world.getMaxHeight()) {
            throw new SkyProblem("errors.bounds");
        }
        var batch = t.toEditBatch(x + t.originX(), y + t.originY(), z + t.originZ(), StructureRotation.NONE, true);
        if (batch.isEmpty()) throw new SkyProblem("errors.empty");
        return batch;
    }

    static Location anchor(Island island, World world) {
        var area = island.area();
        return new Location(world, area.anchorX() + 0.5, area.baseY() + 3, area.anchorZ() + 0.5);
    }

    void showOverlay(Player player, Registration handle, int ticks) {
        AetherSession session = sessions.find(player.getUniqueId());
        if (session == null) {
            handle.close();
            return;
        }
        BlueprintSessionState state = session.getOrCreate(stateKey);
        Registration prev = state.swapOverlay(handle);
        if (prev != null) prev.close();
        sky.plugin.scheduler().runAsyncDelayed(ticks * 50L, () -> {
            if (state.clearOverlay(handle)) handle.close();
        });
    }

    void preview(Player player, String id) {
        UUID uid = player.getUniqueId();
        AetherSession session = sessions.find(uid);
        if (session == null) return;
        BlueprintSessionState state = session.getOrCreate(stateKey);
        long gen = state.previewGen.incrementAndGet();
        stop(player);
        if ("exit".equals(id)) return;
        Blueprint option = blueprint(id);
        List<Blueprint> options = catalog();
        Blueprint next = options.get((options.indexOf(option) + 1) % options.size());
        player.closeInventory();
        Location anchor = player.getEyeLocation();
        anchor.add(anchor.getDirection().multiply(4));
        template(option.id(), World.Environment.NORMAL)
                .thenApplyAsync(t -> sky.plugin.get(SceneOverlayKit.class).preview(uid, anchor, t), disk)
                .thenAccept(scene -> sky.plugin.scheduler().runOnEntity(player, () -> {
                    AetherSession cur = sessions.find(uid);
                    BlueprintSessionState curState = cur == null ? null : cur.get(stateKey);
                    if (curState != state || curState.previewGen.get() != gen || !player.getWorld().equals(anchor.getWorld())) {
                        scene.close();
                        return;
                    }
                    showOverlay(player, scene, 600);
                    player.sendMessage(sky.commands.link(player, sky.text(player, "choose"), "create", option.id())
                            .append(sky.commands.link(player, sky.text(player, "next"), "preview", next.id()))
                            .append(sky.commands.link(player, sky.text(player, "exit"), "preview", "exit")));
                }, scene::close))
                .exceptionally(ex -> sky.commands.failure(player, ex));
    }

    void stop(Player player) {
        AetherSession session = sessions.find(player.getUniqueId());
        BlueprintSessionState state = session == null ? null : session.get(stateKey);
        if (state != null) state.closeOverlay();
    }

    void wand(Player player) {
        var item = ItemCustomData.update(ItemStack.of(Material.BLAZE_ROD), w -> w.putBoolean("sky_wand", true));
        player.getInventory().addItem(item);
        player.sendMessage(sky.text(player, "wand"));
    }

    @EventHandler
    public void select(PlayerInteractEvent event) {
        if (event.getMaterial() != Material.BLAZE_ROD || event.getHand() != EquipmentSlot.HAND
                || event.getClickedBlock() == null) return;
        Player player = event.getPlayer();
        if (!player.hasPermission("aethersky.admin")) return;
        if (!ItemCustomData.readBoolean(event.getItem(), "sky_wand", false)) return;
        event.setCancelled(true);
        UUID id = player.getUniqueId();
        AetherSession session = sessions.find(id);
        if (session == null) return;
        BlueprintSessionState state = session.getOrCreate(stateKey);
        Location pos = event.getClickedBlock().getLocation();
        if (event.getAction().isLeftClick()) {
            state.start = pos;
            state.box = null;
            player.sendMessage(sky.text(player, "start"));
            return;
        }
        Location start = state.start;
        if (start == null || !start.getWorld().getUID().equals(pos.getWorld().getUID())) {
            player.sendMessage(sky.text(player, "start"));
            return;
        }
        var box = new RegionBox(start.getBlockX(), start.getBlockY(), start.getBlockZ(),
                pos.getBlockX(), pos.getBlockY(), pos.getBlockZ());
        state.box = new Selection(pos.getWorld().getUID(), box);
        var scene = sky.plugin.get(SceneOverlayKit.class).selection(id, pos.getWorld(), box);
        showOverlay(player, scene::close, 300);
    }

    void save(Player player, String id) {
        if (!id.matches("[a-z0-9_-]{1,40}") || reserved(id)) throw new SkyProblem("errors.blueprint-name");
        AetherSession session = sessions.find(player.getUniqueId());
        BlueprintSessionState state = session == null ? null : session.get(stateKey);
        Selection selection = state == null ? null : state.box;
        if (selection == null) throw new SkyProblem("errors.selection");
        World world = Bukkit.getWorld(selection.worldId());
        if (world == null) throw new SkyProblem("errors.world");
        RegionBox box = selection.box();
        int width = box.maxX() - box.minX() + 1;
        int depth = box.maxZ() - box.minZ() + 1;
        int height = box.maxY() - box.minY() + 1;
        if ((long) width * height * depth > 1_048_576L) throw new SkyProblem("errors.volume");
        Path file = folder.resolve(id + ".aeth");
        var builder = ChunkTemplate.builder(width, height, depth, width / 2, 0, depth / 2);
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (int cx = box.minX() >> 4; cx <= box.maxX() >> 4; cx++) {
            for (int cz = box.minZ() >> 4; cz <= box.maxZ() >> 4; cz++) {
                int x = cx, z = cz;
                chain = chain.thenCompose(v -> capture(world, box, x, z, builder));
            }
        }
        chain.thenCompose(v -> {
            ChunkTemplate built = builder.build();
            return built.saveToFileAsync(file, disk).thenRun(() -> {
                custom.put(id, file);
                cache.put(id, built);
            });
        }).thenRun(() -> player.sendMessage(sky.text(player, "saved", id)))
                .exceptionally(ex -> sky.commands.failure(player, ex));
    }

    private CompletableFuture<Void> capture(World world, RegionBox box, int cx, int cz, ChunkTemplate.Builder builder) {
        int x0 = Math.max(cx << 4, box.minX()), z0 = Math.max(cz << 4, box.minZ());
        var slice = new RegionBox(x0, box.minY(), z0, Math.min((cx << 4) + 15, box.maxX()), box.maxY(), Math.min((cz << 4) + 15, box.maxZ()));
        return world.getChunkAtAsync(cx, cz)
                .thenCompose(chunk -> sky.plugin.scheduler().supplyAtChunk(world, cx, cz,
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

    void importFile(Player player, String name) {
        if (!name.matches("[a-z0-9_-]{1,40}\\.(schem|nbt)")) throw new SkyProblem("errors.file");
        String id = name.substring(0, name.indexOf('.'));
        if (reserved(id)) throw new SkyProblem("errors.blueprint-name");
        Path output = folder.resolve(id + ".aeth");
        sky.plugin.get(ChunkTemplateImporters.class).load(folder.resolve(name))
                .thenCompose(t -> t.saveToFileAsync(output, disk).thenRun(() -> {
                    custom.put(id, output);
                    cache.put(id, t);
                }))
                .thenRun(() -> player.sendMessage(sky.text(player, "imported", id)))
                .exceptionally(ex -> sky.commands.failure(player, ex));
    }
}
