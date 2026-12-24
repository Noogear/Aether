package com.aether.sky.app;

import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.i18n.LocalizedViews;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.item.ItemFactory;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.skin.SkinService;
import com.aether.engine.skin.SkinSource;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.menu.MenuExtensionRegistry;
import com.aether.engine.ui.menu.MenuRefreshBus;
import com.aether.engine.ui.view.container.ContainerTemplate;
import com.aether.engine.ui.view.container.ContainerView;
import com.aether.engine.ui.view.core.ViewCatalog;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.engine.ui.view.core.ViewTemplate;
import com.aether.engine.ui.view.dialog.DialogTemplate;
import com.aether.engine.ui.view.dialog.DialogView;
import com.aether.gameplay.player.PlayerVisibilityService;
import com.aether.sky.api.IslandBankService;
import com.aether.sky.api.IslandGrowthService;
import com.aether.sky.api.SkyViews;
import com.aether.sky.domain.RoleLadder;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

final class SkyMenus implements SkyViews {
    static final Key HUB = Key.key("aethersky:hub");
    private static final Key GROWTH = Key.key("sky_scanner:growth");
    private final SkyRuntime sky;
    private LocalizedViews lists;
    private LocalizedViews editor;
    private final Map<String, LocalizedViews.Labels> labels = new HashMap<>();
    private final ViewCatalog catalog = new ViewCatalog("aethersky");
    private final MenuExtensionRegistry extensions;
    private final MenuRefreshBus refresh;
    private final ViewNavHub nav;
    private final PlaceholderService placeholders;
    private final ItemRegistry items;

    SkyMenus(SkyRuntime sky) {
        this.sky = sky;
        extensions = sky.plugin.get(MenuExtensionRegistry.class);
        refresh = sky.plugin.get(MenuRefreshBus.class);
        nav = sky.plugin.get(ViewNavHub.class);
        placeholders = sky.plugin.get(PlaceholderService.class);
        items = sky.plugin.get(ItemRegistry.class);
    }

    void install(ResourceScope scope) {
        for (String name : List.of("hub", "list", "gallery", "invite", "team", "settings", "economy", "danger", "perms",
                "advanced", "confirm", "profile", "rename", "coop", "homeedit", "create-role", "template-name", "permission-editor", "filter", "addhome")) {
            scope.own(register(sky.plugin, name));
        }
        scope.onClose(catalog::clear);
    }

    @Override
    public Registration register(Plugin owner, String name) {
        var layouts = labels.computeIfAbsent(owner.getName(), ignored -> LocalizedViews.labels(owner)).load(owner, name);
        if (name.equals("list")) lists = layouts;
        if (name.equals("permission-editor")) editor = layouts;
        return catalog.register(name, layouts.chinese(), req ->
                render(req.viewer(), name, layouts.select(sky.language(req.viewer().getUniqueId())), req.args()));
    }

    @Override
    public Registration extension(Plugin owner, String id, Material type, String title, String branch) {
        return extensions.register(new MenuExtensionRegistry.ExtensionItem(Key.key(id), owner.getName(), HUB, 10,
                p -> owner.isEnabled(), viewer -> icon(type, sky.text(viewer, title), sky.text(viewer, "command", "is " + branch)), click -> sky.commands.run(click.viewer(), branch, "")));
    }

    @Override
    public Registration submission(String id, java.util.function.BiConsumer<Player, Map<String, String>> handler) {
        return catalog.register(id, null, request -> {
            try {
                if (!sky.ready()) throw new SkyProblem("loading");
                handler.accept(request.viewer(), request.args());
            } catch (RuntimeException ex) {
                sky.commands.failure(request.viewer(), ex);
            }
            return true;
        });
    }

    private boolean render(Player p, String name, ViewTemplate template, Map<String, String> arguments) {
        Map<String, String> args = new HashMap<>(arguments);
        String branch = "coopselect".equals(args.get("branch")) ? "coopselect" : "search";
        args.put("branch", branch);
        if (name.equals("settings") || name.equals("economy")) {
            for (String id : List.of("bank", "warp", "decor", "biome")) {
                args.put("has_" + id, String.valueOf(sky.commands.commands().contains(id)));
            }
            args.put("has_chat", String.valueOf(sky.config.chat()));
        }
        var island = sky.member(p.getUniqueId());
        var d = island == null ? null : sky.repo.cached(island.id());
        if (d != null) profile(p, args, d);
        if (inspectOnly(name, p, d)) return true;
        if (template instanceof DialogTemplate dialog) {
            return DialogView.of(dialog).args(args).catalog(catalog).items(items).placeholders(placeholders)
                    .navHub(nav).scheduler(sky.plugin.scheduler()).open(p) != null;
        }
        var view = view((ContainerTemplate) template, args);
        view.source("sky:gallery", ViewDataSource.sync(ctx -> gallery(p)));
        view.source("sky:online", ViewDataSource.sync(ctx -> candidates(p, args.getOrDefault("filter", ""), branch.equals("coopselect") ? "coop" : "invite")));
        view.source("@ext:sky_scanner:growth", ViewDataSource.sync(ctx -> growth(p)));
        view.extensions(extensions, HUB, Set.of(GROWTH));
        return view.open(p) != null;
    }

    private boolean inspectOnly(String name, Player p, @org.jspecify.annotations.Nullable IslandData d) {
        if (!name.equals("perms") && !name.equals("advanced")) return false;
        if (d == null) throw new SkyProblem("errors.membership");
        if (d.owner.equals(p.getUniqueId())) return false;
        sky.commands.run(p, "expert", "");
        return true;
    }

    private ContainerView view(ContainerTemplate template, Map<String, String> args) {
        return ContainerView.of(template).catalog(catalog).args(args).items(items).placeholders(placeholders)
                .navHub(nav).scheduler(sky.plugin.scheduler()).refreshBus(refresh).refreshOn(HUB);
    }

    private void profile(Player p, Map<String, String> args, IslandData d) {
        args.put("name", d.name);
        args.put("description", d.meta.getOrDefault("description", ""));
        args.put("welcome", d.meta.getOrDefault("welcome", ""));
        args.put("owner", sky.team.playerName(d.owner));
        args.put("size", String.valueOf(d.area.sizeChunks()));
        args.put("count", String.valueOf(d.members.size()));
        args.put("public", String.valueOf(!d.locked));
        args.put("access", d.locked ? sky.text(p, "menus.private") : sky.text(p, "menus.public"));
        var growth = AetherServiceHub.find(IslandGrowthService.class);
        var rank = growth == null ? null : growth.rank(d.id);
        args.put("growth", rank == null ? "" : sky.text(p, "menus.growth", rank.level(), rank.position()));
        args.putIfAbsent("bank", "");
    }

    void open(Player p, String name) { open(p, name, Map.of()); }

    @Override
    public void open(Player p, String name, Map<String, String> args) {
        if (name.equals("inbox")) {
            inbox(p);
            return;
        }
        if (name.equals("visit")) {
            list(p, sky.text(p, "actions.visit"), candidates(p, "", "visit"));
            return;
        }
        if (name.equals("homes")) {
            homes(p);
            return;
        }
        if (name.equals("hub") && !args.containsKey("bank")) {
            var bank = AetherServiceHub.find(IslandBankService.class);
            var member = sky.member(p.getUniqueId());
            if (bank != null && member != null) {
                bank.balance(member.id()).whenComplete((balance, failure) -> sky.plugin.scheduler().runOnEntity(p, () ->
                        open(p, name, Map.of("bank", failure == null ? sky.text(p, "menus.balance", balance) : sky.text(p, "menus.bank-off"))), null));
                return;
            }
        }
        if (!catalog.open(p, name, null, args)) throw new SkyProblem("errors.panel", name);
    }

    @Override
    public void list(Player p, String title, List<Entry> entries) {
        sky.plugin.scheduler().runOnEntity(p, () -> liveList(p, title, () -> entries), null);
    }

    ContainerView editor(Player p, String title) {
        return view((ContainerTemplate) editor.select(sky.language(p.getUniqueId())), Map.of("title", title));
    }

    void liveList(Player p, String title, java.util.function.Supplier<List<Entry>> entries) {
        var template = (ContainerTemplate) lists.select(sky.language(p.getUniqueId()));
        view(template, Map.of("title", title)).source("sky:entries", ViewDataSource.sync(ctx -> entries.get())).open(p);
    }

    private List<Entry> growth(Player p) {
        var extension = extensions.findPinned(HUB, GROWTH, p);
        if (extension != null) return List.of(Entry.extension(extension.iconFactory().apply(p), extension.onClick()));
        var island = sky.member(p.getUniqueId());
        String size = island == null ? "" : sky.text(p, "menus.area", island.area().sizeChunks());
        return List.of(Entry.extension(icon(Material.MAP, sky.text(p, "menus.size"), size), click -> p.sendMessage(size)));
    }

    private String label(Player p, String value) {
        return value.startsWith("@") ? sky.text(p, value.substring(1)) : value;
    }

    private List<Entry> gallery(Player p) {
        var entries = new ArrayList<Entry>();
        for (var b : sky.blueprints.catalog()) {
            var item = ItemFactory.of(Material.GRASS_BLOCK).name(Component.text(label(p, b.title()), NamedTextColor.GREEN))
                    .lore(Component.text(label(p, b.description())), Component.text(sky.text(p, "menus.cost", b.priceMinor())), Component.text(sky.text(p, "menus.preview"))).build();
            entries.add(Entry.extension(item, click -> sky.commands.run(p, click.action() == MenuClick.Action.RIGHT ? "create" : "preview", b.id())));
        }
        return entries;
    }

    private List<Entry> candidates(Player p, String search, String branch) {
        var entries = new ArrayList<Entry>();
        var visible = sky.plugin.get(PlayerVisibilityService.class);
        var filter = com.aether.engine.ui.view.core.QueryFilterState.EMPTY.withQuery(search);
        for (Player target : sky.presence.players()) {
            if (p.equals(target) || !visible.canSee(p, target)) continue;
            if (!filter.matchesText(target.getName())) continue;
            entries.add(head(target.getUniqueId(), sky.text(p, "actions." + branch), click -> {
                if (branch.equals("coop")) open(p, "coop", Map.of("target", target.getName()));
                else sky.commands.run(p, branch, target.getName());
            }));
        }
        return entries;
    }

    private Entry head(UUID id, String lore, Consumer<MenuClick> click) {
        String name = sky.team.playerName(id);
        var head = icon(Material.PLAYER_HEAD, name, lore);
        var skin = new SkinSource.PlayerId(id, name);
        sky.plugin.get(SkinService.class).resolveSync(skin, null).ifPresent(s -> s.applyTo(head));
        return Entry.extension(head, click);
    }

    void pick(Player p, String branch, IslandData data) {
        if (List.of("kick", "transfer", "role", "uncoop", "unban").contains(branch)) {
            Set<UUID> ids = branch.equals("uncoop") ? data.coops.keySet() : branch.equals("unban") ? data.bans : data.members.keySet();
            list(p, sky.text(p, "actions." + branch), ids.stream().filter(id -> !id.equals(p.getUniqueId())).map(id ->
                    head(id, sky.text(p, "actions." + branch), click -> sky.commands.run(p, branch, id.toString()))).toList());
        } else list(p, sky.text(p, "actions." + branch), candidates(p, "", branch));
    }

    void roles(Player p, UUID target, IslandData data) {
        UUID actor = p.getUniqueId();
        if (actor.equals(target)) throw new SkyProblem("errors.self");
        if (!data.members.containsKey(target)) throw new SkyProblem("errors.member");
        int priority = data.priority(actor);
        RoleLadder.requireSuperior(priority, data.priority(target), 0);
        String name = sky.team.playerName(target);
        list(p, sky.text(p, "menus.role"), data.roles.entrySet().stream()
                .filter(e -> e.getValue().priority() < priority)
                .sorted(Map.Entry.<String, IslandData.Role>comparingByValue(
                        java.util.Comparator.comparingInt(IslandData.Role::priority).reversed()).thenComparing(Map.Entry::getKey))
                .map(e -> Entry.extension(icon(Material.BOOK, sky.roleName(p, e.getKey()), sky.text(p, "menus.assign", name, e.getValue().priority())),
                        click -> sky.commands.run(p, "role", target + " " + e.getKey()))).toList());
    }

    private void inbox(Player p) {
        List<Entry> entries = new ArrayList<>();
        for (var id : sky.team.inbox(p.getUniqueId())) {
            var island = sky.island(id);
            if (island != null) entries.add(Entry.extension(icon(Material.PAPER, island.name(), sky.text(p, "menus.reply")),
                    click -> sky.commands.run(p, click.action() == MenuClick.Action.RIGHT ? "deny" : "accept", id.toString())));
        }
        list(p, sky.text(p, "menus.inbox"), entries);
    }

    void people(Player p, String tab) {
        var data = sky.repo.cached(sky.commands.island(p).id());
        if (data == null) return;
        var entries = new ArrayList<Entry>();
        if (tab.equals("bans")) data.bans.forEach(id -> entries.add(head(id, sky.text(p, "menus.unban"), c -> sky.commands.run(p, "unban", id.toString()))));
        else if (tab.equals("coop")) data.coops.forEach((id, grant) -> entries.add(head(id, sky.text(p, "menus.uncoop", sky.roleName(p, grant.role())), c -> sky.commands.run(p, "uncoop", id.toString()))));
        else if (tab.equals("visitors")) {
            for (UUID id : sky.repo.directory.onlinePlayersOnIsland(data.id)) {
                if (!data.members.containsKey(id) && !data.coop(id)) entries.add(head(id, sky.text(p, "menus.expel"), c -> sky.commands.run(p, "expel", id.toString())));
            }
        } else data.members.forEach((id, member) -> entries.add(head(id, sky.text(p, "menus.roles", sky.roleName(p, member.role())), c -> {
            if (c.isShiftClick()) sky.commands.run(p, "kick", id.toString());
            else if (c.action() == MenuClick.Action.RIGHT) sky.commands.run(p, "expert", id.toString());
            else if (c.action() == MenuClick.Action.LEFT) sky.commands.run(p, "role", id.toString());
        })));
        list(p, sky.text(p, "menus.people"), entries);
    }

    private void homes(Player p) {
        var data = sky.commands.require(p, "home");
        var states = new HashMap<String, CompletableFuture<String>>();
        var options = new com.aether.gameplay.teleport.SafeTeleportService.Options(0, 0, false);
        data.homes.forEach((name, home) -> {
            var pos = home.location(sky);
            states.put(name, sky.teleports.find(pos, options, loc -> loc.getBlockY() == pos.getBlockY())
                    .handle((safe, error) -> error != null ? "unchecked" : safe == null ? "unsafe" : "safe"));
        });
        CompletableFuture.allOf(states.values().toArray(CompletableFuture[]::new)).thenRun(() ->
                sky.plugin.scheduler().runOnEntity(p, () -> {
                    if (sky.repo.cached(data.id) != data || !data.members.containsKey(p.getUniqueId())) return;
                    var entries = new ArrayList<Entry>();
                    data.homes.forEach((name, h) -> {
                        String label = name.equals("main") ? sky.text(p, "main-home") : name;
                        if (name.equals(data.meta.getOrDefault("primary", "main"))) label = sky.text(p, "primary-label", label);
                        String title = sky.text(p, "home-status", label, sky.text(p, states.get(name).getNow("unchecked")));
                        entries.add(Entry.extension(icon(Material.ENDER_PEARL, title, sky.text(p, "menus.home", h.world())),
                                click -> sky.commands.run(p, click.action() == MenuClick.Action.RIGHT ? "homeedit" : "go", name)));
                    });
                    entries.add(Entry.extension(icon(Material.COMPASS, sky.text(p, "menus.add"), sky.text(p, "menus.create")), click -> open(p, "addhome")));
                    list(p, sky.text(p, "menus.homes"), entries);
                }, null));
    }

    void snapshots(Player p) {
        var island = sky.commands.island(p);
        sky.snapshots.list(island.id()).thenAccept(names -> sky.plugin.scheduler().runOnEntity(p, () -> {
            List<Entry> entries = new ArrayList<>();
            boolean owner = island.owner().equals(p.getUniqueId());
            boolean restore = owner && p.hasPermission("aethersky.rollback");
            if (owner && p.hasPermission("aethersky.snapshot")) {
                entries.add(Entry.extension(icon(Material.CLOCK, sky.text(p, "menus.capture"), sky.text(p, "menus.all")), c -> sky.commands.run(p, "snapshot", "")));
            }
            for (String name : names) {
                String time = java.time.Instant.ofEpochMilli(Long.parseLong(name)).toString();
                var icon = icon(Material.RECOVERY_COMPASS, time, sky.text(p, restore ? "menus.restore" : "menus.readonly"));
                entries.add(Entry.extension(icon, c -> {
                    if (restore) sky.commands.run(p, "rollback", name);
                }));
            }
            list(p, sky.text(p, "menus.snapshots"), entries);
        }, null)).exceptionally(ex -> sky.commands.failure(p, ex));
    }

    static ItemStack icon(Material type, String name, String line) {
        return ItemFactory.of(type).name(Component.text(name, NamedTextColor.AQUA)).lore(Component.text(line, NamedTextColor.GOLD)).build();
    }
}
