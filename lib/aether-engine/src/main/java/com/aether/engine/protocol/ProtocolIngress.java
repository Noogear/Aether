package com.aether.engine.protocol;

import ca.spottedleaf.concurrentutil.map.concurrent.ints.ConcurrentChainedInt2ObjectHashTable;
import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.internal.EngineInternals;
import com.aether.engine.internal.PlayerPacketObserver;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandler;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.util.concurrent.GlobalEventExecutor;
import io.papermc.paper.network.ChannelInitializeListenerHolder;
import net.kyori.adventure.key.Key;
import net.minecraft.network.Connection;
import net.minecraft.network.HandlerNames;
import net.minecraft.server.level.ServerPlayer;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Single shared Netty duplex interceptor installed via Paperweight 26.3's native
 * {@link ChannelInitializeListenerHolder} at channel creation time (zero join-race window).
 * <p>
 * Combines O(1) lock-free primitive-int virtual entity routing ({@link ConcurrentChainedInt2ObjectHashTable})
 * with off-main-thread player position, chunk load/unload, and world transition observation via
 * {@link IngressDuplexHandler}.
 */
@ThreadSafe
public final class ProtocolIngress implements AutoCloseable {

    private static final String HANDLER_NAME = "aether_protocol_ingress";
    private static final Key LISTENER_KEY = Key.key("aether", "protocol_ingress");

    private final ShardedEventLoopGroup loops;
    private final ConcurrentChainedInt2ObjectHashTable<Consumer<VirtualInteraction>> routes =
            new ConcurrentChainedInt2ObjectHashTable<>();
    private final ExternalMountRegistry externalMounts = new ExternalMountRegistry();
    private final Map<UUID, Connection> connections = new ConcurrentHashMap<>();
    private final ChannelGroup installedChannels = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);
    private final AtomicBoolean channelListenerInstalled = new AtomicBoolean(false);
    private final LifecycleListener lifecycleListener = new LifecycleListener();
    private volatile @Nullable PlayerPacketObserver packetObserver;

    public ProtocolIngress(ShardedEventLoopGroup loops) {
        this.loops = Objects.requireNonNull(loops, "loops");
        EngineInternals.registerIngressBinder(this, observer -> this.packetObserver = observer);
        EngineInternals.registerExternalMounts(this, this.externalMounts);
    }

    /** Returns the backing {@link ShardedEventLoopGroup} shared with engine subsystems. */
    public ShardedEventLoopGroup eventLoops() {
        return loops;
    }

    /** Registers the native Paper {@link ChannelInitializeListenerHolder} hook for all future connections. */
    public void installChannelListener() {
        if (channelListenerInstalled.compareAndSet(false, true)) {
            ChannelInitializeListenerHolder.addListener(LISTENER_KEY, this::onInitChannel);
        }
    }

    public void attachPlayer(Player player) {
        Objects.requireNonNull(player, "player");
        UUID playerId = player.getUniqueId();
        ServerPlayer sp = ((CraftPlayer) player).getHandle();
        Connection conn = sp.connection.connection;
        connections.put(playerId, conn);
        ensureHandlerInstalled(conn, playerId, player, sp.level().uuid,
                sp.getX(), sp.getY(), sp.getZ(), sp.getYRot(), sp.getXRot(), sp.onGround());
    }

    /** Attaches all already-online players (fallback during dynamic load or reload). */
    public void attachPlayers(Iterable<? extends Player> players) {
        Objects.requireNonNull(players, "players");
        for (Player player : players) {
            attachPlayer(player);
        }
    }

    public void detachPlayer(UUID playerId) {
        Connection conn = connections.remove(playerId);
        if (conn != null) {
            removeHandler(conn);
        }
        PlayerPacketObserver observer = this.packetObserver;
        if (observer != null) {
            observer.onPlayerDisconnected(playerId);
        }
    }

    public void registerEntity(int entityId, Consumer<VirtualInteraction> handler) {
        routes.put(entityId, Objects.requireNonNull(handler, "handler"));
    }

    public void registerEntities(int[] entityIds, Consumer<VirtualInteraction> handler) {
        Objects.requireNonNull(entityIds, "entityIds");
        Objects.requireNonNull(handler, "handler");
        for (int id : entityIds) {
            routes.put(id, handler);
        }
    }

    public void unregisterEntity(int entityId) {
        routes.remove(entityId);
    }

    public void unregisterEntities(int[] entityIds) {
        Objects.requireNonNull(entityIds, "entityIds");
        for (int id : entityIds) {
            routes.remove(id);
        }
    }

    /** Applies batched additions and removals in O(K) directly against the concurrent primitive-int table. */
    public void applyRouteDiff(
            int[] addedIds,
            List<Consumer<VirtualInteraction>> addedHandlers,
            int[] removedIds
    ) {
        Objects.requireNonNull(addedIds, "addedIds");
        Objects.requireNonNull(addedHandlers, "addedHandlers");
        Objects.requireNonNull(removedIds, "removedIds");
        if (addedIds.length != addedHandlers.size()) {
            throw new IllegalArgumentException("addedIds length must match addedHandlers size");
        }
        for (int id : removedIds) {
            routes.remove(id);
        }
        for (int i = 0; i < addedIds.length; i++) {
            routes.put(addedIds[i], Objects.requireNonNull(addedHandlers.get(i), "handler"));
        }
    }

    public int trackedPlayerCount() {
        return connections.size();
    }

    public int registeredRouteCount() {
        return routes.size();
    }

    /** Package-private cached NMS connection lookup for {@link PacketTransport}. */
    @HotPath
    @Nullable Connection connectionOf(UUID playerId) {
        return connections.get(playerId);
    }

    /** Registers Bukkit join/world-change/quit lifecycle hooks for this ingress; close handle to unregister. */
    public Registration registerEvents(Plugin owner) {
        Objects.requireNonNull(owner, "owner");
        owner.getServer().getPluginManager().registerEvents(lifecycleListener, owner);
        return () -> HandlerList.unregisterAll(lifecycleListener);
    }

    @Override
    public void close() {
        if (channelListenerInstalled.compareAndSet(true, false)) {
            ChannelInitializeListenerHolder.removeListener(LISTENER_KEY);
        }
        packetObserver = null;
        HandlerList.unregisterAll(lifecycleListener);
        for (Channel channel : installedChannels) {
            removeHandlerFromChannel(channel);
        }
        installedChannels.clear();
        for (Connection conn : connections.values()) {
            removeHandler(conn);
        }
        connections.clear();
        routes.clear();
        externalMounts.clear();
    }

    /** Package-private factory enabling deterministic Netty EmbeddedChannel duplex spatial tests. */
    ChannelDuplexHandler createDuplexHandler(UUID playerId, @Nullable Player player, @Nullable UUID initialWorldId) {
        return new IngressDuplexHandler(
                loops, routes, externalMounts, () -> packetObserver, null,
                Objects.requireNonNull(playerId, "playerId"), player, initialWorldId
        );
    }

    private void onInitChannel(Channel channel) {
        var pipeline = channel.pipeline();
        ChannelHandler packetHandler = pipeline.get(HandlerNames.PACKET_HANDLER);
        if (packetHandler instanceof Connection connection) {
            if (pipeline.get(HANDLER_NAME) != null) pipeline.remove(HANDLER_NAME);
            pipeline.addBefore(HandlerNames.PACKET_HANDLER, HANDLER_NAME,
                    new IngressDuplexHandler(loops, routes, externalMounts, () -> packetObserver, connection, null, null, null));
            installedChannels.add(channel);
        }
    }

    private void ensureHandlerInstalled(
            Connection conn, UUID playerId, Player player, UUID worldId,
            double x, double y, double z, float yaw, float pitch, boolean onGround
    ) {
        Channel channel = conn.channel;
        if (channel == null || !channel.isActive()) return;
        ChannelHandler existing = channel.pipeline().get(HANDLER_NAME);
        if (existing instanceof IngressDuplexHandler duplex) {
            duplex.seedFromEntityThread(playerId, player, worldId, x, y, z, yaw, pitch, onGround);
            return;
        }
        channel.eventLoop().execute(() -> {
            var pipeline = channel.pipeline();
            ChannelHandler cur = pipeline.get(HANDLER_NAME);
            if (cur instanceof IngressDuplexHandler duplex) {
                duplex.seedFromEntityThread(playerId, player, worldId, x, y, z, yaw, pitch, onGround);
                return;
            }
            if (cur == null && pipeline.get(HandlerNames.PACKET_HANDLER) != null) {
                IngressDuplexHandler handler = new IngressDuplexHandler(
                        loops, routes, externalMounts, () -> packetObserver, conn, playerId, player, worldId
                );
                handler.seedFromEntityThread(playerId, player, worldId, x, y, z, yaw, pitch, onGround);
                pipeline.addBefore(HandlerNames.PACKET_HANDLER, HANDLER_NAME, handler);
                installedChannels.add(channel);
            }
        });
    }

    private static void removeHandler(Connection conn) {
        Channel channel = conn.channel;
        if (channel != null) removeHandlerFromChannel(channel);
    }

    private static void removeHandlerFromChannel(Channel channel) {
        if (!channel.isActive()) return;
        channel.eventLoop().execute(() -> {
            var pipeline = channel.pipeline();
            if (pipeline.get(HANDLER_NAME) != null) pipeline.remove(HANDLER_NAME);
        });
    }

    private final class LifecycleListener implements Listener {
        @EventHandler(priority = EventPriority.LOWEST)
        public void onPlayerJoin(PlayerJoinEvent event) { attachPlayer(event.getPlayer()); }

        @EventHandler(priority = EventPriority.LOWEST)
        public void onPlayerChangedWorld(PlayerChangedWorldEvent event) { attachPlayer(event.getPlayer()); }

        @EventHandler(priority = EventPriority.MONITOR)
        public void onPlayerQuit(PlayerQuitEvent event) { detachPlayer(event.getPlayer().getUniqueId()); }
    }
}
