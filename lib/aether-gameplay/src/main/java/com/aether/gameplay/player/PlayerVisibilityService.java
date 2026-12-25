package com.aether.gameplay.player;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.AetherScheduler;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Folia-safe, lock-free player visibility, vanish, and spectator snapshot service installed on
 * {@code AetherServiceHub}. Updated exclusively on entity/event threads and read via lock-free
 * lookups from async engine shards (e.g. {@code SceneHandle#setVisibilityFilter}) with reverse-indexed
 * O(k) quit cleanup and zero global online-player scans.
 */
@ThreadSafe
public final class PlayerVisibilityService implements AutoCloseable {

    private static final String VANISHED_METADATA_KEY = "vanished";
    private static final int FLAG_VANISHED = 1 << 0;
    private static final int FLAG_SPECTATOR = 1 << 1;
    private static final int FLAG_INVISIBLE = 1 << 2;

    private static final class VisibilityState {
        volatile @Nullable Player player;
        final AtomicInteger flags = new AtomicInteger();
        final AtomicReference<@Nullable Set<UUID>> hiddenTargets = new AtomicReference<>();
        final AtomicReference<@Nullable Set<UUID>> hiddenByViewers = new AtomicReference<>();

        boolean has(int bit) { return (flags.get() & bit) != 0; }

        Set<UUID> ensureHiddenTargets() {
            Set<UUID> existing = hiddenTargets.get();
            if (existing != null) return existing;
            Set<UUID> created = ConcurrentHashMap.newKeySet();
            return hiddenTargets.compareAndSet(null, created) ? created : Objects.requireNonNull(hiddenTargets.get());
        }

        Set<UUID> ensureHiddenByViewers() {
            Set<UUID> existing = hiddenByViewers.get();
            if (existing != null) return existing;
            Set<UUID> created = ConcurrentHashMap.newKeySet();
            return hiddenByViewers.compareAndSet(null, created) ? created : Objects.requireNonNull(hiddenByViewers.get());
        }
    }

    private final @Nullable AetherScheduler scheduler;
    private final ConcurrentHashMap<UUID, VisibilityState> states = new ConcurrentHashMap<>();
    private final Set<UUID> vanishedPlayers = ConcurrentHashMap.newKeySet();
    private final AtomicInteger activeHiddenPairs = new AtomicInteger();
    private final ConcurrentHashMap<Object, Consumer<UUID>> changeListeners = new ConcurrentHashMap<>();
    private final PlayerVisibilityListener listener = new PlayerVisibilityListener(this);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public PlayerVisibilityService() {
        this(null);
    }

    public PlayerVisibilityService(@Nullable AetherScheduler scheduler) {
        this.scheduler = scheduler;
    }

    /** Registers Bukkit visibility/vanish/spectator event hooks; close handle to unregister. */
    public ResourceScope.Registration registerEvents(Plugin owner) {
        Objects.requireNonNull(owner, "owner");
        owner.getServer().getPluginManager().registerEvents(listener, owner);
        return () -> HandlerList.unregisterAll(listener);
    }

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
        if (activeHiddenPairs.get() == 0 || viewerId.equals(targetId)) return true;
        VisibilityState viewerState = states.get(viewerId);
        Set<UUID> hidden = viewerState != null ? viewerState.hiddenTargets.get() : null;
        return hidden == null || !hidden.contains(targetId);
    }

    /** Synchronous command/UI visibility check with safe region-thread {@link Player#canSee(Player)} fallback. */
    public boolean canSee(@Nullable CommandSender viewer, @Nullable Player target) {
        if (target == null) return false;
        if (!(viewer instanceof Player vp)) return true;
        UUID vid = vp.getUniqueId();
        UUID tid = target.getUniqueId();
        if (vid.equals(tid)) return true;
        if (!canSeeAsync(vid, tid)) return false;
        return !(Bukkit.getServer() != null && Bukkit.isOwnedByCurrentRegion(vp)) || vp.canSee(target);
    }

    /** Returns a thread-safe {@link Predicate} ready for {@code SceneHandle#setVisibilityFilter}. */
    public Predicate<Player> viewerFilterForOwner(
            UUID ownerId, boolean hideAllWhenVanished, boolean hideWhenSpectator
    ) {
        return viewerFilterForOwner(ownerId, hideAllWhenVanished, hideWhenSpectator, false);
    }

    /** Returns a thread-safe {@link Predicate} respecting vanish, spectator, potion invisibility, and per-viewer rules. */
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
        Object token = new Object();
        changeListeners.put(token, callback);
        return () -> changeListeners.remove(token);
    }

    /** Seeds already-online players during host startup/reload on the server thread. */
    public void attachOnlinePlayers(Iterable<? extends Player> players) {
        Objects.requireNonNull(players, "players");
        for (Player player : players) syncFromEntityThread(player);
        if (vanishedPlayers.isEmpty()) return;
        for (Player viewer : players) reconcileViewerAgainstVanished(viewer);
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
        Objects.requireNonNull(viewerId, "viewerId");
        Objects.requireNonNull(targetId, "targetId");
        if (closed.get() || viewerId.equals(targetId)) return;
        if (stateOf(viewerId).ensureHiddenTargets().add(targetId)) {
            activeHiddenPairs.incrementAndGet();
            stateOf(targetId).ensureHiddenByViewers().add(viewerId);
            fireChanged(targetId);
        }
    }

    public void recordShown(UUID viewerId, UUID targetId) {
        Objects.requireNonNull(viewerId, "viewerId");
        Objects.requireNonNull(targetId, "targetId");
        VisibilityState viewerState = states.get(viewerId);
        Set<UUID> hidden = viewerState != null ? viewerState.hiddenTargets.get() : null;
        if (hidden != null && hidden.remove(targetId)) {
            activeHiddenPairs.decrementAndGet();
            VisibilityState targetState = states.get(targetId);
            Set<UUID> reverse = targetState != null ? targetState.hiddenByViewers.get() : null;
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
        clearPeerReferences(removed.hiddenTargets.get(), playerId, true);
        clearPeerReferences(removed.hiddenByViewers.get(), playerId, false);
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        HandlerList.unregisterAll(listener);
        changeListeners.clear();
        vanishedPlayers.clear();
        activeHiddenPairs.set(0);
        states.clear();
    }

    void syncVanishedMetadataIfOwned(Player target) {
        if (closed.get()) return;
        if (Bukkit.getServer() != null && !Bukkit.isOwnedByCurrentRegion(target)) {
            if (scheduler != null) scheduler.runOnEntity(target, () -> syncVanishedMetadataNow(target), null);
            return;
        }
        syncVanishedMetadataNow(target);
    }

    private void syncVanishedMetadataNow(Player target) {
        if (closed.get()) return;
        UUID id = target.getUniqueId();
        VisibilityState state = stateOf(id);
        state.player = target;
        toggleFlag(id, state, FLAG_VANISHED, readVanishedMetadata(target));
    }

    void reconcileViewerAgainstVanished(Player viewer) {
        if (vanishedPlayers.isEmpty()) return;
        UUID viewerId = viewer.getUniqueId();
        for (UUID vanishedId : vanishedPlayers) {
            if (viewerId.equals(vanishedId)) continue;
            VisibilityState targetState = states.get(vanishedId);
            Player target = targetState != null ? targetState.player : null;
            if (target != null && target.isOnline() && !viewer.canSee(target)) {
                recordHidden(viewerId, vanishedId);
            }
        }
    }

    private VisibilityState stateOf(UUID playerId) { return states.computeIfAbsent(playerId, ignored -> new VisibilityState()); }

    private void clearPeerReferences(@Nullable Set<UUID> peers, UUID selfId, boolean removingViewer) {
        if (peers == null) return;
        for (UUID peerId : peers) {
            VisibilityState peer = states.get(peerId);
            if (peer == null) continue;
            Set<UUID> back = removingViewer ? peer.hiddenByViewers.get() : peer.hiddenTargets.get();
            if (back != null && back.remove(selfId)) activeHiddenPairs.decrementAndGet();
        }
        peers.clear();
    }

    private void toggleFlag(UUID playerId, int bit, boolean enabled) {
        Objects.requireNonNull(playerId, "playerId");
        if (!closed.get()) toggleFlag(playerId, stateOf(playerId), bit, enabled);
    }

    private void toggleFlag(UUID playerId, VisibilityState state, int bit, boolean enabled) {
        int prev;
        int next;
        do {
            prev = state.flags.get();
            next = enabled ? (prev | bit) : (prev & ~bit);
            if (prev == next) return;
        } while (!state.flags.compareAndSet(prev, next));
        if (bit == FLAG_VANISHED) syncVanishedSet(playerId, next);
        fireChanged(playerId);
    }

    private void syncVanishedSet(UUID playerId, int flags) {
        if ((flags & FLAG_VANISHED) != 0) vanishedPlayers.add(playerId);
        else vanishedPlayers.remove(playerId);
    }

    private static int packFlags(boolean vanished, boolean spectator, boolean invisible) {
        return (vanished ? FLAG_VANISHED : 0) | (spectator ? FLAG_SPECTATOR : 0) | (invisible ? FLAG_INVISIBLE : 0);
    }

    private void fireChanged(UUID playerId) {
        for (Consumer<UUID> changeListener : changeListeners.values()) {
            changeListener.accept(playerId);
        }
    }

    @SuppressWarnings("deprecation") // SuperVanish/PremiumVanish/EssentialsX/CMI standard Bukkit metadata interop
    private static boolean readVanishedMetadata(Player player) {
        if (!player.hasMetadata(VANISHED_METADATA_KEY)) return false;
        var values = player.getMetadata(VANISHED_METADATA_KEY);
        for (int i = 0, n = values.size(); i < n; i++) {
            if (values.get(i).asBoolean()) return true;
        }
        return false;
    }
}
