package com.aether.gameplay.player;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionListener;
import com.aether.engine.session.SessionRegistry;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * Folia-safe player visibility, vanish, and spectator snapshot service storing per-player state
 * directly inside {@link SessionRegistry} with reverse-indexed cleanup on disconnect.
 */
@ThreadSafe
public final class PlayerVisibilityService implements AutoCloseable {

    private static final String VANISHED_METADATA_KEY = "vanished";
    private static final int FLAG_VANISHED = 1 << 0;
    private static final int FLAG_SPECTATOR = 1 << 1;
    private static final int FLAG_INVISIBLE = 1 << 2;

    private static final class VisibilityState {
        final UUID playerId;
        volatile @Nullable Player player;
        final AtomicInteger flags = new AtomicInteger();
        final AtomicReference<@Nullable Set<UUID>> hiddenTargets = new AtomicReference<>();
        final AtomicReference<@Nullable Set<UUID>> hiddenByViewers = new AtomicReference<>();

        VisibilityState(UUID playerId) {
            this.playerId = playerId;
        }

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
    private final SessionRegistry sessions;
    private final SessionKey<VisibilityState> stateKey;
    private final ResourceScope.Registration sessionListenerReg;
    private final Set<UUID> vanishedPlayers = ConcurrentHashMap.newKeySet();
    private final AtomicInteger activeHiddenPairs = new AtomicInteger();
    private final ConcurrentHashMap<Object, Consumer<UUID>> changeListeners = new ConcurrentHashMap<>();
    private final PlayerVisibilityListener listener = new PlayerVisibilityListener(this);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public PlayerVisibilityService(@Nullable AetherScheduler scheduler, SessionRegistry sessions) {
        this.scheduler = scheduler;
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        this.stateKey = sessions.keys().register("aether:visibility_state", null, this::cleanupState, false);
        this.sessionListenerReg = sessions.addListener(new SessionListener() {
            @Override
            public void onJoin(AetherSession session, Player player) {
                syncFromEntityThread(player);
                reconcileViewerAgainstVanished(player);
            }
        });
    }

    /** Registers Bukkit vanish/spectator/invisibility mutation event hooks. */
    public ResourceScope.Registration registerEvents(Plugin owner) {
        Objects.requireNonNull(owner, "owner");
        owner.getServer().getPluginManager().registerEvents(listener, owner);
        return () -> HandlerList.unregisterAll(listener);
    }

    @HotPath
    public boolean isVanishedAsync(UUID playerId) {
        VisibilityState s = findState(Objects.requireNonNull(playerId, "playerId"));
        return s != null && s.has(FLAG_VANISHED);
    }

    @HotPath
    public boolean isSpectatorAsync(UUID playerId) {
        VisibilityState s = findState(Objects.requireNonNull(playerId, "playerId"));
        return s != null && s.has(FLAG_SPECTATOR);
    }

    @HotPath
    public boolean isInvisibleAsync(UUID playerId) {
        VisibilityState s = findState(Objects.requireNonNull(playerId, "playerId"));
        return s != null && s.has(FLAG_INVISIBLE);
    }

    @HotPath
    public boolean isPubliclyVisibleAsync(UUID playerId) {
        VisibilityState s = findState(Objects.requireNonNull(playerId, "playerId"));
        return s == null || (s.flags.get() & (FLAG_SPECTATOR | FLAG_VANISHED)) == 0;
    }

    @HotPath
    public boolean canSeeAsync(UUID viewerId, UUID targetId) {
        Objects.requireNonNull(viewerId, "viewerId");
        Objects.requireNonNull(targetId, "targetId");
        if (activeHiddenPairs.get() == 0 || viewerId.equals(targetId)) return true;
        VisibilityState viewerState = findState(viewerId);
        Set<UUID> hidden = viewerState != null ? viewerState.hiddenTargets.get() : null;
        return hidden == null || !hidden.contains(targetId);
    }

    /** Enumerates a session snapshot using the same visibility policy as direct lookups. */
    public Stream<Player> visiblePlayers(CommandSender viewer) {
        return Arrays.stream(sessions.onlineSnapshot()).map(AetherSession::onlinePlayer)
                .filter(Objects::nonNull).filter(target -> canSee(viewer, target));
    }

    public List<String> visibleNames(CommandSender viewer) {
        return visiblePlayers(viewer).map(Player::getName).toList();
    }

    public boolean canSee(CommandSender viewer, Player target) {
        Objects.requireNonNull(viewer, "viewer");
        Objects.requireNonNull(target, "target");
        if (!(viewer instanceof Player vp)) return true;
        UUID vid = vp.getUniqueId();
        UUID tid = target.getUniqueId();
        if (vid.equals(tid)) return true;
        if (!canSeeAsync(vid, tid)) return false;
        return !(Bukkit.getServer() != null && Bukkit.isOwnedByCurrentRegion(vp)) || vp.canSee(target);
    }

    public Predicate<Player> viewerFilterForOwner(
            UUID ownerId, boolean hideAllWhenVanished, boolean hideWhenSpectator
    ) {
        return viewerFilterForOwner(ownerId, hideAllWhenVanished, hideWhenSpectator, false);
    }

    public Predicate<Player> viewerFilterForOwner(
            UUID ownerId, boolean hideAllWhenVanished, boolean hideWhenSpectator, boolean hideWhenInvisible
    ) {
        Objects.requireNonNull(ownerId, "ownerId");
        int blockMask = (hideWhenSpectator ? FLAG_SPECTATOR : 0)
                | (hideAllWhenVanished ? FLAG_VANISHED : 0)
                | (hideWhenInvisible ? FLAG_INVISIBLE : 0);
        return viewer -> {
            if (blockMask != 0) {
                VisibilityState st = findState(ownerId);
                if (st != null && (st.flags.get() & blockMask) != 0) return false;
            }
            return canSeeAsync(viewer.getUniqueId(), ownerId);
        };
    }

    public ResourceScope.Registration onVisibilityChanged(Consumer<UUID> callback) {
        Objects.requireNonNull(callback, "callback");
        Object token = new Object();
        changeListeners.put(token, callback);
        return () -> changeListeners.remove(token);
    }

    /** Existing viewers can have joined before the last vanished player's initial sample. */
    public void reconcileOnlineViewers() {
        if (closed.get() || vanishedPlayers.isEmpty()) return;
        var dispatch = Objects.requireNonNull(scheduler);
        for (var session : sessions.onlineSnapshot()) {
            var viewer = session.bukkitPlayer();
            if (viewer == null) continue;
            dispatch.runOnEntity(viewer, () -> {
                if (!closed.get() && sessions.find(session.playerId()) == session) reconcileViewerAgainstVanished(viewer);
            }, null);
        }
    }

    public void syncFromEntityThread(Player player) {
        Objects.requireNonNull(player, "player");
        if (closed.get()) return;
        UUID id = player.getUniqueId();
        VisibilityState state = stateOf(id);
        if (state == null) return;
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
        VisibilityState viewer = stateOf(viewerId);
        VisibilityState target = stateOf(targetId);
        if (viewer == null || target == null) return;
        if (viewer.ensureHiddenTargets().add(targetId)) {
            activeHiddenPairs.incrementAndGet();
            target.ensureHiddenByViewers().add(viewerId);
            fireChanged(targetId);
        }
    }

    public void recordShown(UUID viewerId, UUID targetId) {
        Objects.requireNonNull(viewerId, "viewerId");
        Objects.requireNonNull(targetId, "targetId");
        VisibilityState viewerState = findState(viewerId);
        Set<UUID> hidden = viewerState != null ? viewerState.hiddenTargets.get() : null;
        if (hidden != null && hidden.remove(targetId)) {
            activeHiddenPairs.decrementAndGet();
            VisibilityState targetState = findState(targetId);
            Set<UUID> reverse = targetState != null ? targetState.hiddenByViewers.get() : null;
            if (reverse != null) reverse.remove(viewerId);
            fireChanged(targetId);
        }
    }

    public void forgetPlayer(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        vanishedPlayers.remove(playerId);
        AetherSession session = sessions.find(playerId);
        VisibilityState removed = session != null ? session.remove(stateKey) : null;
        if (removed != null) cleanupState(removed);
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        sessionListenerReg.close();
        HandlerList.unregisterAll(listener);
        sessions.keys().unregister(stateKey);
        changeListeners.clear();
        vanishedPlayers.clear();
        activeHiddenPairs.set(0);
    }

    void syncVanishedMetadataIfOwned(Player target) {
        if (closed.get()) return;
        if (Bukkit.getServer() != null && !Bukkit.isOwnedByCurrentRegion(target)) {
            if (scheduler == null) {
                throw new IllegalStateException("AetherScheduler required for cross-region vanish metadata sync");
            }
            scheduler.runOnEntity(target, () -> syncVanishedMetadataNow(target), null);
            return;
        }
        syncVanishedMetadataNow(target);
    }

    private void syncVanishedMetadataNow(Player target) {
        if (closed.get()) return;
        UUID id = target.getUniqueId();
        VisibilityState state = stateOf(id);
        if (state == null) return;
        state.player = target;
        toggleFlag(id, state, FLAG_VANISHED, readVanishedMetadata(target));
    }

    void reconcileViewerAgainstVanished(Player viewer) {
        if (vanishedPlayers.isEmpty()) return;
        UUID viewerId = viewer.getUniqueId();
        for (UUID vanishedId : vanishedPlayers) {
            if (viewerId.equals(vanishedId)) continue;
            VisibilityState targetState = findState(vanishedId);
            Player target = targetState != null ? targetState.player : null;
            if (target != null && target.isOnline() && !viewer.canSee(target)) {
                recordHidden(viewerId, vanishedId);
            }
        }
    }

    private @Nullable VisibilityState findState(UUID playerId) {
        AetherSession session = sessions.find(playerId);
        return session != null ? session.get(stateKey) : null;
    }

    private @Nullable VisibilityState stateOf(UUID playerId) {
        AetherSession session = sessions.findOrAttachSynthetic(playerId);
        if (session == null) return null;
        VisibilityState existing = session.get(stateKey);
        if (existing != null) return existing;
        VisibilityState created = new VisibilityState(playerId);
        return session.update(stateKey, cur -> cur != null ? cur : created);
    }

    private void cleanupState(VisibilityState removed) {
        vanishedPlayers.remove(removed.playerId);
        clearPeerReferences(removed.hiddenTargets.get(), removed.playerId, true);
        clearPeerReferences(removed.hiddenByViewers.get(), removed.playerId, false);
    }

    private void clearPeerReferences(@Nullable Set<UUID> peers, UUID selfId, boolean removingViewer) {
        if (peers == null) return;
        for (UUID peerId : peers) {
            VisibilityState peer = findState(peerId);
            if (peer == null) continue;
            Set<UUID> back = removingViewer ? peer.hiddenByViewers.get() : peer.hiddenTargets.get();
            if (back != null && back.remove(selfId)) activeHiddenPairs.decrementAndGet();
        }
        peers.clear();
    }

    private void toggleFlag(UUID playerId, int bit, boolean enabled) {
        Objects.requireNonNull(playerId, "playerId");
        if (closed.get()) return;
        VisibilityState state = stateOf(playerId);
        if (state != null) toggleFlag(playerId, state, bit, enabled);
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

    @SuppressWarnings("deprecation")
    private static boolean readVanishedMetadata(Player player) {
        if (!player.hasMetadata(VANISHED_METADATA_KEY)) return false;
        var values = player.getMetadata(VANISHED_METADATA_KEY);
        for (int i = 0, n = values.size(); i < n; i++) {
            if (values.get(i).asBoolean()) return true;
        }
        return false;
    }
}
