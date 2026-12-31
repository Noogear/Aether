package com.aether.sky.app.ui;

import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.item.ItemFactory;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.text.MessageBundle;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.text.SafeMiniMessage;
import com.aether.engine.text.TextParams;
import com.aether.engine.ui.menu.MenuExtensionRegistry;
import com.aether.engine.ui.menu.MenuRefreshBus;
import com.aether.engine.ui.view.ViewTemplates;
import com.aether.engine.ui.view.container.ContainerTemplate;
import com.aether.engine.ui.view.container.ContainerView;
import com.aether.engine.ui.view.core.ViewCatalog;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.engine.ui.view.core.ViewTemplate;
import com.aether.engine.ui.view.dialog.DialogTemplate;
import com.aether.engine.ui.view.dialog.DialogView;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandBankService;
import com.aether.sky.api.IslandGrowthService;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyViews;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.runtime.SkyRuntime;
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
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

final class IslandMenus implements SkyViews {
    static final Key HUB = Key.key("aethersky:hub");
    private static final Key GROWTH = Key.key("sky_growth:growth");
    private enum Builtin {
        HUB(true, true), LIST, GALLERY(false, false), INVITE(false, false), TEAM, SETTINGS, ECONOMY, DANGER,
        PERMS(true, true), ADVANCED(true, true), CONFIRM(false, false), CONFIRM_DANGER(false, false),
        ADD_BAN, PROFILE, RENAME, COOP, HOMEEDIT, CREATE_TEMPLATE(false, false), TEMPLATE_EDIT(false, true),
        PERMISSION_EDITOR(false, false), FILTER(false, false), ADDHOME(false, false);

        final String id = name().toLowerCase(java.util.Locale.ROOT).replace('_', '-');
        final boolean profile;
        final boolean named;

        Builtin() { this(true, false); }
        Builtin(boolean profile, boolean named) {
            this.profile = profile;
            this.named = named;
        }
        static final Map<String, Builtin> INDEX = java.util.Arrays.stream(values())
                .collect(java.util.stream.Collectors.toUnmodifiableMap(v -> v.id, v -> v));
    }

    private final SkyUi ui;
    private final SkyRuntime sky;
    private final IslandListMenus listsHelper;
    private final ViewCatalog catalog = new ViewCatalog("aethersky");
    private final MenuExtensionRegistry extensions;
    private final MenuRefreshBus refresh;
    final ViewNavHub nav;
    private final PlaceholderService placeholders;
    private final ItemRegistry items;

    IslandMenus(SkyUi ui) {
        this.ui = ui;
        sky = ui.runtime;
        listsHelper = new IslandListMenus(ui, this);
        extensions = sky.plugin.get(MenuExtensionRegistry.class);
        refresh = sky.plugin.get(MenuRefreshBus.class);
        nav = sky.plugin.get(ViewNavHub.class);
        placeholders = sky.plugin.get(PlaceholderService.class);
        items = sky.plugin.get(ItemRegistry.class);
    }

    @Override public void refresh(UUID islandId) {
        refresh.publish(islandTopic(islandId));
    }

    private static Key islandTopic(UUID id) {
        return Key.key("aethersky", "island_" + id);
    }

    void install(ResourceScope scope) {
        register(sky.plugin, scope, java.util.Arrays.stream(Builtin.values()).map(v -> v.id).toArray(String[]::new));
        ui.commands.confirmations.install(scope);
        scope.own(bindSubmission("sky_confirm", ui.commands.confirmations::submit));
        registerSubmissions(scope);
        scope.onClose(catalog::clear);
    }

    private void registerSubmissions(ResourceScope scope) {
        scope.own(submission("submit_ban", (p, a) -> ui.commands.run(p, "ban", a.getOrDefault("name", ""))));
        scope.own(submission("submit_profile", (p, a) -> ui.commands.run(p, () -> ui.settings.profile(p,
                a.getOrDefault("name", ""), a.getOrDefault("description", ""), a.getOrDefault("welcome", "")))));
        scope.own(submission("submit_coop", (p, a) -> ui.commands.run(p, "coop",
                a.getOrDefault("target", "") + " " + a.getOrDefault("minutes", "30") + "m "
                        + a.getOrDefault("logout", "true") + " " + a.getOrDefault("template", "coop"))));
        scope.own(submission("submit_homeedit", (p, a) -> {
            String op = a.getOrDefault("op", "primary");
            String home = a.getOrDefault("home", "main");
            if ("rename".equals(op)) ui.commands.run(p, "renamehome", home + " " + a.getOrDefault("name", ""));
            else if ("delete".equals(op)) ui.commands.run(p, "delhome", home);
            else ui.commands.run(p, "mainhome", home);
        }));
        scope.own(submission("submit_create_template", (p, a) -> ui.commands.run(p, "newtemplate",
                a.getOrDefault("template", "") + " " + a.getOrDefault("priority", "50"))));
        scope.own(submission("submit_templateedit", (p, a) -> {
            String op = a.getOrDefault("op", "");
            String template = a.getOrDefault("template", "");
            if ("rename".equals(op)) ui.commands.run(p, "renametemplate", template + " " + a.getOrDefault("name", ""));
            else if ("priority".equals(op)) ui.commands.run(p, "templateprio", template + " " + a.getOrDefault("priority", ""));
            else if ("delete".equals(op)) ui.commands.run(p, "deltemplate", template);
        }));
        scope.own(submission("submit_addhome", (p, a) -> ui.commands.run(p, "addhome", a.getOrDefault("name", ""))));
        scope.own(submission("submit_rename", (p, a) -> ui.commands.run(p, "rename", a.getOrDefault("name", ""))));
    }

    @Override
    public void register(Plugin owner, ResourceScope scope, String... names) {
        var views = ViewTemplates.registerLocalized(catalog, owner, scope, this::render, names);
        scope.own(sky.plugin.container().registerReloadable(views));
    }

    @Override
    public Registration extension(Plugin owner, String menu, String id, Material type, String title, String branch,
                                  int priority, Predicate<Player> visible) {
        return extensions.register(new MenuExtensionRegistry.ExtensionItem(Key.key(id), owner.getName(), Key.key("aethersky", menu), priority,
                p -> owner.isEnabled() && visible.test(p),
                viewer -> icon(type, sky.text(viewer, title), ui.commands.command(branch, "")),
                click -> ui.commands.run(click.viewer(), branch, "")));
    }

    @Override
    public Registration submission(String id, BiConsumer<Player, Map<String, String>> handler) {
        return bindSubmission(id, (p, args) -> {
            if (!p.hasPermission("aethersky.use")) throw new SkyProblem("errors.command");
            handler.accept(p, args);
        });
    }

    private Registration bindSubmission(String id, BiConsumer<Player, Map<String, String>> handler) {
        return catalog.register(id, null, request -> {
            try {
                if (!sky.ready()) throw new SkyProblem("loading");
                handler.accept(request.viewer(), request.args());
            } catch (RuntimeException ex) {
                sky.feedback.failure(request.viewer(), ex);
            }
            return true;
        });
    }

    private boolean render(ViewCatalog.OpenRequest request) {
        Player p = request.viewer();
        String name = request.shortId();
        ViewTemplate template = request.template();
        Map<String, String> args = new HashMap<>(request.args());
        String branch = prepareArgs(p, name, args);
        var island = sky.member(p.getUniqueId());
        var d = island == null ? null : sky.repository().cached(island.id());
        var spec = Builtin.INDEX.get(name);
        if (d != null && (spec == null || spec.profile)) profile(p, name, args, d);
        if (island != null && spec != null && spec.named) {
            request = request.withParams(TextParams.ofComponents(Map.of("profile.name", island.displayName())));
        }
        if (template instanceof DialogTemplate dialog) return openDialog(request, dialog, args, d);
        var view = bind(ContainerView.from(request), args, d == null ? null : d.id());
        attachSources(view, p, name, template.sourceIds(), args, branch, island);
        return view.open(p) != null;
    }

    private String prepareArgs(Player p, String name, Map<String, String> args) {
        String branch = "coop".equals(args.get("branch")) ? "coop" : "invite";
        if ("perms".equals(name) || "advanced".equals(name)) sky.access.require(p, "permissions");
        if ("invite".equals(name)) sky.access.require(p, branch);
        if ("invite".equals(name) || "filter".equals(name)) args.put("branch", branch);
        args.put("root", sky.config().commands().player());
        populateStateArgs(p, name, args);
        return branch;
    }

    private boolean openDialog(ViewCatalog.OpenRequest request, DialogTemplate dialog, Map<String, String> args, @Nullable IslandData d) {
        Player p = request.viewer();
        var view = DialogView.from(request).args(args).items(items).placeholders(placeholders)
                .navHub(nav).scheduler(sky.plugin.scheduler());
        if (dialog.sourceIds().contains("sky:coop_templates")) {
            List<Entry> templates = listsHelper.coopTemplates(p, d);
            view.source("sky:coop_templates", ViewDataSource.sync(ctx -> templates));
            String initial = listsHelper.initialCoopTemplate(templates);
            if (!initial.isEmpty()) view.var("initial.template", initial);
        }
        return view.open(p) != null;
    }

    private void attachSources(ContainerView view, Player p, String name, Set<String> sources,
                               Map<String, String> args, String branch, @Nullable Island island) {
        if (sources.contains("sky:gallery")) view.source("sky:gallery", ViewDataSource.sync(ctx -> listsHelper.gallery(p)));
        if (sources.contains("sky:presets")) view.source("sky:presets", ViewDataSource.sync(ctx -> listsHelper.presets(p)));
        if (sources.contains("sky:online")) {
            String filter = args.getOrDefault("filter", "");
            view.source("sky:online", ViewDataSource.syncSliced(
                    (ctx, offset, limit) -> listsHelper.candidatesPaged(p, filter, branch, offset, limit)));
        }
        if (sources.contains("@ext:sky_growth:growth")) view.source("@ext:sky_growth:growth", ViewDataSource.sync(ctx -> growth(p)));
        if ("hub".equals(name)) {
            view.extensions(extensions, HUB, Set.of(GROWTH));
            view.source("sky:profile", ViewDataSource.async((ctx, offset, limit) -> profilePage(p, island, args.getOrDefault("description", ""))));
        } else view.extensions(extensions, Key.key("aethersky", name), Set.of());
    }

    private CompletableFuture<ViewDataSource.PageResult> profilePage(Player player, @Nullable Island island, String description) {
        if (island == null) return CompletableFuture.completedFuture(ViewDataSource.PageResult.EMPTY);
        UUID viewer = player.getUniqueId();
        var bank = AetherServiceHub.find(IslandBankService.class);
        var balance = bank == null ? CompletableFuture.completedFuture(Component.empty())
                : bank.balanceAsync(island.id()).thenApply(amount -> sky.message("menus.balance", sky.formatMoney(amount)));
        return balance.thenApply(line -> {
            if (!sky.presence.current(player) || !island.sameIsland(sky.member(viewer))) {
                return ViewDataSource.PageResult.EMPTY;
            }
            var entry = Entry.of(null, TextParams.ofComponents(Map.of(
                    "profile.description", SafeMiniMessage.deserialize(SafeMiniMessage.SafeProfile.SAFE_USER, description),
                    "profile.bank", line)));
            return new ViewDataSource.PageResult(List.of(entry), 1, 1);
        });
    }

    private void populateStateArgs(Player p, String name, Map<String, String> args) {
        int invites = sky.invitations.inbox(p.getUniqueId()).size();
        args.put("invite_count", String.valueOf(invites));
        var prefs = sky.storage().players().current(p).prefs();
        args.put("flight_state", sky.text(p, prefs.flight() ? "yes" : "no"));
        args.put("is_flight_on", String.valueOf(prefs.flight()));
        args.put("border_state", sky.text(p, "actions." + prefs.border()));
        args.put("is_border_on", String.valueOf(!"off".equals(prefs.border())));
        args.put("mode_state", sky.text(p, "actions." + prefs.mode()));
        if ("settings".equals(name) || "economy".equals(name)) {
            for (String id : List.of("bank", "warp", "decor", "biome")) {
                args.put("has_" + id, String.valueOf(ui.commands.commands().contains(id)));
            }
            args.put("has_chat", String.valueOf(sky.config().features().chat()));
        }
    }

    private ContainerView bind(ContainerView view, Map<String, String> args, @Nullable UUID islandId) {
        return view.args(args).items(items).placeholders(placeholders)
                .navHub(nav).scheduler(sky.plugin.scheduler()).refreshBus(refresh)
                .refreshOn(islandId == null ? HUB : islandTopic(islandId));
    }

    private void profile(Player p, String viewName, Map<String, String> args, IslandData d) {
        boolean owner = d.owner().equals(p.getUniqueId());
        if ("profile".equals(viewName) || "rename".equals(viewName)) args.put("name", d.name());
        args.put("description", d.description());
        args.put("welcome", d.meta().getOrDefault("welcome", ""));
        args.put("owner", sky.feedback.displayName(d.owner()));
        args.put("size", String.valueOf(d.area().sizeChunks()));
        args.put("count", String.valueOf(d.members().size()));
        populateWorldArgs(p, args, d, owner);
        String timeState = d.meta().getOrDefault("time", "auto");
        String weatherState = d.meta().getOrDefault("weather", "auto");
        args.put("time_state", sky.text(p, "actions." + timeState));
        args.put("is_time_locked", String.valueOf(!"auto".equals(timeState)));
        args.put("weather_state", sky.text(p, "actions." + weatherState));
        args.put("is_weather_locked", String.valueOf(!"auto".equals(weatherState)));
        String homeName = args.getOrDefault("home", "");
        boolean isMain = "main".equals(homeName);
        boolean isPrimary = homeName.equals(d.meta().getOrDefault("primary", "main"));
        args.put("is_home_main", String.valueOf(isMain));
        args.put("is_home_primary", String.valueOf(isPrimary));
        args.put("can_delete_home", String.valueOf(!isMain && !isPrimary));
        if ("hub".equals(viewName)) {
            var growth = AetherServiceHub.find(IslandGrowthService.class);
            var rank = growth == null ? null : growth.rank(d.id());
            args.put("growth", rank == null ? "" : sky.text(p, "menus.growth", rank.level(), rank.position()));
        }
    }

    void open(Player p, String name) { open(p, name, Map.of()); }

    private void populateWorldArgs(Player p, Map<String, String> args, IslandData d, boolean owner) {
        String currentWorld = sky.worldDirectory.canonicalKey(p.getWorld());
        if (currentWorld == null) currentWorld = sky.worldDirectory.primaryName();
        boolean worldLocked = sky.flags.lockedIn(d, currentWorld);
        IslandData.WorldAccess wa = d.world(currentWorld);
        String presetId = wa != null ? wa.preset() : sky.flags.worldPolicy(currentWorld).seed().defaultPreset();
        args.put("world", currentWorld);
        args.put("world_label", sky.labels.worldLabel(p, currentWorld));
        args.put("access", worldLocked ? sky.text(p, "menus.private") : sky.text(p, "menus.public"));
        args.put("is_visitor_open", String.valueOf(!worldLocked));
        args.put("is_owner", String.valueOf(owner));
        args.put("preset_id", sky.labels.presetLabel(p, currentWorld, presetId));
    }

    @Override
    public void open(Player p, String name, Map<String, String> args, TextParams params) {
        if ("inbox".equals(name)) listsHelper.inbox(p);
        else if ("visit".equals(name)) liveSlicedList(p, sky.text(p, "actions.visit"),
                (ctx, offset, limit) -> listsHelper.candidatesPaged(p, "", "visit", offset, limit), null);
        else if ("homes".equals(name)) listsHelper.homes(p);
        else if (!catalog.open(p, name, null, args, params, null)) throw new SkyProblem("errors.panel", name);
    }

    @Override
    public void list(Player p, String title, ViewDataSource source, @Nullable UUID islandId) {
        sky.plugin.scheduler().runOnEntity(p, () -> liveList(p, title, source, islandId), null);
    }

    ContainerView editor(Player p, String title) {
        Island island = sky.member(p.getUniqueId());
        return bind(ContainerView.of(catalog.templateAs("permission-editor", p, ContainerTemplate.class)).catalog(catalog),
                Map.of("title", title), island == null ? null : island.id());
    }

    void liveList(Player p, String title, Supplier<List<Entry>> entries, @Nullable UUID islandId) {
        liveList(p, title, ViewDataSource.sync(ctx -> entries.get()), islandId);
    }

    void liveSlicedList(Player p, String title, ViewDataSource.SyncLoader loader, @Nullable UUID islandId) {
        liveList(p, title, ViewDataSource.syncSliced(loader), islandId);
    }

    void liveList(Player p, String title, ViewDataSource source, @Nullable UUID islandId) {
        var template = catalog.templateAs("list", p, ContainerTemplate.class);
        bind(ContainerView.of(template).catalog(catalog), Map.of("title", title), islandId).source("sky:entries", source).open(p);
    }

    private List<Entry> growth(Player p) {
        var extension = extensions.findPinned(HUB, GROWTH, p);
        if (extension != null) return List.of(Entry.extension(extension.iconFactory().apply(p), extension.onClick()));
        var island = sky.member(p.getUniqueId());
        Component size = island == null ? Component.empty() : sky.message("menus.area", island.area().sizeChunks());
        return List.of(Entry.extension(icon(Material.MAP, sky.text(p, "menus.size"), MessageBundle.plain(p, size)), click -> p.sendMessage(size)));
    }

    void pick(Player p, TeamCommands.Action action, IslandData data) { listsHelper.pick(p, action, data); }
    void templates(Player p, UUID target, IslandData data) { listsHelper.templates(p, target, data); }
    void people(Player p, String tab) { listsHelper.people(p, tab); }
    void snapshots(Player p) { listsHelper.snapshots(p); }

    static ItemStack icon(Material type, String name, String line) {
        return ItemFactory.of(type).name(Component.text(name, NamedTextColor.AQUA)).lore(Component.text(line, NamedTextColor.GOLD)).build();
    }
}
