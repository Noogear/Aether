package com.aether.sky.addon.growth;

import com.aether.engine.text.MessageBundle;
import com.aether.core.config.ConfigHandle;
import com.aether.core.config.YamlSync;
import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.item.ItemFactory;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.ui.hud.HudArbitrator;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.player.PlayerVisibilityService;
import com.aether.gameplay.protection.RegionQuotaService;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandBankService;
import com.aether.sky.api.IslandGrowthService;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import io.papermc.paper.datacomponent.DataComponentTypes;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Material;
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
        configHandle = ConfigHandle.ofCodec("sky-growth", getDataPath().resolve("upgrades.yml"), UpgradeNode.CONFIG_CODEC)
                .defaultResource(() -> getResource("upgrades.yml"))
                .syncMode(YamlSync.SyncMode.MERGE_MISSING)
                .afterCommit(ignored -> {
                    Growth g = growth;
                    if (g != null) g.scheduleRebuild();
                })
                .build();
        ctx.registerReloadable(configHandle);
        var scope = ctx.scope();
        scope.own(sky.registerReloadable(configHandle));
        registerListener(new ChangeListener());
        scope.own(get(SharedDatabaseRegistry.class).onPublishAsync("aether-sky", db -> attachDatabase(ctx, db)));
        scope.own(sky.views().extension(this, "sky_growth:growth", Material.EXPERIENCE_BOTTLE, "addons.growth", "upgrade"));
        scope.own(sky.commands().player("upgrade", this::upgrade));
        scope.own(sky.commands().player("level", this::level, this::visibleNames));
        scope.own(sky.commands().player("top", (p, a) -> top(p)));
    }

    private java.util.concurrent.CompletableFuture<Void> attachDatabase(ComponentContext ctx, SharedDatabaseRegistry.Handle db) {
        return io(BackgroundIoExecutor.IoDomain.DATABASE).run(() -> {
            var scope = ctx.scope();
            Growth created = new Growth(sky, db, configHandle, scheduler());
            growth = created;
            scope.own(db.registerTable("sky_island_upgrades", List.of(), created::load));
            scope.own(sky.onReset("sky_growth", created::reset));
            scope.own(sky.onReady(() -> scheduler().runAsync(created::rebuild)));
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

    private List<String> visibleNames(Player viewer) {
        var visible = get(PlayerVisibilityService.class);
        return Bukkit.getOnlinePlayers().stream()
                .filter(p -> visible.canSee(viewer, p))
                .map(Player::getName).toList();
    }

    private Growth requireGrowth() {
        Growth g = growth;
        if (g == null) throw new SkyProblem("loading");
        return g;
    }

    private String nodeTitle(Player p, UpgradeNode node) {
        return node.title() != null ? node.title() : sky.text(p, "addons." + node.id());
    }

    private void level(Player p, String arg) {
        if (arg.isBlank()) {
            p.sendMessage(rank(sky.require(p, "")));
            return;
        }
        String name = arg.strip();
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) {
            Island target = sky.member(online.getUniqueId());
            if (target == null) p.sendMessage(sky.message("errors.island"));
            else p.sendMessage(rank(target));
            return;
        }
        sky.findPlayerByName(name).thenAccept(uid -> {
            Island target = uid == null ? null : sky.member(uid);
            if (target == null) p.sendMessage(sky.message("errors.island"));
            else p.sendMessage(rank(target));
        }).exceptionally(ex -> {
            getSLF4JLogger().warn("Failed to query level for {}", arg, ex);
            p.sendMessage(sky.message("errors.failed"));
            return null;
        });
    }

    private void upgrade(Player p, String args) {
        Growth g = requireGrowth();
        var island = sky.require(p, "upgrade");
        if (args.isEmpty()) {
            menu(p, g, island);
            return;
        }
        String[] parts = args.split(" +");
        boolean previewOnly = parts.length > 1 && "preview".equalsIgnoreCase(parts[1]);
        var node = g.tree().require(parts[0]);
        int next = g.level(island.id(), node.id()) + 1;
        long price = node.price(next);
        for (String required : node.requires()) {
            if (g.level(island.id(), required) == 0) {
                throw new SkyProblem("addons.prerequisite", nodeTitle(p, g.tree().require(required)));
            }
        }
        int size = island.area().sizeChunks();
        if ("size".equals(node.id())) {
            size = Math.toIntExact(size + node.step());
            if (size > island.area().maxSizeChunks()) throw new SkyProblem("addons.limit");
            if (previewOnly) {
                startPreview(p, island, size);
                return;
            }
        }
        int target = size;
        UUID actor = p.getUniqueId();
        String title = sky.text(p, "addons.buy", nodeTitle(p, node), next, sky.formatMoney(price));
        sky.commands().confirm(p, title, Component.text(details(p, g, island, node, next - 1, next)), () ->
                sky.commands().done(p, g.purchase(island, actor, node, next, target)));
    }

    private void startPreview(Player p, Island island, int size) {
        sky.previewExpansion(p, island, size);
        get(HudArbitrator.class).setActionBar(p.getUniqueId(), PREVIEW_HUD, 65,
                sky.message("addons.growth-preview-active"), 5000L);
    }

    private void menu(Player p, Growth g, Island island) {
        UUID actor = p.getUniqueId();
        Registration guard = get(ViewNavHub.class).beginAsyncTransition(actor);
        io(BackgroundIoExecutor.IoDomain.DATABASE).supply(() -> computeAvailableFunds(actor, island)).whenComplete((funds, ex) -> {
            if (ex != null) {
                getSLF4JLogger().error("Failed to query available funds for {}", actor, ex);
                scheduler().runOnEntity(p, () -> {
                    guard.close();
                    sky.commands().done(p, CompletableFuture.failedFuture(ex));
                }, guard::close);
                return;
            }
            long available = funds;
            scheduler().runOnEntity(p, () -> {
                try {
                    sky.views().list(p, MessageBundle.plain(p, rank(island)), () -> {
                        List<Entry> entries = new ArrayList<>();
                        entries.add(sky.views().button(Material.NETHER_STAR, sky.text(p, "addons.top"), MessageBundle.plain(p, rank(island)), () -> top(p)));
                        for (var node : g.tree().values()) entries.add(buildNodeEntry(p, g, island, node, available));
                        return entries;
                    }, island.id());
                } finally {
                    guard.close();
                }
            }, guard::close);
        });
    }

    private long computeAvailableFunds(UUID actor, Island island) {
        var ledger = find(EconomyLedgerService.class);
        if (ledger == null) return Long.MAX_VALUE;
        if (sky.allowed(island.id(), actor, "sky_bank:spend")) {
            var bank = find(IslandBankService.class);
            if (bank != null) {
                long islandBal = bank.balance(island.id());
                long wallet = ledger.balanceMinor(AccountId.player(actor), sky.currency());
                return Math.max(islandBal, wallet);
            }
        }
        return ledger.balanceMinor(AccountId.player(actor), sky.currency());
    }

    private record Visual(NamedTextColor color, Material icon) {}

    private static Visual visualFor(boolean maxed, boolean locked, boolean affordable) {
        if (maxed) return new Visual(NamedTextColor.GREEN, Material.EMERALD);
        if (locked) return new Visual(NamedTextColor.GRAY, Material.GRAY_DYE);
        return affordable
                ? new Visual(NamedTextColor.GREEN, Material.EXPERIENCE_BOTTLE)
                : new Visual(NamedTextColor.RED, Material.GOLD_NUGGET);
    }

    private Entry buildNodeEntry(Player p, Growth g, Island island, UpgradeNode node, long funds) {
        int level = g.level(island.id(), node.id());
        boolean maxed = level >= node.limit();
        boolean locked = !maxed && node.requires().stream().anyMatch(r -> g.level(island.id(), r) == 0);
        boolean affordable = !maxed && !locked && funds >= node.price(level + 1);
        Visual visual = visualFor(maxed, locked, affordable);
        String title = sky.text(p, "addons.upgrade", nodeTitle(p, node), level, node.limit());
        String lore = maxed ? sky.text(p, "addons.max") : details(p, g, island, node, level, level + 1);
        var builder = ItemFactory.of(visual.icon()).name(Component.text(title, visual.color()));
        if (node.description() != null) builder.lore(Component.text(node.description(), NamedTextColor.GRAY));
        builder.lore(Component.text(lore));
        boolean canPreview = "size".equals(node.id()) && !maxed && !locked;
        if (canPreview) builder.lore(Component.text(sky.text(p, "addons.growth-preview"), NamedTextColor.AQUA));
        if (maxed) builder.set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true);
        return Entry.extension(builder.build(), click -> {
            boolean preview = canPreview && click.action() == MenuClick.Action.RIGHT;
            sky.commands().run(p, "upgrade", preview ? node.id() + " preview" : node.id());
        });
    }

    private String details(Player p, Growth g, Island island, UpgradeNode node, int current, int next) {
        long curVal = "size".equals(node.id()) ? island.area().sizeChunks() : node.base() + node.step() * current;
        long nextVal = curVal + node.step();
        String key = switch (node.id()) {
            case "island_fly" -> "addons.unlock";
            case "machine_boost" -> "addons.percent";
            case "size" -> "addons.chunks";
            default -> "addons.step";
        };
        String text = sky.text(p, "addons.tier", node.points(), sky.formatMoney(node.price(next)),
                sky.message(key, node.step()), sky.message("addons.growth-value", curVal, nextVal));
        for (String id : node.requires()) {
            text = sky.text(p, "addons.needs", text, nodeTitle(p, g.tree().require(id)));
        }
        return text;
    }

    private Component rank(Island island) {
        var rank = requireGrowth().rank(island.id());
        return sky.message("addons.rank", island.name(), rank.level(), rank.position());
    }

    private void top(Player p) {
        sky.views().list(p, sky.text(p, "addons.top"), () -> {
            List<Entry> entries = new ArrayList<>();
            String primaryWorld = sky.primaryWorld();
            for (var row : requireGrowth().top(100)) {
                Island island = sky.island(row.island());
                if (island == null) continue;
                boolean locked = sky.locked(island.id(), primaryWorld);
                String lore = sky.text(p, "addons.top-world", sky.text(p, locked ? "menus.private" : "menus.public"));
                entries.add(sky.views().button(locked ? Material.IRON_INGOT : Material.GOLD_INGOT,
                        MessageBundle.plain(p, rank(island)), lore, () -> sky.commands().run(p, "visit", island.id().toString())));
            }
            return entries;
        }, null);
    }
}
