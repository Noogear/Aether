package com.aether.sky.addon.biomes;

import com.aether.core.config.YamlLoader;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.world.ChunkRegionScanner.RegionBox;
import com.aether.engine.world.WorldEditEngine;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.sky.api.SkyChangeEvent;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.Player;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Applies aligned biome changes after checking access, scope, cost and world identity. */
public final class BiomesPlugin extends AetherPlugin {
    private static final String CHANGE = "sky_biomes:change";
    private final Map<String, World.Environment> filters = new HashMap<>();
    private long rate;
    private SkyService sky;

    @Override protected List<Object> components() { return List.of((ComponentLifecycle) this::install); }

    private void install(ComponentContext ctx) {
        sky = get(SkyService.class);
        sky.permission(CHANGE, "manage");
        var config = getDataPath().resolve("config.yml");
        if (!Files.isRegularFile(config)) saveResource("config.yml", false);
        var yaml = YamlLoader.loadFile(config);
        rate = yaml.longValue("cost-per-chunk", 100);
        if (rate < 0) throw new IllegalArgumentException("cost-per-chunk");
        yaml.stringList("dimensions.nether").forEach(k -> filters.put(k, World.Environment.NETHER));
        yaml.stringList("dimensions.end").forEach(k -> filters.put(k, World.Environment.THE_END));
        yaml.stringList("dimensions.normal").forEach(k -> filters.put(k, World.Environment.NORMAL));
        ctx.scope().own(sky.commands().player("biome", this::command));
        ctx.scope().own(sky.views().register(this, "biome"));
        ctx.scope().own(sky.views().extension(this, "sky_biomes:change", Material.GRASS_BLOCK, "addons.biomes", "biome"));
    }

    private boolean matches(NamespacedKey key, World.Environment env) {
        var fallback = key.getNamespace().equals("minecraft") ? World.Environment.NORMAL : env;
        return filters.getOrDefault(key.toString(), fallback) == env;
    }

    private void command(Player p, String args) {
        var island = sky.require(p, CHANGE);
        var pos = p.getLocation();
        var world = pos.getWorld();
        int x = pos.getBlockX(), z = pos.getBlockZ();
        if (!island.equals(sky.at(world.getUID(), x, z))) throw new SkyProblem("addons.biome-region");
        var env = sky.dimension(world).environment();
        var registry = RegistryAccess.registryAccess().getRegistry(RegistryKey.BIOME);
        if (args.isEmpty()) {
            List<Entry> entries = new ArrayList<>();
            for (var biome : registry) {
                var key = registry.getKeyOrThrow(biome);
                if (matches(key, env)) entries.add(sky.views().button(Material.GRASS_BLOCK, key.toString(),
                        sky.text(p, "addons.biome-target", key), () -> sky.commands().run(p, "biome", key.toString())));
            }
            sky.views().list(p, sky.text(p, "addons.biomes"), entries);
            return;
        }
        var parts = args.split(" ");
        var key = NamespacedKey.fromString(parts[0]);
        if (key == null || !matches(key, env) || registry.get(key) == null) throw new SkyProblem("addons.biome-error");
        if (parts.length == 1) {
            sky.views().open(p, "biome", Map.of("biome", key.toString(), "x", String.valueOf(x), "z", String.valueOf(z)));
            return;
        }
        var region = BiomeArea.select(island.area(), parts, x, z);
        var chunks = region.chunks();
        long cost = Math.multiplyExact(rate, chunks.length);
        String action = "biome " + key + " area " + region.x() + " " + region.z() + " " + region.endX() + " " + region.endZ() + " " + env;
        if (!sky.commands().confirm(p, action, args, sky.text(p, "addons.biome-confirm", key, chunks.length, cost))) return;
        var box = new RegionBox(region.x(), world.getMinHeight(), region.z(), region.endX(), world.getMaxHeight() - 1, region.endZ());
        var actor = p.getUniqueId();
        var edits = get(WorldEditEngine.class);
        var target = registry.getOrThrow(key);
        sky.commands().done(p, sky.exclusive(island, actor, CHANGE, () -> sky.spend(actor, island.id(), cost, "biome", () ->
                sky.dirty(island.id(), world, chunks, true).thenCompose(v ->
                        edits.fillBiomes(world, box, target, WorldEditEngine.BiomeFillOptions.DEFAULT))
                        .thenAccept(result -> {
                            if (result.chunksTouched() != chunks.length) throw new SkyProblem("errors.paste");
                            sky.changed(island, SkyChangeEvent.Kind.BIOME);
                        }))));
    }
}
