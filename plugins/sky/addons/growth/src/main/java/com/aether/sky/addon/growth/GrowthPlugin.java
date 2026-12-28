package com.aether.sky.addon.growth;

import com.aether.core.config.ConfigHandle;
import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.engine.item.ItemFactory;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.text.CompiledNamespace;
import com.aether.engine.text.MessageBundle;
import com.aether.engine.ui.hud.HudArbitrator;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.gameplay.player.PlayerVisibilityService;
import com.aether.gameplay.protection.RegionQuotaService;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandGrowthService;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyPlaceholders;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import io.papermc.paper.datacomponent.DataComponentTypes;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Material;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Island upgrade tree, area expansion, quota provider, flight unlock, and leaderboard. */
public final class GrowthPlugin extends AetherPlugin {
    private static final Key PREVIEW_HUD = Key.key("sky_growth", "preview");
    private SkyService sky;
    private ConfigHandle<UpgradeNode.Config> configHandle;
    private volatile @Nullable Growth growth;

    @Override protected List<Object> components() { return List.of((ComponentLifecycle) this::install); }

    private void install(ComponentContext ctx) {
        sky = get(SkyService.class);
        configHandle = sky.registerConfig(this, ctx, "sky-growth", "upgrades.yml", UpgradeNode.CONFIG_CODEC,
                builder -> builder.afterCommit(ignored -> {
                    Growth g = growth;
                    if (g != null) g.scheduleRebuild();
                }));
        var scope = ctx.scope();
        scope.own(sky.registerPlaceholders(CompiledNamespace.builder("growth")
                .exact("level", SkyPlaceholders.member(sky, "0", i -> stat(i, true)))
                .exact("rank", SkyPlaceholders.member(sky, "0", i -> stat(i, false)))
                .prefix("top_", SkyPlaceholders.ranked(this::rankedValue)).build()));
        registerListener(new ChangeListener());
        scope.own(get(SharedDatabaseRegistry.class).onPublishAsync("aether-sky", db -> attachDatabase(ctx, db)));
        scope.own(sky.views().extension(this, "sky_growth:growth", Material.EXPERIENCE_BOTTLE, "addons.growth", "upgrade"));
        scope.own(sky.commands().admin("growth", this::admin, this::suggestAdmin));
        scope.own(sky.commands().player("upgrade", this::upgrade, this::suggestUpgrade));
        scope.own(sky.commands().player("level", this::level, get(PlayerVisibilityService.class)::visibleNames));
        scope.own(sky.commands().player("top", (p, a) -> top(p)));
    }

    private String stat(Island island, boolean level) {
        Growth current = growth;
        if (current == null) return "0";
        var row = current.rank(island.id());
        return Long.toString(level ? row.level() : row.position());
    }

    private @Nullable String rankedValue(int rank, String field) {
        Growth current = growth;
        if (current == null) return "";
        var rows = current.top(rank);
        if (rows.size() < rank) return "";
        var row = rows.getLast();
        var island = sky.island(row.island());
        if (island == null) return "";
        return switch (field) {
            case "name" -> island.name();
            case "level" -> Long.toString(row.level());
            default -> null;
        };
    }

    private CompletableFuture<Void> attachDatabase(ComponentContext ctx, SharedDatabaseRegistry.Handle db) {
        return io(BackgroundIoExecutor.IoDomain.DATABASE).run(() -> {
            var scope = ctx.scope();
            Growth created = new Growth(sky, db, configHandle, scheduler());
            growth = created;
            scope.own(db.registerTable("sky_island_upgrades", List.of(), created::load));
            scope.own(sky.onReset("sky_growth", created::reset));
            scope.own(sky.onReady(created::scheduleRebuild));
            publishService(IslandGrowthService.class, created);
            scope.own(get(RegionQuotaService.class).registerProvider(created));
            scope.own(sky.modifiers().register("sky_growth", created));
        });
    }

    private final class ChangeListener implements Listener {
        @EventHandler
        public void onChanged(SkyEvents.Changed event) {
            Growth g = growth;
            if (g != null) g.change(event);
        }
    }

    private Growth requireGrowth() {
        Growth g = growth;
        if (g == null) throw new SkyProblem("loading");
        return g;
    }

    private String nodeTitle(Player p, UpgradeNode node) {
        return node.title() != null ? node.title() : sky.text(p, "addons." + node.id());
    }

    private List<String> suggestAdmin(CommandSender sender, String input) {
        var parts = input.split(" +", -1);
        if (parts.length == 1) return List.of("info", "set", "reset", "rebuild");
        if (!"info".equalsIgnoreCase(parts[0]) && !"set".equalsIgnoreCase(parts[0]) && !"reset".equalsIgnoreCase(parts[0])) {
            return List.of();
        }
        var prefix = input.substring(0, input.lastIndexOf(' ') + 1);
        if (parts.length == 2) {
            return get(PlayerVisibilityService.class).visibleNames(sender).stream().map(prefix::concat).toList();
        }
        var g = growth;
        if (parts.length != 3 || g == null) return List.of();
        return g.tree().values().stream().map(node -> prefix + node.id()).toList();
    }

    private List<String> suggestUpgrade(Player p, String input) {
        var g = growth;
        if (g == null) return List.of();
        if (!input.contains(" ")) return g.tree().values().stream().filter(n -> canBuy(p, n)).map(UpgradeNode::id).toList();
        var size = g.tree().find("size");
        return size != null && canBuy(p, size) ? List.of("size preview") : List.of();
    }

    private void admin(CommandSender sender, String args) {
        var g = requireGrowth();
        if (args.equalsIgnoreCase("rebuild")) {
            sky.commands().done(sender, CompletableFuture.runAsync(g::rebuild, scheduler()::runAsync));
            return;
        }
        var parts = args.strip().split(" +");
        if (parts.length < 2 || parts.length > 4) throw new SkyProblem("addons.growth-usage");
        sky.commands().afterAdminLookup(sender, sky.resolvePlayerId(parts[1]), player -> {
            var island = sky.member(player);
            if (island == null) throw new SkyProblem("errors.island");
            if ("info".equalsIgnoreCase(parts[0]) && parts.length < 4) info(sender, island, g, parts);
            else edit(sender, island, g, parts);
        });
    }

    private void info(CommandSender sender, Island island, Growth g, String[] parts) {
        var tree = g.tree();
        var selected = parts.length == 3 ? tree.find(parts[2]) : null;
        if (parts.length == 3 && selected == null) throw new SkyProblem("errors.invalid");
        var reply = scheduler().replyTo(sender);
        reply.accept(rank(island));
        for (var node : selected == null ? tree.values() : List.of(selected)) {
            reply.accept(sky.message("addons.upgrade", node.id(), g.level(island.id(), node.id()), g.effectiveLimit(island, node)));
        }
    }

    private void edit(CommandSender sender, Island island, Growth g, String[] parts) {
        int next;
        if ("reset".equalsIgnoreCase(parts[0]) && parts.length < 4) next = 0;
        else if ("set".equalsIgnoreCase(parts[0]) && parts.length == 4) {
            try {
                next = Integer.parseInt(parts[3]);
            } catch (NumberFormatException invalid) {
                throw new SkyProblem("addons.growth-usage");
            }
        } else throw new SkyProblem("addons.growth-usage");
        String key = parts.length < 3 ? null : parts[2];
        Player viewer = sender instanceof Player player ? player : null;
        var apply = g.adjust(island, viewer == null ? null : viewer.getUniqueId(), key, next);
        sky.commands().confirmAdmin(sender, sky.text(viewer, "addons.growth"),
                sky.message("addons.growth-edit", island.displayName(), key == null ? "*" : key, next),
                admin -> sky.commands().done(admin, apply.get()));
    }

    private void level(Player p, String arg) {
        if (arg.isBlank()) {
            p.sendMessage(rank(sky.require(p, "")));
            return;
        }
        sky.findPlayerByName(arg.strip()).thenApply(uid -> {
            Island target = uid == null ? null : sky.member(uid);
            return target == null ? sky.message("errors.island") : rank(target);
        }).exceptionally(ex -> {
            getSLF4JLogger().warn("Failed to query level for {}", arg, ex);
            return sky.message("errors.failed");
        }).thenAccept(scheduler().replyTo(p));
    }

    private void upgrade(Player p, String args) {
        Growth g = requireGrowth();
        var island = sky.require(p, "upgrade");
        if (args.isBlank()) {
            menu(p, g, island);
            return;
        }
        String[] parts = args.strip().split(" +");
        boolean previewOnly = parts.length == 2 && "size".equals(parts[0]) && "preview".equalsIgnoreCase(parts[1]);
        if (parts.length > 1 && !previewOnly) throw new SkyProblem("errors.invalid");
        var node = g.tree().find(parts[0]);
        if (node == null) throw new SkyProblem("errors.invalid");
        if (!canBuy(p, node)) throw new SkyProblem("addons.upgrade-locked");
        int next = g.level(island.id(), node.id()) + 1;
        long price = node.price(next);
        for (String required : node.requires()) {
            if (g.level(island.id(), required) == 0) {
                throw new SkyProblem("addons.prerequisite", nodeTitle(p, g.tree().require(required)));
            }
        }
        if (previewOnly) {
            startPreview(p, island, g.targetSize(island, node, next));
            return;
        }
        confirmPurchase(p, g, island, node, next, price);
    }

    private void confirmPurchase(Player p, Growth g, Island island, UpgradeNode node, int next, long price) {
        UUID actor = p.getUniqueId();
        var sessions = get(SessionRegistry.class);
        var coin = sky.currency();
        String title = sky.text(p, "addons.buy", nodeTitle(p, node), next, sky.formatMoney(price, coin));
        sky.commands().confirm(p, title, Component.text(details(p, g, island, node, next - 1, next)), viewer -> {
            if (!canBuy(viewer, node)) throw new SkyProblem("addons.upgrade-locked");
            sky.commands().done(viewer, g.purchase(island, actor, node, next, () -> g == growth
                    && sessions.onlinePlayer(actor) == viewer && coin.equals(sky.currency()) && canBuy(viewer, node)));
        });
    }

    private static boolean canBuy(Player actor, UpgradeNode node) {
        return node.permission().isEmpty() || actor.hasPermission(node.permission());
    }

    private void startPreview(Player p, Island island, int size) {
        sky.previewExpansion(p, island, size);
        get(HudArbitrator.class).setActionBar(p, PREVIEW_HUD, 65,
                sky.message("addons.growth-preview-active"), 5000L);
    }

    private void menu(Player p, Growth g, Island island) {
        UUID actor = p.getUniqueId();
        UUID islandId = island.id();
        get(ViewNavHub.class).openAfter(p, scheduler(), sky.availableFundsAsync(actor, island), available -> {
            if (g != growth || !island.sameIsland(sky.member(actor))) return;
            var source = ViewDataSource.syncSliced((context, offset, limit) -> {
                Island latest = sky.member(actor);
                if (g != growth || !island.sameIsland(latest) || !sky.allowed(islandId, actor, "upgrade")) {
                    return ViewDataSource.PageResult.EMPTY;
                }
                return ViewDataSource.mapPage(g.tree().values(), offset, limit,
                        () -> sky.views().button(Material.NETHER_STAR, sky.text(p, "addons.top"),
                                MessageBundle.plain(p, rank(latest)), () -> top(p)),
                        node -> buildNodeEntry(p, g, latest, node, available));
            });
            sky.views().list(p, MessageBundle.plain(p, rank(island)), source, islandId);
        }).exceptionally(failure -> {
            sky.commands().done(p, CompletableFuture.failedFuture(failure));
            return null;
        });
    }

    private record Visual(NamedTextColor color, Material icon) {}

    private static Visual visualFor(boolean maxed, boolean locked, boolean affordable) {
        if (maxed) return new Visual(NamedTextColor.GREEN, Material.EMERALD);
        if (locked) return new Visual(NamedTextColor.GRAY, Material.GRAY_DYE);
        return affordable
                ? new Visual(NamedTextColor.GREEN, Material.EXPERIENCE_BOTTLE)
                : new Visual(NamedTextColor.RED, Material.GOLD_NUGGET);
    }

    private static boolean locked(Growth g, Island island, UpgradeNode node, boolean denied, boolean maxed) {
        if (maxed) return false;
        if (denied) return true;
        for (String required : node.requires()) {
            if (g.level(island.id(), required) == 0) return true;
        }
        return false;
    }

    private Entry buildNodeEntry(Player p, Growth g, Island island, UpgradeNode node, long funds) {
        int level = g.level(island.id(), node.id());
        int limit = g.effectiveLimit(island, node);
        boolean maxed = level >= limit;
        boolean denied = !maxed && !canBuy(p, node);
        boolean locked = locked(g, island, node, denied, maxed);
        boolean eligible = !maxed && !locked;
        boolean affordable = eligible && funds >= node.price(level + 1);
        Visual visual = visualFor(maxed, locked, affordable);
        String title = sky.text(p, "addons.upgrade", nodeTitle(p, node), level, limit);
        String lore = maxed ? sky.text(p, "addons.max") : details(p, g, island, node, level, level + 1);
        var builder = ItemFactory.of(visual.icon()).name(Component.text(title, visual.color()));
        if (node.description() != null) builder.lore(Component.text(node.description(), NamedTextColor.GRAY));
        builder.lore(Component.text(lore));
        if (denied) builder.lore(Component.text(sky.text(p, "addons.upgrade-locked"), NamedTextColor.RED));
        boolean canPreview = eligible && "size".equals(node.id());
        if (canPreview) builder.lore(Component.text(sky.text(p, "addons.growth-preview"), NamedTextColor.AQUA));
        if (maxed) builder.set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true);
        return Entry.extension(builder.build(), click -> {
            boolean preview = canPreview && click.action() == MenuClick.Action.RIGHT;
            sky.commands().run(p, "upgrade", preview ? node.id() + " preview" : node.id());
        });
    }

    private String details(Player p, Growth g, Island island, UpgradeNode node, int current, int next) {
        long curVal = "size".equals(node.id()) ? island.area().sizeChunks() : node.base() + node.step() * current;
        long nextVal = "size".equals(node.id()) ? g.targetSize(island, node, next) : curVal + node.step();
        String key = switch (node.id()) {
            case "island_fly" -> "addons.unlock";
            case "machine_boost" -> "addons.percent";
            case "size" -> "addons.chunks";
            default -> "addons.step";
        };
        String text = sky.text(p, "addons.tier", node.points(), sky.formatMoney(node.price(next)),
                sky.message(key, nextVal - curVal), sky.message("addons.growth-value", curVal, nextVal));
        for (String id : node.requires()) {
            text = sky.text(p, "addons.needs", text, nodeTitle(p, g.tree().require(id)));
        }
        return text;
    }

    private Component rank(Island island) {
        var rank = requireGrowth().rank(island.id());
        return sky.message("addons.rank", island.displayName(), rank.level(), rank.position());
    }

    private void top(Player p) {
        var source = ViewDataSource.syncSliced((context, offset, limit) -> {
            var rows = requireGrowth().top(100);
            List<Entry> entries = new ArrayList<>(Math.min(limit, rows.size()));
            String primaryWorld = sky.primaryWorld();
            for (int i = offset; i < rows.size() && i - offset < limit; i++) {
                Island island = sky.island(rows.get(i).island());
                if (island == null) continue;
                boolean locked = sky.locked(island.id(), primaryWorld);
                String lore = sky.text(p, "addons.top-world", sky.text(p, locked ? "menus.private" : "menus.public"));
                entries.add(sky.views().button(locked ? Material.IRON_INGOT : Material.GOLD_INGOT,
                        MessageBundle.plain(p, rank(island)), lore, () -> sky.commands().run(p, "visit", island.id().toString())));
            }
            return new ViewDataSource.PageResult(entries, rows.size(), rows.size());
        });
        sky.views().list(p, sky.text(p, "addons.top"), source, null);
    }
}
