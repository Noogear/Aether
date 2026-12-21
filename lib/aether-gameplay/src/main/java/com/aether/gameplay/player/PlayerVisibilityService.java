package com.aether.gameplay.player;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import net.kyori.adventure.key.Key;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityPotionEffectEvent;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Folia-safe, lock-free player visibility, vanish, and spectator snapshot service installed on
 * {@code AetherServiceHub}. Updated exclusively on entity/event threads and read via lock-free
 * lookups from async engine shards (e.g. {@code SceneHandle#setVisibilityFilter}) with reverse-indexed
 * O(k) quit cleanup and zero global online-player scans.
 */
@ThreadSafe
public final class PlayerVisibilityService implements Listener, AutoCloseable {

    private static final String VANISHED_METADATA_KEY = "vanished";
    private static final Key INVISIBILITY_EFFECT_KEY = Key.key("minecraft", "invisibility");
    private static final int FLAG_VANISHED = 1 << 0;
    private static final int FLAG_SPECTATOR = 1 << 1;
    private static final int FLAG_INVISIBLE = 1 << 2;

    @FunctionalInterface
    private interface ChangeListener { void onChanged(UUID playerId); }

    private static final class VisibilityState {
        volatile @Nullable Player player;
        final AtomicInteger flags = new AtomicInteger();
        volatile @Nullable Set<UUID> hiddenTargets;
        volatile @Nullable Set<UUID> hiddenByViewers;

        boolean has(int bit) { return (flags.get() & bit) != 0; }
        synchronized Set<UUID> ensureHiddenTargets() { return hiddenTargets != null ? hiddenTargets : (hiddenTargets = ConcurrentHashMap.newKeySet()); }
        synchronized Set<UUID> ensureHiddenByViewers() { return hiddenByViewers != null ? hiddenByViewers : (hiddenByViewers = ConcurrentHashMap.newKeySet()); }
    }

    private final ConcurrentHashMap<UUID, VisibilityState> states = new ConcurrentHashMap<>();
    private final Set<UUID> vanishedPlayers = ConcurrentHashMap.newKeySet();
    private final Object listenerLock = new Object();
    private volatile ChangeListener[] changeListeners = new ChangeListener[0];
    private final AtomicBoolean closed = new AtomicBoolean(false);

    /** Lock-free O(1) async check whether {@code playerId} is currently marked vanished. */
    @HotPath
    public boolean isVanishedAsync(UUID playerId) {
        VisibilityState s = states.get(Objects.requireNonNull(playerId, "playerId"));
        return s != null && s.has(FLAG_VANISHED);
    }

    /** Lock-free O(1) async check whether {@code playerId} is currently in {@link GameMode#SPECTATOR}. */
    @HotPath
    public boolean isSpectatorAsync(UUID playerId) {
        VisibilityState s = states.get(Objects.requireNonNull(playerId, "playerId"));
        return s != null && s.has(FLAG_SPECTATOR);
    }

    /** Lock-free O(1) async check whether {@code playerId} currently has the {@code INVISIBILITY} potion effect. */
    @HotPath
    public boolean isInvisibleAsync(UUID playerId) {
        VisibilityState s = states.get(Objects.requireNonNull(playerId, "playerId"));
        return s != null && s.has(FLAG_INVISIBLE);
    }

    /** Lock-free O(1) async check whether {@code playerId} is neither spectator nor vanished. */
    @HotPath
    public boolean isPubliclyVisibleAsync(UUID playerId) {
        VisibilityState s = states.get(Objects.requireNonNull(playerId, "playerId"));
        return s == null || (s.flags.get() & (FLAG_SPECTATOR | FLAG_VANISHED)) == 0;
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
        return viewerFilterForOwner(ownerId, hideAllWhenVanished, hideWhenSpectator, false);
    }

    /**
     * Returns a thread-safe, lock-free {@link Predicate} ready for {@code SceneHandle#setVisibilityFilter}.
     * Respects spectator hiding, optional global vanish hiding, optional potion invisibility hiding,
     * and per-viewer {@code canSee} visibility rules.
     */
    public Predicate<Player> viewerFilterForOwner(
            UUID ownerId, boolean hideAllWhenVanished, boolean hideWhenSpectator, boolean hideWhenInvisible
    ) {
        Objects.requireNonNull(ownerId, "ownerId");
        int blockMask = (hideWhenSpectator ? FLAG_SPECTATOR : 0)
                | (hideAllWhenVanished ? FLAG_VANISHED : 0)
                | (hideWhenInvisible ? FLAG_INVISIBLE : 0);
        return viewer -> {
            if (blockMask != 0) {
                VisibilityState st = states.get(ownerId);
                if (st != null && (st.flags.get() & blockMask) != 0) return false;
            }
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

    /** Synchronizes a player's vanished metadata, spectator mode, and potion invisibility on their entity thread. */
    public void syncFromEntityThread(Player player) {
        Objects.requireNonNull(player, "player");
        if (closed.get()) return;
        UUID id = player.getUniqueId();
        VisibilityState state = stateOf(id);
        state.player = player;
        int next = packFlags(readVanishedMetadata(player), player.getGameMode() == GameMode.SPECTATOR, player.isInvisible());
        if (state.flags.getAndSet(next) != next) {
            syncVanishedSet(id, next);
            fireChanged(id);
        }
    }

    public void setVanished(UUID playerId, boolean vanished) { toggleFlag(playerId, FLAG_VANISHED, vanished); }
    public void setSpectator(UUID playerId, boolean spectator) { toggleFlag(playerId, FLAG_SPECTATOR, spectator); }
    public void setInvisible(UUID playerId, boolean invisible) { toggleFlag(playerId, FLAG_INVISIBLE, invisible); }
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
        Player joiner = event.getPlayer(); syncFromEntityThread(joiner);
        if (!vanishedPlayers.isEmpty()) syncViewerAgainstVanished(joiner);
    }
    @EventHandler(priority = EventPriority.MONITOR)
    public void onHideEntity(PlayerHideEntityEvent event) {
        if (event.getEntity() instanceof Player t) {
            recordHidden(event.getPlayer().getUniqueId(), t.getUniqueId());
            syncVanishedMetadata(t);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onShowEntity(PlayerShowEntityEvent event) {
        if (event.getEntity() instanceof Player t) {
            recordShown(event.getPlayer().getUniqueId(), t.getUniqueId());
            syncVanishedMetadata(t);
        }
    }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onGameModeChange(PlayerGameModeChangeEvent event) { setSpectator(event.getPlayer().getUniqueId(), event.getNewGameMode() == GameMode.SPECTATOR); }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPotionEffect(EntityPotionEffectEvent event) {
        if (event.getEntity() instanceof Player p && INVISIBILITY_EFFECT_KEY.equals(event.getModifiedType().key())) setInvisible(p.getUniqueId(), event.getNewEffect() != null);
    }
    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) { forgetPlayer(event.getPlayer().getUniqueId()); }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        HandlerList.unregisterAll(this);
        synchronized (listenerLock) { changeListeners = new ChangeListener[0]; }
        vanishedPlayers.clear(); states.clear();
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

    private void toggleFlag(UUID playerId, int bit, boolean enabled) {
        Objects.requireNonNull(playerId, "playerId");
        if (!closed.get()) toggleFlag(playerId, stateOf(playerId), bit, enabled);
    }

    private void toggleFlag(UUID playerId, VisibilityState state, int bit, boolean enabled) {
        int prev, next;
        do {
            prev = state.flags.get();
            next = enabled ? (prev | bit) : (prev & ~bit);
            if (prev == next) return;
        } while (!state.flags.compareAndSet(prev, next));
        if (bit == FLAG_VANISHED) syncVanishedSet(playerId, next);
        fireChanged(playerId);
    }

    private void syncVanishedSet(UUID playerId, int flags) {
        if ((flags & FLAG_VANISHED) != 0) vanishedPlayers.add(playerId); else vanishedPlayers.remove(playerId);
    }
    private static int packFlags(boolean vanished, boolean spectator, boolean invisible) {
        return (vanished ? FLAG_VANISHED : 0) | (spectator ? FLAG_SPECTATOR : 0) | (invisible ? FLAG_INVISIBLE : 0);
    }
    private void syncVanishedMetadata(Player target) {
        UUID id = target.getUniqueId();
        VisibilityState state = stateOf(id);
        state.player = target;
        toggleFlag(id, state, FLAG_VANISHED, readVanishedMetadata(target));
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
