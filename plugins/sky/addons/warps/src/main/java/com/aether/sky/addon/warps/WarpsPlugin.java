package com.aether.sky.addon.warps;

import com.aether.core.config.ConfigHandle;
import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.skin.SkinService;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.gameplay.command.AetherBrigadier;
import com.aether.gameplay.common.SignBinding;
import com.aether.gameplay.player.PlayerVisibilityService;
import com.aether.sky.api.ActionHintRegistry;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import com.mojang.brigadier.arguments.StringArgumentType;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.util.NumberConversions;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/** Connects the visual warp plaza, player-friendly forms and verified signs to island travel. */
public final class WarpsPlugin extends AetherPlugin {
    static final String MANAGE = "sky_warps:manage";

    private SkyService sky;
    private ConfigHandle<WarpConfig> configHandle;
    private WarpPlaza plaza;
    WarpIcons icons;
    private volatile @Nullable WarpStore store;
    private volatile @Nullable WarpTravel travel;

    @Override protected List<Object> components() { return List.of((ComponentLifecycle) this::install); }

    private void install(ComponentContext ctx) {
        sky = get(SkyService.class);
        sky.worldPermission(MANAGE, "manage");
        configHandle = sky.registerConfig(this, ctx, "sky-warps", "config.yml", WarpConfig.CODEC, builder ->
                builder.validateReload((old, next) -> {
                    if (!old.shortcut().equals(next.shortcut())) throw new IllegalArgumentException("Warp shortcuts require restart");
                }).afterCommit(this::refreshRanking));
        icons = new WarpIcons(get(ItemRegistry.class), get(SkinService.class));
        plaza = new WarpPlaza(this, sky);
        var editors = new WarpEditors(this, sky);
        var commands = new WarpCommands(this, sky, plaza, editors);
        var scope = ctx.scope();
        get(SessionRegistry.class).addListener(plaza, scope);
        registerListener(new LifecycleListener());
        var signs = new WarpSigns(this, sky, plaza, () -> store, get(SignBinding.class), new NamespacedKey(this, "warp"));
        registerListener(signs);
        scope.own(sky.registerWarpSign(block -> signs.resolve(block) != null));
        scope.own(get(SharedDatabaseRegistry.class).onPublishAsync("aether-sky", db -> attachDatabase(ctx, db)));
        scope.own(sky.commands().player("warp", commands::command, commands::suggest));
        scope.own(sky.commands().admin("warps", commands::admin, sender -> WarpCommands.ADMIN));
        scope.own(sky.hints().register(ActionHintRegistry.SET_WARP, this::setHint));
        scope.own(sky.views().extension(this, "sky_warps:plaza", Material.ENDER_PEARL, "addons.warp", "warp"));
        sky.views().register(this, scope, "plaza", "waypoint", "travel");
        scope.own(sky.views().submission("save_warp", editors::save));
        scope.own(sky.views().submission("enter_warp", (p, args) -> requireTravel().submit(p, args)));
        scope.own(sky.registerMapPoiSource("sky_warps", this::mapPois));
        registerPwarp(commands);
    }

    private java.util.concurrent.CompletableFuture<Void> attachDatabase(ComponentContext ctx, SharedDatabaseRegistry.Handle db) {
        return io(BackgroundIoExecutor.IoDomain.DATABASE).run(() -> {
            var scope = ctx.scope();
            WarpStore created = scope.own(WarpStore.create(this, sky, db));
            store = created;
            scope.own(sky.registerPlaceholders(WarpRanking.placeholders(sky, created, plaza::ownerName)));
            scope.own(sky.onReady(() -> {
                created.restoreAdvertisements();
                refreshRanking(configHandle.get());
            }));
            scope.own(scheduler().runAsyncRepeating(60_000, 60_000, () -> refreshRanking(configHandle.get())));
            var payouts = new WarpPayouts(sky, db, getSLF4JLogger());
            travel = new WarpTravel(this, sky, created, payouts, configHandle::get, scope);
            scope.own(scheduler().runAsyncRepeating(5000, 60000, payouts::retry));
            scope.own(db.registerTable("sky_warps", List.of(), session -> {
                created.load(session);
                plaza.loadOwners(db, session);
                payouts.checkInterrupted(session);
            }));
            scope.own(db.registerTable("sky_warp_favorites", List.of("sky_warps"), created::loadFavorites));
            scope.own(sky.onReset("sky_warps", created::reset));
        });
    }

    private ActionHintRegistry.Hint setHint(Player p, Island island) {
        var store = requireStore();
        boolean allowed = island.sameIsland(sky.member(p.getUniqueId()))
                && island.sameIsland(sky.at(p.getWorld().getUID(), NumberConversions.floor(p.getX()), NumberConversions.floor(p.getZ())))
                && sky.allowed(island.id(), p.getWorld(), p.getUniqueId(), MANAGE)
                && store.count(island.id()) < sky.cap(island, "warps", 2);
        return new ActionHintRegistry.Hint(config().fees().create(), 0, allowed);
    }

    private void refreshRanking(WarpConfig config) {
        WarpStore current = store;
        if (current == null) return;
        var sessions = get(SessionRegistry.class);
        var visibility = get(PlayerVisibilityService.class);
        current.refresh(config.directory(), id -> sessions.onlinePlayer(id) != null && visibility.isPubliclyVisibleAsync(id));
    }

    private final class LifecycleListener implements Listener {
        @EventHandler
        public void onChanged(SkyEvents.Changed event) {
            WarpStore s = store;
            if (s != null) s.onChanged(event);
            plaza.changed(event);
        }
    }

    WarpStore requireStore() {
        WarpStore s = store;
        if (s == null) throw new SkyProblem("loading");
        return s;
    }

    WarpTravel requireTravel() {
        WarpTravel t = travel;
        if (t == null) throw new SkyProblem("loading");
        return t;
    }

    WarpConfig config() { return configHandle.get(); }

    int open(Player player, String args) {
        sky.commands().run(player, "warp", args);
        return 1;
    }

    <T> void after(Player player, CompletableFuture<T> data, Consumer<T> show) {
        get(ViewNavHub.class).openAfter(player, scheduler(), data, show).whenComplete((v, error) -> {
            if (error != null) sky.commands().done(player, CompletableFuture.failedFuture(error));
        });
    }

    Component state(boolean enabled) {
        return sky.message(enabled ? "addons.warp-yes" : "addons.warp-no");
    }

    void audit(Warp warp, @Nullable UUID actor, String action) {
        try {
            sky.audit().recordCustom(warp.island(), actor, null, Key.key("sky_warps", action),
                    warp.id() + " " + warp.listing().label());
        } catch (RuntimeException ex) {
            getSLF4JLogger().error("Could not audit committed {} on {}", action, warp.id(), ex);
        }
        try {
            plaza.remember(warp.island());
        } catch (RuntimeException ex) {
            getSLF4JLogger().warn("Cannot refresh warp owner on {}", warp.island(), ex);
        }
    }

    private List<SkyService.MapPoi> mapPois() {
        WarpStore s = store;
        if (s == null) return List.of();
        String defaultName = sky.text(null, "addons.category");
        long now = System.currentTimeMillis();
        List<SkyService.MapPoi> out = new ArrayList<>();
        for (Warp w : s.entries.values()) {
            if (!s.publiclyOpen(w, now)) continue;
            var sp = w.spot();
            out.add(new SkyService.MapPoi(w.id().toString(), sp.world(), sp.x(), sp.y(), sp.z(),
                    w.listing().label(), w.listing().category(defaultName)));
        }
        return out;
    }

    private void registerPwarp(WarpCommands commands) {
        var shortcut = config().shortcut();
        if (!shortcut.enabled()) return;
        var root = Commands.literal(shortcut.primary())
                .requires(AetherBrigadier.requirePlayerWithPermission("aethersky.use"))
                .executes(c -> open((Player) c.getSource().getSender(), ""))
                .then(Commands.argument("target", StringArgumentType.greedyString())
                        .suggests((ctx, builder) -> AetherBrigadier.suggestStrings(() ->
                                commands.suggest((Player) ctx.getSource().getSender(), builder.getRemaining()))
                                .getSuggestions(ctx, builder))
                        .executes(c -> open((Player) c.getSource().getSender(), StringArgumentType.getString(c, "target"))));
        AetherBrigadier.register(this, registrar -> registrar.register(root.build(), sky.text(null, "addons.warp"), shortcut.aliases()));
    }

    Warp owned(Island island, String key) {
        WarpStore s = requireStore();
        Warp w = s.findId(key);
        if (w == null) {
            var lookup = WarpNames.key(key);
            for (Warp candidate : s.ofIsland(island.id())) {
                if (WarpNames.key(candidate.listing().label()).equals(lookup)) {
                    w = candidate;
                    break;
                }
            }
        }
        if (w == null) throw new SkyProblem("addons.ineligible");
        if (!w.island().equals(island.id())) throw new SkyProblem("errors.denied", MANAGE);
        return w;
    }
}
