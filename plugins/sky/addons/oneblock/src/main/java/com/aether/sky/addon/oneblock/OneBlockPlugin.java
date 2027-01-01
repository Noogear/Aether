package com.aether.sky.addon.oneblock;

import com.aether.sky.addon.oneblock.game.OneBlockMenus;
import com.aether.sky.addon.oneblock.pack.OneBlockPackLoader;
import com.aether.sky.addon.oneblock.runtime.OneBlockActionHost;
import com.aether.sky.addon.oneblock.runtime.OneBlockBlockCache;
import com.aether.sky.addon.oneblock.runtime.OneBlockCommands;
import com.aether.sky.addon.oneblock.runtime.OneBlockEncounters;
import com.aether.sky.addon.oneblock.runtime.OneBlockEngine;
import com.aether.sky.addon.oneblock.runtime.OneBlockPortals;
import com.aether.sky.addon.oneblock.stage.OneBlockConfigCodec;
import com.aether.sky.addon.oneblock.stage.OneBlockSpreader;
import com.aether.sky.addon.oneblock.storage.OneBlockContainerVault;
import com.aether.sky.addon.oneblock.storage.OneBlockLiveProgress;
import com.aether.sky.addon.oneblock.storage.OneBlockProgressStore;
import com.aether.sky.addon.oneblock.storage.OneBlockRun;
import com.aether.core.config.ConfigHandle;
import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.engine.item.BlockRegistry;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.particle.ParticleFx;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.text.CompiledNamespace;
import com.aether.engine.text.MessageBundle;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.virtualblock.VirtualBlockService;
import com.aether.engine.world.ChunkTemplate;
import com.aether.gameplay.player.PlayerVisibilityService;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.PhaseConfig;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.Settings;
import com.aether.sky.api.GameModeProfile;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.IslandProgression;
import com.aether.sky.api.SkyService;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Standalone per-player packet-masked OneBlock game mode profile for AetherSky, backed by
 * {@link VirtualBlockService} for same-thread mining settlement and dual-mode treasure barrels.
 */
public final class OneBlockPlugin extends AetherPlugin implements GameModeProfile, IslandProgression {

    private final OneBlockStarter starter = new OneBlockStarter();
    private SkyService sky;
    private MessageBundle messages;
    private ConfigHandle<Settings> settingsHandle;
    private OneBlockPackLoader packs;
    private KeyedCoalescer.Loads<OneBlockStarter.Slot, ChunkTemplate> templateLoads;
    private OneBlockEngine engine;
    private volatile @Nullable OneBlockProgressStore progressStore;

    @Override
    protected List<Object> components() {
        return List.of((ComponentLifecycle) this::install);
    }

    private void install(ComponentContext ctx) {
        sky = get(SkyService.class);
        messages = new MessageBundle("oneblock", getDataPath(), this::getResource, ctx.scope());
        sky.registerReloadable(ctx, messages);
        settingsHandle = sky.registerConfig(this, ctx, "oneblock-config", "config.yml",
                OneBlockConfigCodec.SETTINGS_CODEC, builder -> builder.validateReload((previous, next) -> {
                    if (!previous.grid().equals(next.grid()) || !previous.dimensions().equals(next.dimensions())) {
                        throw new IllegalArgumentException("Island grid and dimension changes require restart");
                    }
                }).afterCommit(ignored -> notifyEngineReload()));
        packs = new OneBlockPackLoader(getDataPath(), this::getResource, io(BackgroundIoExecutor.IoDomain.DISK),
                () -> settingsHandle.get().preset(), this::onPackChanged);
        sky.registerReloadable(ctx, packs);
        templateLoads = new KeyedCoalescer.Loads<>(io(BackgroundIoExecutor.IoDomain.DISK));
        sky.worldPermission(OneBlockEngine.PERM_MINE, "build");
        var scope = ctx.scope();
        scope.own(sky.bind(this));
        engine = assembleEngine();
        registerListener(new IslandLifecycleAdapter());
        scope.own(sky.onReady(engine::syncAllIslands));
        scope.onClose(engine::detachAll);

        scope.own(get(SharedDatabaseRegistry.class).onPublishAsync("aether-sky", handle -> attachDatabase(ctx, handle)));
        scope.own(scheduler().runAsyncRepeating(5_000L, 5_000L, () -> {
            OneBlockProgressStore store = progressStore;
            if (store != null) store.flushPendingNonBlocking();
        }));
        registerPlaceholders(ctx);
        registerCommands(ctx);
    }

    private OneBlockEngine assembleEngine() {
        BlockRegistry blocks = get(BlockRegistry.class);
        ItemRegistry items = get(ItemRegistry.class);
        ParticleFx particles = get(ParticleFx.class);
        var collaborators = new OneBlockEngine.Collaborators(
                new OneBlockBlockCache(blocks),
                new OneBlockContainerVault(items),
                new OneBlockSpreader(particles, blocks),
                new OneBlockActionHost(scheduler(), get(PlaceholderService.class), particles, items),
                get(com.aether.engine.ui.hud.HudArbitrator.class)
        );
        var sources = new OneBlockEngine.ConfigSources(settingsHandle::get, packs);
        return new OneBlockEngine(sky, get(VirtualBlockService.class), collaborators,
                messages, sources, () -> progressStore);
    }

    private void onPackChanged() {
        notifyEngineReload();
        for (var session : get(SessionRegistry.class).onlineSnapshot()) refreshLoadedPlayer(session);
    }

    private void notifyEngineReload() {
        if (engine != null) engine.onConfigReloaded();
    }

    private CompletableFuture<Void> attachDatabase(ComponentContext ctx, SharedDatabaseRegistry.Handle handle) {
        return io(BackgroundIoExecutor.IoDomain.DATABASE).run(() -> {
            OneBlockProgressStore store = ctx.scope().own(new OneBlockProgressStore(
                    handle.pool(),
                    handle::table, packs,
                    io(BackgroundIoExecutor.IoDomain.DATABASE),
                    get(SessionRegistry.class), this::refreshLoadedPlayer
            ));
            for (String table : List.of("sky_oneblock_player_state", "sky_oneblock_market", "sky_oneblock_prize")) {
                ctx.scope().own(handle.registerTable(table, List.of(), sql -> {}));
            }
            ctx.scope().own(handle.registerTable("sky_oneblock_shared", List.of("sky_islands"), sql -> {}));
            ctx.scope().own(handle.registerTable("sky_oneblock_island_state", List.of("sky_islands"), store.ledger::loadGates));
            ctx.scope().own(handle.registerTable("sky_oneblock_run_state", List.of("sky_islands", "sky_oneblock_player_state"),
                    sql -> {}));
            progressStore = store;
            ctx.scope().own(sky.onReset("sky_oneblock", island -> new SkyService.ResetChange(
                    sql -> store.resetIslandInTransaction(sql, island.id()),
                    () -> handleIslandResetPublished(island),
                    false
            )));
        });
    }

    private void refreshLoadedPlayer(AetherSession session) {
        Player player = session.onlinePlayer();
        if (player == null) return;
        scheduler().runOnEntity(player, () -> {
            if (!player.isOnline() || progressStore == null) return;
            var loc = player.getLocation();
            Island island = sky.at(loc.getWorld().getUID(), loc.getBlockX(), loc.getBlockZ());
            if (island == null || !sky.members(island.id()).contains(session.playerId())) return;
            progressStore.acquire(island.id(), session.playerId());
            engine.refresh(player, island);
        }, null);
    }

    private void handleIslandResetPublished(Island island) {
        OneBlockProgressStore store = progressStore;
        if (store != null) store.evictIslandFromSessions(island.id());
        engine.attachIsland(island);
        refreshOnlineViewersOnIsland(island);
    }

    private void refreshOnlineViewersOnIsland(Island island) {
        for (var session : get(SessionRegistry.class).onlineSnapshot()) {
            Player online = session.onlinePlayer();
            if (online == null) continue;
            Island current = sky.currentIsland(online.getUniqueId());
            if (current != null && current.id().equals(island.id())) {
                scheduler().runOnEntity(online, () -> {
                    if (online.isOnline()) {
                        engine.refresh(online, island);
                    }
                }, null);
            }
        }
    }

    private void registerPlaceholders(ComponentContext ctx) {
        ctx.scope().own(sky.registerPlaceholders(CompiledNamespace.builder("oneblock")
                .exact("mined", player -> player == null ? "0" : String.valueOf(currentMined(player.getUniqueId())))
                .exact("stage", player -> player == null ? "0" : String.valueOf(currentStage(player.getUniqueId())))
                .exact("phase", player -> player == null ? "" : currentPhase(player.getUniqueId()).id())
                .build()));
    }

    private void registerCommands(ComponentContext ctx) {
        OneBlockEncounters encounters = new OneBlockEncounters(this, sky, messages, () -> progressStore);
        registerListener(encounters.listener());
        registerListener(new OneBlockPortals(this, sky, messages, () -> progressStore).listener());
        sky.views().register(this, ctx.scope(), OneBlockMenus.VIEW);
        var commands = new OneBlockCommands(this, sky, messages, engine, encounters, () -> progressStore);
        ctx.scope().own(sky.commands().player("ob", commands::execute, commands::suggestions));
        ctx.scope().own(sky.commands().player("oneblock", commands::execute, commands::suggestions));
        ctx.scope().own(sky.commands().admin("oneblock", this::adminCommand,
                get(PlayerVisibilityService.class)::visibleNames));
    }

    private void adminCommand(CommandSender sender, String args) {
        if (!(sender instanceof Player admin)) {
            sender.sendMessage(sky.message("player-only"));
            return;
        }
        Island island = resolveContextIsland(admin);
        OneBlockProgressStore store = progressStore;
        if (island == null || store == null) {
            messages.send(admin, "oneblock.no-island");
            return;
        }
        String[] parts = args.isBlank() ? new String[0] : args.strip().split(" +");
        if (parts.length < 2) {
            messages.send(admin, "oneblock.admin-usage");
            return;
        }
        String action = parts[0].toLowerCase(Locale.ROOT);
        long value = parseAdminTargetValue(action, parts);
        if (value < 0L) {
            messages.send(admin, "oneblock.admin-usage");
            return;
        }
        String targetName = parts[1];
        sky.findPlayerByName(targetName).thenCompose(uid -> {
            if (uid == null) return CompletableFuture.completedFuture(sky.message("errors.player", targetName));
            if (store.rules(uid).tracks.enabled) return CompletableFuture.completedFuture(messages.render("oneblock.admin-usage"));
            return store.setProgressAdmin(island.id(), uid, value).thenApply(ignored -> {
                refreshPlayerIfOnline(uid, island);
                return messages.render("oneblock.admin-updated", targetName, value);
            });
        }).exceptionally(error -> {
            getSLF4JLogger().warn("Failed to run oneblock admin command for {}", targetName, error);
            return sky.message("errors.failed");
        }).thenAccept(scheduler().replyTo(sender));
    }

    private static long parseAdminTargetValue(String action, String[] parts) {
        if ("reset".equals(action)) return 0L;
        if ("set".equals(action) && parts.length >= 3) {
            try {
                long parsed = Long.parseLong(parts[2]);
                return parsed >= 0L ? parsed : -1L;
            } catch (NumberFormatException ignored) {
                return -1L;
            }
        }
        return -1L;
    }

    private void refreshPlayerIfOnline(UUID playerId, Island island) {
        Player target = get(SessionRegistry.class).onlinePlayer(playerId);
        if (target == null) return;
        scheduler().runOnEntity(target, () -> {
            if (target.isOnline()) engine.refresh(target, island);
        }, null);
    }

    private @Nullable Island resolveContextIsland(UUID playerId) {
        Island current = sky.currentIsland(playerId);
        return current != null ? current : sky.member(playerId);
    }

    private @Nullable Island resolveContextIsland(Player player) {
        return resolveContextIsland(player.getUniqueId());
    }

    private @Nullable OneBlockLiveProgress current(UUID playerId) {
        Island island = resolveContextIsland(playerId);
        OneBlockProgressStore store = progressStore;
        if (island == null || store == null) return null;
        OneBlockRun run = store.find(island.id(), playerId);
        if (run == null) return null;
        var session = get(SessionRegistry.class).find(playerId);
        return session == null ? null : engine.forWorld(run, session.clientWorldId());
    }

    @Override public IslandProgression.State progress(UUID player, UUID island, UUID world) {
        var store = progressStore;
        if (store == null || !sky.ready()) return new NotReady("Progress storage is loading");
        if (!sky.members(island).contains(player)) return NotApplicable.INSTANCE;
        var run = store.find(island, player);
        if (run == null) return new NotReady("Player run is loading");
        var live = engine.forWorld(run, world);
        return live == null ? NotApplicable.INSTANCE : new Resolved(live.stage());
    }

    private long currentMined(UUID playerId) {
        var live = current(playerId);
        return live == null ? 0 : live.minedCount();
    }

    private int currentStage(UUID playerId) {
        var live = current(playerId);
        return live == null ? 0 : live.stage();
    }

    private PhaseConfig currentPhase(UUID playerId) {
        var live = current(playerId);
        return live == null ? packs.get().phases.phases().getFirst() : engine.phase(live);
    }

    @Override public int clearTemplateCache() { return starter.clearCache(); }
    @Override public String id() { return "oneblock"; }
    @Override public Grid grid() { return settingsHandle.get().grid(); }
    @Override public List<Dimension> dimensions() { return settingsHandle.get().dimensions(); }
    @Override public List<Blueprint> blueprints() { return List.of(settingsHandle.get().blueprint()); }

    @Override
    public CompletableFuture<ChunkTemplate> template(String id, World.Environment dimension) {
        if (!"oneblock".equals(id)) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Unknown blueprint: " + id));
        }
        return starter.load(getDataPath(), dimension, templateLoads);
    }

    @Override
    public CompletableFuture<ChunkTemplate> customIslandTemplate(World.Environment dimension) {
        return template("oneblock", dimension);
    }

    private final class IslandLifecycleAdapter implements Listener {
        @EventHandler
        public void onIslandChanged(SkyEvents.Changed event) {
            switch (event.kind()) {
                case CREATE, RESET, RESTORE -> engine.attachIsland(event.island());
                case DELETE -> engine.detachIsland(event.island().id());
                case PURGE -> {
                    engine.detachIsland(event.island().id());
                    OneBlockProgressStore store = progressStore;
                    if (store != null) store.evictIslandFromSessions(event.island().id());
                }
                default -> {}
            }
        }
    }
}
