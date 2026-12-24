package com.aether.sky.addon.scanner;

import com.aether.core.config.YamlLoader;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.core.registry.TypeRegistry;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.gameplay.protection.RegionQuotaService;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandFlightPolicy;
import com.aether.sky.api.IslandGrowthService;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import org.bukkit.Material;
import org.bukkit.entity.Player;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Purchases island upgrades and exposes quota, flight and leaderboard projections. */
public final class ScannerPlugin extends AetherPlugin {
    private final KeyedCoalescer.SingleFlight<UUID> purchases = new KeyedCoalescer.SingleFlight<>();
    private SkyService sky;
    private TypeRegistry<UpgradeNode> nodes;
    private Growth growth;

    @Override protected List<Object> components() { return List.of((ComponentLifecycle) this::install); }

    private void install(ComponentContext ctx) {
        sky = get(SkyService.class);
        var path = getDataPath().resolve("upgrades.yml");
        if (!Files.isRegularFile(path)) saveResource("upgrades.yml", false);
        nodes = UpgradeNode.parse(YamlLoader.loadFile(path));
        growth = new Growth(sky, nodes, scheduler());
        registerListener(growth);
        ctx.scope().own(sky.initialize("sky_scanner", growth::load));
        publishService(IslandGrowthService.class, growth);
        publishService(IslandFlightPolicy.class, (i, p, allowed) -> allowed || growth.level(i.id(), "island_fly") > 0);
        var scope = ctx.scope();
        scope.own(get(RegionQuotaService.class).registerProvider(growth));
        scope.own(sky.modifiers().register("sky_scanner", growth));
        scope.own(sky.views().extension(this, "sky_scanner:growth", Material.EXPERIENCE_BOTTLE, "addons.growth", "upgrade"));
        scope.own(sky.commands().player("upgrade", this::upgrade));
        scope.own(sky.commands().player("level", (p, a) -> p.sendMessage(rank(p, sky.require(p, "")))));
        scope.own(sky.commands().player("top", (p, a) -> top(p)));
    }

    private void upgrade(Player p, String args) {
        var island = sky.require(p, "upgrade");
        if (args.isEmpty()) {
            menu(p, island);
            return;
        }
        String[] parts = args.split(" ");
        var node = nodes.require(parts[0]);
        int next = growth.level(island.id(), node.id()) + 1;
        long price = node.price(next);
        for (String required : node.requires()) {
            if (growth.level(island.id(), required) == 0) throw new SkyProblem("addons.prerequisite", sky.text(p, "addons." + required));
        }
        int size = island.area().sizeChunks();
        if (node.id().equals("size")) {
            size = Math.toIntExact(size + node.step());
            if (size > island.area().maxSizeChunks()) throw new SkyProblem("addons.limit");
        }
        String action = "upgrade " + node.id() + " " + next + " " + island.version();
        String title = sky.text(p, "addons.buy", sky.text(p, "addons." + node.id()), next, price);
        if (size != island.area().sizeChunks() && parts.length == 1) {
            p.closeInventory();
            sky.geometry().preview(p, island, size);
            scheduler().runOnEntityDelayed(p, 100, () -> {
                if (island.equals(sky.member(p.getUniqueId()))) sky.commands().confirm(p, action, args, title);
            }, null);
            return;
        }
        if (!sky.commands().confirm(p, action, args, title)) return;
        int target = size;
        var actor = p.getUniqueId();
        sky.commands().done(p, purchases.run(island.id(), () -> growth.purchase(island, actor, node, next, target)));
    }

    private void menu(Player p, Island island) {
        List<Entry> entries = new ArrayList<>();
        entries.add(sky.views().button(Material.NETHER_STAR, sky.text(p, "addons.top"), rank(p, island), () -> top(p)));
        for (var node : nodes.values()) {
            int level = growth.level(island.id(), node.id());
            String title = sky.text(p, "addons.upgrade", sky.text(p, "addons." + node.id()), level, node.limit());
            String lore = level >= node.limit() ? sky.text(p, "addons.max") : details(p, node, level + 1);
            entries.add(sky.views().button(level >= node.limit() ? Material.EMERALD : Material.EXPERIENCE_BOTTLE, title,
                    lore, () -> sky.commands().run(p, "upgrade", node.id())));
        }
        sky.views().list(p, rank(p, island), entries);
    }

    private String details(Player p, UpgradeNode node, int next) {
        String key = switch (node.id()) {
            case "island_fly" -> "addons.unlock";
            case "machine_boost" -> "addons.percent";
            case "size" -> "addons.chunks";
            default -> "addons.step";
        };
        String effect = sky.text(p, key, node.step());
        String text = sky.text(p, "addons.tier", node.points(), node.price(next), effect);
        for (String id : node.requires()) {
            text = sky.text(p, "addons.needs", text, sky.text(p, "addons." + id));
        }
        return text;
    }

    private String rank(Player p, Island island) {
        var rank = growth.rank(island.id());
        return sky.text(p, "addons.rank", island.name(), rank.level(), rank.position());
    }

    private void top(Player p) {
        List<Entry> entries = new ArrayList<>();
        for (var row : growth.top(100)) {
            Island island = sky.island(row.island());
            if (island != null) entries.add(sky.views().button(Material.GOLD_INGOT, rank(p, island), island.name(),
                    () -> sky.commands().run(p, "visit", island.id().toString())));
        }
        sky.views().list(p, sky.text(p, "addons.top"), entries);
    }
}
