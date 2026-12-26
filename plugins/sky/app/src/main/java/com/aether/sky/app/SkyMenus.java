package com.aether.sky.app;

import com.aether.core.kernel.ResourceScope;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.item.ItemFactory;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.text.PlaceholderService;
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
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandBankService;
import com.aether.sky.api.IslandGrowthService;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyViews;
import com.aether.sky.app.i18n.LocalizedViews;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

final class SkyMenus implements SkyViews {
    static final Key HUB = Key.key("aethersky:hub");
    private static final Key GROWTH = Key.key("sky_growth:growth");
    private static final Set<String> NO_PROFILE_VIEWS = Set.of(
            "confirm", "create-role", "role-edit", "template-name", "filter", "addhome", "gallery", "invite", "permission-editor");
    private static final Set<String> STATS_VIEWS = Set.of("hub");

    private record OwnerEntry(LocalizedViews.OwnerBundle bundle, Registration reloadReg) {}

    private final SkyRuntime sky;
    private final SkyListMenus listsHelper;
    private volatile LocalizedViews lists;
    private volatile LocalizedViews editor;
    private final Map<String, OwnerEntry> owners = new ConcurrentHashMap<>();
    private final ViewCatalog catalog = new ViewCatalog("aethersky");
    private final MenuExtensionRegistry extensions;
    private final MenuRefreshBus refresh;
    private final ViewNavHub nav;
    private final PlaceholderService placeholders;
    private final ItemRegistry items;

    SkyMenus(SkyRuntime sky) {
        this.sky = sky;
        listsHelper = new SkyListMenus(sky, this);
        extensions = sky.plugin.get(MenuExtensionRegistry.class);
        refresh = sky.plugin.get(MenuRefreshBus.class);
        nav = sky.plugin.get(ViewNavHub.class);
        placeholders = sky.plugin.get(PlaceholderService.class);
        items = sky.plugin.get(ItemRegistry.class);
    }

    static Key islandTopic(UUID id) {
        return Key.key("aethersky", "island_" + id);
    }

    void install(ResourceScope scope) {
        for (String name : List.of("hub", "list", "gallery", "invite", "team", "settings", "economy", "danger", "perms",
                "advanced", "confirm", "profile", "rename", "coop", "homeedit", "create-role", "role-edit",
                "template-name", "permission-editor", "filter", "addhome")) {
            scope.own(register(sky.plugin, name));
        }
        registerSubmissions(scope);
        scope.onClose(catalog::clear);
    }

    private void registerSubmissions(ResourceScope scope) {
        scope.own(submission("submit_profile", (p, a) -> sky.commands.run(p, "profile",
                a.getOrDefault("name", "") + "|" + a.getOrDefault("description", "")
                        + "|" + a.getOrDefault("welcome", ""))));
        scope.own(submission("submit_coop", (p, a) -> sky.commands.run(p, "coop",
                a.getOrDefault("target", "") + " " + a.getOrDefault("minutes", "30") + "m "
                        + a.getOrDefault("logout", "true") + " " + a.getOrDefault("role", "coop"))));
        scope.own(submission("submit_homeedit", (p, a) -> {
            String op = a.getOrDefault("op", "primary");
            String home = a.getOrDefault("home", "main");
            if ("rename".equals(op)) sky.commands.run(p, "renamehome", home + " " + a.getOrDefault("name", ""));
            else if ("delete".equals(op)) sky.commands.run(p, "delhome", home);
            else sky.commands.run(p, "mainhome", home);
        }));
        scope.own(submission("submit_create_role", (p, a) -> sky.commands.run(p, "newrole",
                a.getOrDefault("role", "") + " " + a.getOrDefault("priority", "50"))));
        scope.own(submission("submit_roleedit", (p, a) -> {
            String op = a.getOrDefault("op", "");
            String role = a.getOrDefault("role", "");
            if ("rename".equals(op)) sky.commands.run(p, "renamerole", role + " " + a.getOrDefault("name", ""));
            else if ("priority".equals(op)) sky.commands.run(p, "roleprio", role + " " + a.getOrDefault("priority", ""));
            else if ("delete".equals(op)) sky.commands.run(p, "delrole", role);
        }));
        scope.own(submission("submit_addhome", (p, a) -> sky.commands.run(p, "addhome", a.getOrDefault("name", ""))));
        scope.own(submission("submit_template_name", (p, a) -> sky.commands.run(p, "template",
                "save " + a.getOrDefault("role", "") + " " + a.getOrDefault("name", ""))));
        scope.own(submission("submit_rename", (p, a) -> sky.commands.run(p, "rename", a.getOrDefault("name", ""))));
        scope.own(submission("submit_filter", (p, a) -> sky.commands.run(p,
                "coopselect".equals(a.get("branch")) ? "coopselect" : "search", a.getOrDefault("name", ""))));
    }

    @Override
    public Registration register(Plugin owner, String name) {
        String key = owner.getName();
        OwnerEntry entry = owners.computeIfAbsent(key, ignored -> {
            var bundle = LocalizedViews.bundle(owner, () -> sky.config.defaultLocale());
            return new OwnerEntry(bundle, sky.plugin.container().registerReloadable(bundle));
        });
        var layouts = entry.bundle.load(name);
        if ("list".equals(name)) lists = layouts;
        if ("permission-editor".equals(name)) editor = layouts;
        Registration catReg = catalog.register(name, layouts.defaultTemplate(), req ->
                render(req.viewer(), name, layouts.select(sky.language(req.viewer().getUniqueId())), req.args()));
        return () -> {
            catReg.close();
            owners.computeIfPresent(key, (k, existing) -> {
                if (existing != entry) return existing;
                existing.bundle.unload(name);
                if (existing.bundle.isEmpty()) {
                    existing.reloadReg.close();
                    return null;
                }
                return existing;
            });
        };
    }

    Registration beginAsyncTransition(UUID playerId) {
        return nav.beginAsyncTransition(playerId);
    }

    @Override
    public Registration extension(Plugin owner, String id, Material type, String title, String branch,
                                  int priority, Predicate<Player> visible) {
        return extensions.register(new MenuExtensionRegistry.ExtensionItem(Key.key(id), owner.getName(), HUB, priority,
                p -> owner.isEnabled() && visible.test(p),
                viewer -> icon(type, sky.text(viewer, title), sky.text(viewer, "command", "is " + branch)),
                click -> sky.commands.run(click.viewer(), branch, "")));
    }

    @Override
    public Registration submission(String id, BiConsumer<Player, Map<String, String>> handler) {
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
        populateStateArgs(p, name, args);
        var island = sky.member(p.getUniqueId());
        var d = island == null ? null : sky.repo.cached(island.id());
        if (inspectOnly(name, p)) return true;
        if (d != null && !NO_PROFILE_VIEWS.contains(name)) profile(p, name, args, d);
        if (template instanceof DialogTemplate dialog) return openDialog(p, dialog, args, d);
        var view = view((ContainerTemplate) template, args, d == null ? null : d.id);
        attachSources(view, p, name, template.sourceIds(), args, branch);
        return view.open(p) != null;
    }

    private boolean openDialog(Player p, DialogTemplate dialog, Map<String, String> args, @Nullable IslandData d) {
        var view = DialogView.of(dialog).args(args).catalog(catalog).items(items).placeholders(placeholders)
                .navHub(nav).scheduler(sky.plugin.scheduler());
        if (dialog.sourceIds().contains("sky:coop_roles")) {
            List<Entry> roles = listsHelper.coopRoles(p, d);
            view.source("sky:coop_roles", ViewDataSource.sync(ctx -> roles));
            String initial = listsHelper.initialCoopRole(roles);
            if (!initial.isEmpty()) view.var("initial.role", initial);
        }
        return view.open(p) != null;
    }

    private void attachSources(ContainerView view, Player p, String name, Set<String> sources,
                               Map<String, String> args, String branch) {
        if (sources.contains("sky:gallery")) view.source("sky:gallery", ViewDataSource.sync(ctx -> listsHelper.gallery(p)));
        if (sources.contains("sky:presets")) view.source("sky:presets", ViewDataSource.sync(ctx -> listsHelper.presets(p)));
        if (sources.contains("sky:online")) {
            String filter = args.getOrDefault("filter", "");
            String mode = "coopselect".equals(branch) ? "coop" : "invite";
            view.source("sky:online", ViewDataSource.syncSliced(
                    (ctx, offset, limit) -> listsHelper.candidatesPaged(p, filter, mode, offset, limit)));
        }
        if (sources.contains("@ext:sky_growth:growth")) view.source("@ext:sky_growth:growth", ViewDataSource.sync(ctx -> growth(p)));
        if ("hub".equals(name)) view.extensions(extensions, HUB, Set.of(GROWTH));
    }

    private void populateStateArgs(Player p, String name, Map<String, String> args) {
        int invites = sky.team.inbox(p.getUniqueId()).size();
        args.put("invite_count", String.valueOf(invites));
        var prefs = sky.storage().players().current(p).prefs();
        args.put("flight_state", sky.text(p, prefs.flight() ? "yes" : "no"));
        args.put("is_flight_on", String.valueOf(prefs.flight()));
        args.put("border_state", sky.text(p, "actions." + prefs.border()));
        args.put("is_border_on", String.valueOf(!"off".equals(prefs.border())));
        args.put("lang_state", sky.text(p, "actions." + prefs.language()));
        args.put("mode_state", sky.text(p, "actions." + prefs.mode()));
        if ("settings".equals(name) || "economy".equals(name)) {
            for (String id : List.of("bank", "warp", "decor", "biome")) {
                args.put("has_" + id, String.valueOf(sky.commands.commands().contains(id)));
            }
            args.put("has_chat", String.valueOf(sky.config.chat()));
        }
    }

    private boolean inspectOnly(String name, Player p) {
        if (!"perms".equals(name) && !"advanced".equals(name)) return false;
        var ctx = PermissionActions.requireStandingContext(sky, p, "permissions");
        if (ctx.data().owner.equals(p.getUniqueId())) return false;
        sky.commands.run(p, "expert", "");
        return true;
    }

    private ContainerView view(ContainerTemplate template, Map<String, String> args, @Nullable UUID islandId) {
        return ContainerView.of(template).catalog(catalog).args(args).items(items).placeholders(placeholders)
                .navHub(nav).scheduler(sky.plugin.scheduler()).refreshBus(refresh)
                .refreshOn(islandId == null ? HUB : islandTopic(islandId));
    }

    private void profile(Player p, String viewName, Map<String, String> args, IslandData d) {
        boolean owner = d.owner.equals(p.getUniqueId());
        args.put("name", d.name);
        args.put("description", d.meta.getOrDefault("description", ""));
        args.put("welcome", d.meta.getOrDefault("welcome", ""));
        args.put("owner", sky.team.playerName(d.owner));
        args.put("size", String.valueOf(d.area.sizeChunks()));
        args.put("count", String.valueOf(d.members.size()));
        populateWorldArgs(p, args, d, owner);
        String timeState = d.meta.getOrDefault("time", "auto");
        String weatherState = d.meta.getOrDefault("weather", "auto");
        args.put("time_state", sky.text(p, "actions." + timeState));
        args.put("is_time_locked", String.valueOf(!"auto".equals(timeState)));
        args.put("weather_state", sky.text(p, "actions." + weatherState));
        args.put("is_weather_locked", String.valueOf(!"auto".equals(weatherState)));
        String homeName = args.getOrDefault("home", "");
        boolean isMain = "main".equals(homeName);
        boolean isPrimary = homeName.equals(d.meta.getOrDefault("primary", "main"));
        args.put("is_home_main", String.valueOf(isMain));
        args.put("is_home_primary", String.valueOf(isPrimary));
        args.put("can_delete_home", String.valueOf(!isMain && !isPrimary));
        if (STATS_VIEWS.contains(viewName)) {
            var growth = AetherServiceHub.find(IslandGrowthService.class);
            var rank = growth == null ? null : growth.rank(d.id);
            args.put("growth", rank == null ? "" : sky.text(p, "menus.growth", rank.level(), rank.position()));
            var bank = AetherServiceHub.find(IslandBankService.class);
            args.put("bank", bank == null ? "" : sky.text(p, "menus.balance", sky.formatMoney(bank.balance(d.id))));
        }
    }

    void open(Player p, String name) { open(p, name, Map.of()); }

    private void populateWorldArgs(Player p, Map<String, String> args, IslandData d, boolean owner) {
        String currentWorld = sky.skyWorlds.canonicalKey(p.getWorld());
        if (currentWorld == null) currentWorld = sky.skyWorlds.primaryName();
        boolean worldLocked = d.lockedIn(currentWorld, sky.flags);
        IslandData.WorldAccess wa = d.world(currentWorld);
        String presetId = wa != null ? wa.preset : sky.flags.worldPolicy(currentWorld).seed().defaultPreset();
        args.put("world", currentWorld);
        args.put("world_label", sky.skyWorlds.label(p, currentWorld));
        args.put("access", worldLocked ? sky.text(p, "menus.private") : sky.text(p, "menus.public"));
        args.put("is_visitor_open", String.valueOf(!worldLocked));
        args.put("is_owner", String.valueOf(owner));
        args.put("preset_id", sky.presetLabel(p, currentWorld, presetId));
    }

    @Override
    public void open(Player p, String name, Map<String, String> args) {
        if ("inbox".equals(name)) listsHelper.inbox(p);
        else if ("visit".equals(name)) liveSlicedList(p, sky.text(p, "actions.visit"),
                (ctx, offset, limit) -> listsHelper.candidatesPaged(p, "", "visit", offset, limit), null);
        else if ("homes".equals(name)) listsHelper.homes(p);
        else if (!catalog.open(p, name, null, args)) throw new SkyProblem("errors.panel", name);
    }

    @Override
    public void list(Player p, String title, Supplier<List<Entry>> entries, @Nullable UUID islandId) {
        sky.plugin.scheduler().runOnEntity(p, () -> liveList(p, title, entries, islandId), null);
    }

    ContainerView editor(Player p, String title) {
        Island island = sky.member(p.getUniqueId());
        return view((ContainerTemplate) editor.select(sky.language(p.getUniqueId())),
                Map.of("title", title), island == null ? null : island.id());
    }

    void liveList(Player p, String title, Supplier<List<Entry>> entries, @Nullable UUID islandId) {
        var template = (ContainerTemplate) lists.select(sky.language(p.getUniqueId()));
        view(template, Map.of("title", title), islandId).source("sky:entries", ViewDataSource.sync(ctx -> entries.get())).open(p);
    }

    void liveSlicedList(Player p, String title, ViewDataSource.SyncLoader loader, @Nullable UUID islandId) {
        var template = (ContainerTemplate) lists.select(sky.language(p.getUniqueId()));
        view(template, Map.of("title", title), islandId).source("sky:entries", ViewDataSource.syncSliced(loader)).open(p);
    }

    void liveAsyncList(Player p, String title, ViewDataSource source, @Nullable UUID islandId) {
        var template = (ContainerTemplate) lists.select(sky.language(p.getUniqueId()));
        view(template, Map.of("title", title), islandId).source("sky:entries", source).open(p);
    }

    private List<Entry> growth(Player p) {
        var extension = extensions.findPinned(HUB, GROWTH, p);
        if (extension != null) return List.of(Entry.extension(extension.iconFactory().apply(p), extension.onClick()));
        var island = sky.member(p.getUniqueId());
        String size = island == null ? "" : sky.text(p, "menus.area", island.area().sizeChunks());
        return List.of(Entry.extension(icon(Material.MAP, sky.text(p, "menus.size"), size), click -> p.sendMessage(size)));
    }

    void pick(Player p, String branch, IslandData data) { listsHelper.pick(p, branch, data); }
    void roles(Player p, UUID target, IslandData data) { listsHelper.roles(p, target, data); }
    void people(Player p, String tab) { listsHelper.people(p, tab); }
    void snapshots(Player p) { listsHelper.snapshots(p); }

    static ItemStack icon(Material type, String name, String line) {
        return ItemFactory.of(type).name(Component.text(name, NamedTextColor.AQUA)).lore(Component.text(line, NamedTextColor.GOLD)).build();
    }
}
