package com.aether.engine.protocol;

import ca.spottedleaf.concurrentutil.map.concurrent.ints.ConcurrentChainedInt2ObjectHashTable;
import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.internal.ExternalMountAccess;
import com.aether.engine.internal.PlayerPacketObserver;
import com.aether.engine.internal.SessionInternalAccess;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionListener;
import com.aether.engine.session.SessionRegistry;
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
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Netty duplex pipeline installed via Paper's {@link ChannelInitializeListenerHolder}
 * and driven by {@link PacketTags}.
 */
@ThreadSafe
public final class ProtocolPipeline implements AutoCloseable {

    static final String HANDLER_NAME = "aether_protocol_pipeline";
    private static final Key LISTENER_KEY = Key.key("aether", "protocol_pipeline");

    private final ShardedEventLoopGroup loops;
    private final SessionRegistry sessions;
    private final SessionInternalAccess sessionInternal;
    private final ConcurrentChainedInt2ObjectHashTable<Consumer<VirtualInteraction>> routes =
            new ConcurrentChainedInt2ObjectHashTable<>();
    private final ExternalMountRegistry externalMounts = new ExternalMountRegistry();
    private final ChannelGroup installedChannels = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);
    private final AtomicBoolean channelListenerInstalled = new AtomicBoolean(false);
    private final AtomicBoolean pipelineOrderWarning = new AtomicBoolean(false);
    private final ProtocolDuplexHandler.Shared duplexShared;
    private final Registration sessionListenerReg;

    public ProtocolPipeline(ShardedEventLoopGroup loops, SessionRegistry sessions) {
        this.loops = Objects.requireNonNull(loops, "loops");
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        this.sessionInternal = sessions.requireCapability(SessionInternalAccess.class);
        this.duplexShared = new ProtocolDuplexHandler.Shared(
                sessionInternal, loops, routes, externalMounts, pipelineOrderWarning
        );
        sessions.bindCapability(ExternalMountAccess.class, externalMounts);
        this.sessionListenerReg = sessions.addListener(new PipelineSessionListener());
    }

    public ShardedEventLoopGroup eventLoops() {
        return loops;
    }

    public SessionRegistry sessions() {
        return sessions;
    }

    public void installChannelListener() {
        if (channelListenerInstalled.compareAndSet(false, true)) {
            ChannelInitializeListenerHolder.addListener(LISTENER_KEY, this::onInitChannel);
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

    public int registeredRouteCount() {
        return routes.size();
    }

    public boolean hasPipelineOrderWarning() {
        return pipelineOrderWarning.get();
    }

    @HotPath
    public boolean hasInboundHooksFor(Class<?> packetType) {
        return PacketTags.hasInbound(packetType);
    }

    @HotPath
    public boolean hasOutboundHooksFor(Class<?> packetType) {
        return PacketTags.hasOutbound(packetType);
    }

    @Override
    public void close() {
        if (channelListenerInstalled.compareAndSet(true, false)) {
            ChannelInitializeListenerHolder.removeListener(LISTENER_KEY);
        }
        sessionListenerReg.close();
        sessionInternal.setPacketObserver(null);
        sessions.unbindCapability(ExternalMountAccess.class, externalMounts);
        for (Channel channel : installedChannels) {
            removeHandlerFromChannel(channel);
        }
        installedChannels.clear();
        for (AetherSession session : sessions.onlineSnapshot()) {
            Connection conn = sessionInternal.connectionOf(session.playerId());
            if (conn != null) {
                removeHandler(conn);
            }
        }
        routes.clear();
        externalMounts.clear();
    }

    @HotPath
    @Nullable Connection connectionOf(UUID playerId) {
        return sessionInternal.connectionOf(playerId);
    }

    ExternalMountRegistry externalMounts() {
        return externalMounts;
    }

    ChannelDuplexHandler createDuplexHandler(UUID playerId, @Nullable Player player, @Nullable UUID initialWorldId) {
        return new ProtocolDuplexHandler(
                duplexShared, null, Objects.requireNonNull(playerId, "playerId"), player, initialWorldId
        );
    }

    private void attachPlayer(Player player) {
        Objects.requireNonNull(player, "player");
        UUID playerId = player.getUniqueId();
        ServerPlayer sp = ((CraftPlayer) player).getHandle();
        Connection conn = sp.connection.connection;
        UUID worldId = sp.level().uuid;
        sessionInternal.bindChannel(playerId, player, conn, worldId);
        ensureHandlerInstalled(conn, playerId, player, worldId,
                sp.getX(), sp.getY(), sp.getZ(), sp.getYRot(), sp.getXRot(), sp.onGround());
    }

    private void detachPlayer(UUID playerId) {
        Connection conn = sessionInternal.connectionOf(playerId);
        if (conn != null) {
            removeHandler(conn);
        }
        PlayerPacketObserver obs = sessionInternal.packetObserver();
        if (obs != null) {
            obs.onPlayerDisconnected(playerId);
        }
    }

    private void onInitChannel(Channel channel) {
        var pipeline = channel.pipeline();
        ChannelHandler packetHandler = pipeline.get(HandlerNames.PACKET_HANDLER);
        if (packetHandler instanceof Connection connection) {
            if (pipeline.get(HANDLER_NAME) != null) {
                pipeline.remove(HANDLER_NAME);
            }
            pipeline.addBefore(
                    HandlerNames.PACKET_HANDLER,
                    HANDLER_NAME,
                    new ProtocolDuplexHandler(duplexShared, connection, null, null, null)
            );
            installedChannels.add(channel);
        }
    }

    private void ensureHandlerInstalled(
            Connection conn, UUID playerId, Player player, UUID worldId,
            double x, double y, double z, float yaw, float pitch, boolean onGround
    ) {
        Channel channel = conn.channel;
        if (channel == null || !channel.isActive()) {
            return;
        }
        ChannelHandler existing = channel.pipeline().get(HANDLER_NAME);
        if (existing instanceof ProtocolDuplexHandler duplex) {
            duplex.seedFromEntityThread(playerId, player, worldId, x, y, z, yaw, pitch, onGround);
            return;
        }
        channel.eventLoop().execute(() -> {
            var pipeline = channel.pipeline();
            ChannelHandler cur = pipeline.get(HANDLER_NAME);
            if (cur instanceof ProtocolDuplexHandler duplex) {
                duplex.seedFromEntityThread(playerId, player, worldId, x, y, z, yaw, pitch, onGround);
                return;
            }
            if (cur == null && pipeline.get(HandlerNames.PACKET_HANDLER) != null) {
                ProtocolDuplexHandler handler = new ProtocolDuplexHandler(
                        duplexShared, conn, playerId, player, worldId
                );
                handler.seedFromEntityThread(playerId, player, worldId, x, y, z, yaw, pitch, onGround);
                pipeline.addBefore(HandlerNames.PACKET_HANDLER, HANDLER_NAME, handler);
                installedChannels.add(channel);
            }
        });
    }

    private static void removeHandler(Connection conn) {
        Channel channel = conn.channel;
        if (channel != null) {
            removeHandlerFromChannel(channel);
        }
    }

    private static void removeHandlerFromChannel(Channel channel) {
        if (!channel.isActive()) {
            return;
        }
        channel.eventLoop().execute(() -> {
            var pipeline = channel.pipeline();
            if (pipeline.get(HANDLER_NAME) != null) {
                pipeline.remove(HANDLER_NAME);
            }
        });
    }

    private final class PipelineSessionListener implements SessionListener {
        @Override
        public void onJoin(AetherSession session, Player player) {
            attachPlayer(player);
        }

        @Override
        public void onWorldSwitch(AetherSession session, Player player, @Nullable UUID previousWorldId, UUID newWorldId) {
            attachPlayer(player);
        }

        @Override
        public void onQuit(AetherSession session) {
            detachPlayer(session.playerId());
        }
    }
}
