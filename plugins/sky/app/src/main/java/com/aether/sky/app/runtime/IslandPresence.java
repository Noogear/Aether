package com.aether.sky.app.runtime;

import com.aether.sky.api.IslandGrowthService;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionListener;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.spatial.PlayerPose;
import com.aether.engine.spatial.PlayerSpatialService;
import com.aether.engine.ui.hud.HudArbitrator;
import com.aether.engine.world.BorderService;
import com.aether.gameplay.permission.PermissionService;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.permission.IslandGridDirectory.Entry;
import com.aether.sky.app.repository.IslandRepository;
import com.aether.sky.app.world.WorldDirectory.WorldEntry;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.util.NumberConversions;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Tracks players entering and leaving islands. */
public final class IslandPresence {
    private final SkyRuntime sky;
    private final SessionRegistry sessions;
    private final PlayerSpatialService spatial;
    private final ShardedEventLoopGroup loops;
    private final BorderService borders;
    private final PermissionService permissions;
    private final HudArbitrator hud;
    private SessionKey<PlayerPresenceState> stateKey;
    private final Set<Consumer<UUID>> arrivals = ConcurrentHashMap.newKeySet();
    private final IslandRescue rescue;

    IslandPresence(SkyRuntime sky) {
        this.sky = sky;
        rescue = new IslandRescue(sky);
        this.sessions = sky.plugin.get(SessionRegistry.class);
        spatial = sky.plugin.get(PlayerSpatialService.class);
        loops = sky.plugin.get(ShardedEventLoopGroup.class);
        borders = sky.plugin.get(BorderService.class);
        permissions = sky.plugin.get(PermissionService.class);
        hud = sky.plugin.get(HudArbitrator.class);
    }

    void install(ResourceScope scope) {
        stateKey = sessions.keys().register("aethersky:presence", ignored -> new PlayerPresenceState(), this::detachState, false, scope);
        sessions.addListener(new SessionListener() {
            @Override
            public void onJoin(AetherSession session, Player player) {
                if (sky.ready()) join(session, player);
            }

            @Override
            public void onWorldSwitch(AetherSession session, Player player, @Nullable UUID previousWorldId, UUID newWorldId) {
                scheduleRefresh(session.playerId(), true);
            }

            @Override
            public void onQuit(AetherSession session) {
                if (sky.ready() && sessions.find(session.playerId()) == null) sky.repo.directory.track(session.playerId(), null);
            }
        }, scope);
        sky.plugin.registerListener(new IslandTravelListener(sky));
        scope.own(permissions.onUserChanged(this::refreshPlayer));
    }

    void watchWorlds(ResourceScope tasks) {
        if (sky.config.worlds().outside().restrict()) tasks.own(spatial.onPositionChanged(this::rememberPosition));
        tasks.own(spatial.onChunkChanged(this::onChunkChanged));
        for (var world : sky.worldDirectory.all()) {
            var dim = Objects.requireNonNull(sky.worldDirectory.find(world));
            tasks.own(spatial.onDescendBelow(dim.uid(), sky.config.teleport().rescue().threshold(dim.voidY()), id -> scheduleRefresh(id, true)));
        }
    }

    private void detachState(PlayerPresenceState st) {
        Player player = st.player;
        st.player = null;
        st.refresh.cancel();
        if (player == null) return;
        if (sky.plugin.scheduler().isOnEntityThread(player)) {
            st.leave(sky, borders, hud, player);
        } else {
            sky.plugin.scheduler().runOnEntity(player, () -> st.leave(sky, borders, hud, player), null);
        }
    }

    void attachOnline() {
        for (var session : sessions.onlineSnapshot()) {
            Player player = session.onlinePlayer();
            if (player != null) join(session, player);
        }
    }

    private void join(AetherSession session, Player player) {
        var players = sky.storage().players();
        sky.storage().retention().touch(session.playerId(), System.currentTimeMillis());
        players.store.attachAsync(session.playerId(), player.getName()).thenAccept(loaded ->
                sky.plugin.scheduler().deferOnEntity(player, () -> {
                    if (!sky.ready() || sessions.find(session.playerId()) != session || sky.storage().players() != players) return;
                    players.finishJoin(player);
                    arrived(player);
                }, null)).exceptionally(sky::log);
    }

    public boolean current(Player player) {
        return sessions.findOnline(player) != null;
    }

    public boolean bypass(Player player) {
        var session = sessions.findOnline(player);
        if (session == null || !permissions.hasPermission(player, "aethersky.bypass")) return false;
        if (!sky.config.worlds().outside().requireBypassToggle()) return true;
        var state = session.get(stateKey);
        return state != null && state.bypass;
    }

    public boolean toggle(Player player, boolean trace) {
        var session = sessions.findOnline(player);
        if (session == null) throw new SkyProblem("errors.online");
        var state = session.getOrCreate(stateKey);
        if (trace) return state.tracing = !state.tracing;
        if (!permissions.hasPermission(player, "aethersky.bypass")) throw new SkyProblem("errors.denied", "aethersky.bypass");
        if (!sky.config.worlds().outside().requireBypassToggle()) return true;
        state.bypass = !state.bypass;
        scheduleRefresh(session.playerId(), true);
        return state.bypass;
    }

    public boolean tracing(Player player) {
        var session = sessions.findOnline(player);
        var state = session == null ? null : session.get(stateKey);
        return state != null && state.tracing;
    }

    boolean restricted(com.aether.sky.app.world.WorldDirectory.WorldEntry dim, int x, int z) {
        return sky.config.worlds().outside().restrict() && !sky.config.worlds().spawn().contains(dim.key(), x, z);
    }

    private void arrived(Player player) {
        if (!sky.ready()) return;
        UUID id = player.getUniqueId();
        String pending = sky.storage().players().current(player).evict();
        Island current = sky.at(player.getLocation());
        if (!pending.isEmpty() && current != null && current.id().toString().equals(pending) && !current.sameIsland(sky.member(id))) {
            var players = sky.storage().players();
            String name = player.getName();
            evict(player, current.id(), false)
                    .thenCompose(v -> players.store.mutateAsync(id, name, old -> old.arrived(pending)))
                    .whenComplete((data, error) -> {
                        if (error != null) sky.log(error);
                    });
            return;
        }
        if (!pending.isEmpty()) sky.storage().players().store.mutateLoaded(id, old -> old.arrived(pending));
        update(player);
    }

    ResourceScope.Registration onIslandEnter(Consumer<UUID> listener) {
        arrivals.add(listener);
        return () -> arrivals.remove(listener);
    }

    private void rememberPosition(UUID id, UUID world, double x, double y, double z) {
        var repo = sky.repo;
        if (!sky.ready() || repo == null) return;
        var dim = sky.worldDirectory.find(world);
        if (dim == null) return;
        var session = sessions.find(id);
        var state = session == null ? null : session.get(stateKey);
        if (state == null) return;
        int bx = NumberConversions.floor(x), bz = NumberConversions.floor(z);
        var entry = repo.directory.atEntry(bx, bz);
        if (entry != null) {
            if (!entry.frozen() && entry.access().mayEnter(dim.index(), id)) state.sample(spatial, id, dim, entry.id(), x, y, z);
        } else if (sky.config.worlds().spawn().contains(dim.key(), bx, bz)) {
            state.sample(spatial, id, dim, null, x, y, z);
        } else if (state.leftSpawn(world)) {
            refreshAfterExit(session, repo);
        }
    }

    private void refreshAfterExit(AetherSession session, IslandRepository repo) {
        var id = session.playerId();
        loops.executeFor(id, () -> {
            if (sessions.find(id) == session && sky.repo == repo) scheduleRefresh(id, true);
        });
    }

    private void onChunkChanged(UUID id, UUID world, int chunkX, int chunkZ) {
        if (!sky.ready() || !sky.managed(world)) return;
        var directory = sky.repo.directory;
        var entry = directory.atChunk(chunkX, chunkZ);
        if (!Objects.equals(entry == null ? null : entry.id(), directory.position(id))) {
            scheduleRefresh(id, true);
        }
    }

    void refreshVisitor(UUID island, UUID player) {
        if (sky.ready() && island.equals(sky.repo.directory.position(player))) refreshPlayer(player);
    }

    public void refreshPlayer(UUID id) { scheduleRefresh(id, false); }

    void scheduleRefresh(UUID id, boolean nextTick) {
        if (!sky.ready() || sky.storage().players().store.getOnline(id) == null) return;
        var session = sessions.find(id);
        if (session == null) return;
        var player = session.onlinePlayer();
        if (player == null) return;
        var state = session.getOrCreate(stateKey);
        var scheduler = sky.plugin.scheduler();
        state.refresh.submit((dispatch, retired) -> {
            if (nextTick) scheduler.deferOnEntity(player, dispatch, retired);
            else scheduler.runOnEntity(player, dispatch, retired);
        }, () -> {
            if (sessions.find(id) == session) update(player);
        });
    }

    void refresh(UUID island) {
        if (sky.ready()) sky.repo.directory.onlinePlayersOnIsland(island).forEach(this::refreshPlayer);
    }

    void refreshArea(@Nullable Island before, Island island) {
        if (!sky.ready()) return;
        var pose = new PlayerPose();
        for (var session : sessions.onlineSnapshot()) {
            UUID id = session.playerId();
            if (island.id().equals(sky.repo.directory.position(id))) {
                scheduleRefresh(id, true);
                continue;
            }
            if (!spatial.readPose(id, pose) || pose.worldId() == null || !sky.managed(pose.worldId())) continue;
            int x = pose.chunkX(), z = pose.chunkZ();
            if (island.area().containsChunk(x, z) || before != null && before.area().containsChunk(x, z)) {
                scheduleRefresh(id, true);
            }
        }
    }

    void refreshAll() {
        for (var session : sessions.onlineSnapshot()) refreshPlayer(session.playerId());
    }

    public void update(Player player) {
        if (!sky.ready()) return;
        UUID id = player.getUniqueId();
        var world = sky.worldDirectory.find(player.getWorld());
        var repository = sky.repository();
        UUID old = repository.directory.position(id);
        if (world == null) {
            leave(player);
            return;
        }
        int x = NumberConversions.floor(player.getX()), z = NumberConversions.floor(player.getZ());
        // Glide must stop even while the rest of the island data is still loading.
        PlayerPresenceState.checkGliding(sky, player, x, z);
        var entry = repository.directory.atEntry(x, z);
        var policy = sky.config.teleport().rescue();
        boolean falling = policy.enabled() && player.getY() < policy.threshold(world.voidY());
        boolean outside = entry == null && restricted(world, x, z);
        if (needsRescue(player, falling, outside)) {
            rescue(player, entry == null ? old : entry.id(), falling && !outside);
            return;
        }
        if (entry == null) {
            leave(player);
            rememberSpawn(player, world, x, z);
            return;
        }
        if (entry.frozen()) {
            if (!entry.id().equals(old)) evict(player, entry.id(), false).exceptionally(sky::log);
            return;
        }
        IslandData data = entry.hot();
        if (data == null) loadPosition(player, repository, entry);
        else enter(player, data, old, world.key());
    }

    private void rememberSpawn(Player player, WorldEntry world, int x, int z) {
        var settings = sky.config.worlds();
        if (!settings.outside().restrict() || !settings.spawn().contains(world.key(), x, z)) return;
        var session = sessions.findOnline(player);
        if (session != null) {
            session.getOrCreate(stateKey).sample(spatial, session.playerId(), world, null, player.getX(), player.getY(), player.getZ());
        }
    }

    private boolean needsRescue(Player player, boolean falling, boolean outside) {
        return (falling || outside) && !bypass(player);
    }

    private void loadPosition(Player player, IslandRepository repository, Entry entry) {
        repository.load(entry).whenComplete((loaded, error) -> {
            if (error != null) sky.log(error);
            else if (sky.repo == repository && current(player)) refreshPlayer(player.getUniqueId());
        });
    }

    private void enter(Player player, IslandData data, @Nullable UUID old, String worldKey) {
        UUID id = player.getUniqueId();
        Island at = data.view();
        if (!sky.enter(data, worldKey, id) && !bypass(player)) {
            evict(player, at.id(), false).exceptionally(sky::log);
            return;
        }
        var session = sessions.findOnline(player);
        if (session == null) return;
        if (!sky.repo.directory.track(id, at.id())) return;
        session.getOrCreate(stateKey).apply(sky, borders, hud, player, data, worldKey);
        if (at.id().equals(old)) return;
        for (var listener : arrivals) {
            try {
                listener.accept(at.id());
            } catch (RuntimeException error) {
                sky.log(error);
            }
        }
        if (old != null) departure(player, old);
        if (sky.config.features().welcome()) {
            IslandNotices.enter(sky, hud, player, data);
        }
    }

    public boolean canFly(Player player, IslandData data, String worldKey) {
        if (!sky.flags.allowed(data, worldKey, player.getUniqueId(), "fly")) return false;
        boolean permitted = permissions.hasPermission(player, "aethersky.fly");
        return permitted && sky.cap(data.view(), IslandGrowthService.FLIGHT, 1) > 0;
    }

    private void leave(Player player) {
        UUID id = player.getUniqueId();
        UUID old = sky.repo.directory.position(id);
        sky.repo.directory.track(id, null);
        if (old != null) departure(player, old);
        AetherSession s = sessions.find(id);
        PlayerPresenceState st = s == null ? null : s.get(stateKey);
        if (st != null) st.leave(sky, borders, hud, player);
    }

    private void departure(Player player, UUID previous) {
        var island = sky.island(previous);
        if (island != null) IslandNotices.leave(sky, hud, player, island);
    }

    void rescue(Player player, @Nullable UUID previous, boolean falling) {
        var session = sessions.findOnline(player);
        rescue.run(player, previous, falling, session == null ? null : session.get(stateKey));
    }

    public CompletableFuture<Void> evict(Player player, UUID island, boolean visitorCommand) {
        return runEvict(player, !visitorCommand, () -> {
            if (visitorCommand && bypass(player)) throw new SkyProblem("errors.hierarchy");
            Island current = sky.at(player.getLocation());
            return current == null || !current.id().equals(island) ? CompletableFuture.completedFuture(true) : sky.spawn.teleport(player);
        });
    }

    private CompletableFuture<Void> runEvict(Player player, boolean ignoreOffline, Supplier<CompletableFuture<Boolean>> check) {
        UUID uid = player.getUniqueId();
        return sky.plugin.scheduler().supplyOnEntity(player, check).thenCompose(task -> task).thenAccept(done -> {
            if (!done) throw new SkyProblem("errors.evict");
        }).exceptionallyCompose(ex -> ignoreOffline && sessions.find(uid) == null
                ? CompletableFuture.completedFuture(null) : CompletableFuture.failedFuture(ex));
    }

    CompletableFuture<Void> evictInArea(Island.Area area) {
        var pose = new PlayerPose();
        var futures = new ArrayList<CompletableFuture<Void>>();
        for (AetherSession s : sessions.onlineSnapshot()) {
            Player player = s.onlinePlayer();
            if (player == null) continue;
            if (spatial.readPose(s.playerId(), pose) && pose.worldId() != null
                    && (!sky.managed(pose.worldId()) || !area.containsChunk(pose.chunkX(), pose.chunkZ()))) continue;
            futures.add(runEvict(player, true, () -> {
                Location pos = player.getLocation();
                return !sky.worldDirectory.managed(pos.getWorld()) || !area.contains(pos.getBlockX(), pos.getBlockZ())
                        ? CompletableFuture.completedFuture(true) : sky.spawn.teleport(player);
            }));
        }
        return CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new));
    }
}
