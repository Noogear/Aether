package com.aether.gameplay.player;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerHideEntityEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerShowEntityEvent;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Folia-safe, lock-free player visibility, vanish, and spectator snapshot service installed on
 * {@code AetherServiceHub}. Updated exclusively on entity/event threads and read with O(1) zero-lock
 * lookups from async engine shards (e.g. {@code SceneHandle#setVisibilityFilter}) with reverse-indexed
 * O(k) quit cleanup and zero global online-player scans.
 */
@ThreadSafe
public final class PlayerVisibilityService implements Listener, AutoCloseable {

    private static final String VANISHED_METADATA_KEY = "vanished";

    @FunctionalInterface
    private interface ChangeListener { void onChanged(UUID playerId); }

    private static final class VisibilityState {
        volatile @Nullable Player player;
        volatile boolean vanished;
        volatile boolean spectator;
        volatile @Nullable Set<UUID> hiddenTargets;
        volatile @Nullable Set<UUID> hiddenByViewers;

        synchronized Set<UUID> ensureHiddenTargets() {
            if (hiddenTargets == null) hiddenTargets = ConcurrentHashMap.newKeySet();
            return hiddenTargets;
        }

        synchronized Set<UUID> ensureHiddenByViewers() {
            if (hiddenByViewers == null) hiddenByViewers = ConcurrentHashMap.newKeySet();
            return hiddenByViewers;
        }
    }

    private final ConcurrentHashMap<UUID, VisibilityState> states = new ConcurrentHashMap<>();
    private final Set<UUID> vanishedPlayers = ConcurrentHashMap.newKeySet();
    private final Object listenerLock = new Object();
    private volatile ChangeListener[] changeListeners = new ChangeListener[0];
    private final AtomicBoolean closed = new AtomicBoolean(false);

    /** Lock-free O(1) async check whether {@code playerId} is currently marked vanished. */
    @HotPath
    public boolean isVanishedAsync(UUID playerId) {
        VisibilityState state = states.get(Objects.requireNonNull(playerId, "playerId"));
        return state != null && state.vanished;
    }

    /** Lock-free O(1) async check whether {@code playerId} is currently in {@link GameMode#SPECTATOR}. */
    @HotPath
    public boolean isSpectatorAsync(UUID playerId) {
        VisibilityState state = states.get(Objects.requireNonNull(playerId, "playerId"));
        return state != null && state.spectator;
    }

    /** Lock-free O(1) async check whether {@code playerId} is neither spectator nor vanished. */
    @HotPath
    public boolean isPubliclyVisibleAsync(UUID playerId) {
        VisibilityState state = states.get(Objects.requireNonNull(playerId, "playerId"));
        return state == null || (!state.spectator && !state.vanished);
    }

    /** Lock-free O(1) async check whether {@code viewerId} can currently see {@code targetId}. */
    @HotPath
    public boolean canSeeAsync(UUID viewerId, UUID targetId) {
        Objects.requireNonNull(viewerId, "viewerId");
        Objects.requireNonNull(targetId, "targetId");
        if (viewerId.equals(targetId)) return true;
        VisibilityState viewerState = states.get(viewerId);
        Set<UUID> hidden = viewerState != null ? viewerState.hiddenTargets : null;
        return hidden == null || !hidden.contains(targetId);
    }

    /** Synchronous command/UI visibility check with safe region-thread {@link Player#canSee(Player)} fallback. */
    public boolean canSee(@Nullable CommandSender viewer, @Nullable Player target) {
        if (target == null) return false;
        if (!(viewer instanceof Player vp)) return true;
        UUID vid = vp.getUniqueId(), tid = target.getUniqueId();
        if (vid.equals(tid)) return true;
        if (!canSeeAsync(vid, tid)) return false;
        return !(Bukkit.getServer() != null && Bukkit.isOwnedByCurrentRegion(vp)) || vp.canSee(target);
    }

    /**
     * Returns a thread-safe, lock-free {@link Predicate} ready for {@code SceneHandle#setVisibilityFilter}.
     * Respects spectator hiding, optional global vanish hiding, and per-viewer {@code canSee} permissions.
     */
    public Predicate<Player> viewerFilterForOwner(
            UUID ownerId, boolean hideAllWhenVanished, boolean hideWhenSpectator
    ) {
        Objects.requireNonNull(ownerId, "ownerId");
        return viewer -> {
            if (hideWhenSpectator && isSpectatorAsync(ownerId)) return false;
            if (hideAllWhenVanished && isVanishedAsync(ownerId)) return false;
            return canSeeAsync(viewer.getUniqueId(), ownerId);
        };
    }

    /** Subscribes to per-player visibility/vanish/spectator changes (fires outside locks). */
    public ResourceScope.Registration onVisibilityChanged(Consumer<UUID> callback) {
        Objects.requireNonNull(callback, "callback");
        ChangeListener entry = callback::accept;
        synchronized (listenerLock) {
            ChangeListener[] prev = this.changeListeners;
            ChangeListener[] next = new ChangeListener[prev.length + 1];
            System.arraycopy(prev, 0, next, 0, prev.length);
            next[prev.length] = entry;
            this.changeListeners = next;
        }
        return () -> removeChangeListener(entry);
    }

    /** Seeds already-online players during host startup/reload on the server thread. */
    public void attachOnlinePlayers(Iterable<? extends Player> players) {
        Objects.requireNonNull(players, "players");
        for (Player player : players) syncFromEntityThread(player);
        if (vanishedPlayers.isEmpty()) return;
        for (Player viewer : players) syncViewerAgainstVanished(viewer);
    }

    /** Synchronizes a player's vanished metadata and spectator mode from their owning entity thread. */
    public void syncFromEntityThread(Player player) {
        Objects.requireNonNull(player, "player");
        if (closed.get()) return;
        UUID id = player.getUniqueId();
        VisibilityState state = stateOf(id);
        state.player = player;
        if (updateFlags(id, state, readVanishedMetadata(player), player.getGameMode() == GameMode.SPECTATOR)) {
            fireChanged(id);
        }
    }

    public void setVanished(UUID playerId, boolean vanished) {
        Objects.requireNonNull(playerId, "playerId");
        if (closed.get()) return;
        VisibilityState state = stateOf(playerId);
        if (updateFlags(playerId, state, vanished, state.spectator)) fireChanged(playerId);
    }
    public void setSpectator(UUID playerId, boolean spectator) {
        Objects.requireNonNull(playerId, "playerId");
        if (closed.get()) return;
        VisibilityState state = stateOf(playerId);
        if (updateFlags(playerId, state, state.vanished, spectator)) fireChanged(playerId);
    }
    public void recordHidden(UUID viewerId, UUID targetId) {
        Objects.requireNonNull(viewerId, "viewerId"); Objects.requireNonNull(targetId, "targetId");
        if (closed.get() || viewerId.equals(targetId)) return;
        if (stateOf(viewerId).ensureHiddenTargets().add(targetId)) {
            stateOf(targetId).ensureHiddenByViewers().add(viewerId);
            fireChanged(targetId);
        }
    }
    public void recordShown(UUID viewerId, UUID targetId) {
        Objects.requireNonNull(viewerId, "viewerId"); Objects.requireNonNull(targetId, "targetId");
        VisibilityState viewerState = states.get(viewerId);
        Set<UUID> hidden = viewerState != null ? viewerState.hiddenTargets : null;
        if (hidden != null && hidden.remove(targetId)) {
            VisibilityState targetState = states.get(targetId);
            Set<UUID> reverse = targetState != null ? targetState.hiddenByViewers : null;
            if (reverse != null) reverse.remove(viewerId);
            fireChanged(targetId);
        }
    }
    /** O(k) reverse-indexed cleanup removing all visibility relations touching {@code playerId}. */
    public void forgetPlayer(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        vanishedPlayers.remove(playerId);
        VisibilityState removed = states.remove(playerId);
        if (removed == null) return;
        clearPeerReferences(removed.hiddenTargets, playerId, true);
        clearPeerReferences(removed.hiddenByViewers, playerId, false);
    }
    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player joiner = event.getPlayer();
        syncFromEntityThread(joiner);
        if (!vanishedPlayers.isEmpty()) syncViewerAgainstVanished(joiner);
    }
    @EventHandler(priority = EventPriority.MONITOR)
    public void onHideEntity(PlayerHideEntityEvent event) {
        if (event.getEntity() instanceof Player target) { recordHidden(event.getPlayer().getUniqueId(), target.getUniqueId()); syncVanishedMetadata(target); }
    }
    @EventHandler(priority = EventPriority.MONITOR)
    public void onShowEntity(PlayerShowEntityEvent event) {
        if (event.getEntity() instanceof Player target) { recordShown(event.getPlayer().getUniqueId(), target.getUniqueId()); syncVanishedMetadata(target); }
    }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onGameModeChange(PlayerGameModeChangeEvent event) { setSpectator(event.getPlayer().getUniqueId(), event.getNewGameMode() == GameMode.SPECTATOR); }
    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) { forgetPlayer(event.getPlayer().getUniqueId()); }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        HandlerList.unregisterAll(this);
        synchronized (listenerLock) { changeListeners = new ChangeListener[0]; }
        vanishedPlayers.clear();
        states.clear();
    }

    private VisibilityState stateOf(UUID playerId) { return states.computeIfAbsent(playerId, ignored -> new VisibilityState()); }

    private void clearPeerReferences(@Nullable Set<UUID> peers, UUID selfId, boolean removingViewer) {
        if (peers == null) return;
        for (UUID peerId : peers) {
            VisibilityState peer = states.get(peerId);
            if (peer == null) continue;
            Set<UUID> back = removingViewer ? peer.hiddenByViewers : peer.hiddenTargets;
            if (back != null) back.remove(selfId);
        }
        peers.clear();
    }

    private boolean updateFlags(UUID playerId, VisibilityState state, boolean nextVanished, boolean nextSpectator) {
        boolean changed = state.vanished != nextVanished || state.spectator != nextSpectator;
        state.vanished = nextVanished;
        state.spectator = nextSpectator;
        if (nextVanished) vanishedPlayers.add(playerId);
        else vanishedPlayers.remove(playerId);
        return changed;
    }

    private void syncVanishedMetadata(Player target) {
        UUID id = target.getUniqueId();
        VisibilityState state = stateOf(id);
        state.player = target;
        if (updateFlags(id, state, readVanishedMetadata(target), state.spectator)) fireChanged(id);
    }

    private void syncViewerAgainstVanished(Player viewer) {
        UUID viewerId = viewer.getUniqueId();
        for (UUID vanishedId : vanishedPlayers) {
            if (viewerId.equals(vanishedId)) continue;
            VisibilityState targetState = states.get(vanishedId);
            Player target = targetState != null ? targetState.player : null;
            if (target != null && target.isOnline() && !viewer.canSee(target)) recordHidden(viewerId, vanishedId);
        }
    }

    private void fireChanged(UUID playerId) {
        ChangeListener[] snapshot = this.changeListeners;
        for (int i = 0; i < snapshot.length; i++) snapshot[i].onChanged(playerId);
    }

    private void removeChangeListener(ChangeListener target) {
        synchronized (listenerLock) {
            ChangeListener[] prev = this.changeListeners;
            List<ChangeListener> next = new ArrayList<>(prev.length);
            for (ChangeListener l : prev) if (l != target) next.add(l);
            this.changeListeners = next.toArray(ChangeListener[]::new);
        }
    }

    @SuppressWarnings("deprecation") // SuperVanish/PremiumVanish/EssentialsX/CMI standard Bukkit metadata interop
    private static boolean readVanishedMetadata(Player player) {
        if (!player.hasMetadata(VANISHED_METADATA_KEY)) return false;
        var values = player.getMetadata(VANISHED_METADATA_KEY);
        for (int i = 0, n = values.size(); i < n; i++) if (values.get(i).asBoolean()) return true;
        return false;
    }
}
