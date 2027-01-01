package com.aether.engine.protocol;

import ca.spottedleaf.concurrentutil.map.concurrent.ints.ConcurrentChainedInt2ObjectHashTable;
import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.internal.ExternalMountAccess;
import com.aether.engine.internal.SessionInternalAccess;
import com.aether.engine.internal.VirtualBlockAccess;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionListener;
import com.aether.engine.session.SessionRegistry;
import io.netty.channel.Channel;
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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Netty duplex pipeline installed via Paper's {@link ChannelInitializeListenerHolder}
 * and driven by {@link PacketTags}.
 */
@ThreadSafe
public final class ProtocolPipeline implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ProtocolPipeline.class);
    private static final String[] EXTERNAL_HANDLER_MARKERS = {
            "packetevents", "pe_encoder", "pe_decoder", "viaversion", "protocol_lib"
    };

    static final String HANDLER_NAME = "aether_protocol_pipeline";
    private static final Key LISTENER_KEY = Key.key("aether", "protocol_pipeline");

    private final ShardedEventLoopGroup loops;
    private final SessionRegistry sessions;
    private final SessionInternalAccess sessionInternal;
    private final ConcurrentChainedInt2ObjectHashTable<Consumer<VirtualInteraction>> routes =
            new ConcurrentChainedInt2ObjectHashTable<>();
    private final ItemPacketOverlayService overlays = new ItemPacketOverlayService();
    public ItemPacketOverlayService itemOverlays() { return overlays; }
    private final ExternalMountRegistry externalMounts = new ExternalMountRegistry();
    private final AtomicReference<@Nullable VirtualBlockAccess> virtualBlocks = new AtomicReference<>();
    private final VirtualBlockAccess.Binder virtualBlockBinder = this::bindVirtualBlocks;
    private final ChannelGroup installedChannels = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);
    private volatile boolean stopped;
    private boolean channelListenerInstalled;
    private final AtomicBoolean pipelineOrderWarning = new AtomicBoolean(false);
    private final ProtocolDuplexHandler.Shared duplexShared;
    private final Registration sessionListenerReg;

    public ProtocolPipeline(ShardedEventLoopGroup loops, SessionRegistry sessions) {
        this.loops = Objects.requireNonNull(loops, "loops");
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        this.sessionInternal = sessions.requireCapability(SessionInternalAccess.class);
        this.duplexShared = new ProtocolDuplexHandler.Shared(
                sessionInternal, loops, routes, externalMounts, virtualBlocks, pipelineOrderWarning, overlays
        );
        sessions.bindCapability(ExternalMountAccess.class, externalMounts);
        sessions.bindCapability(VirtualBlockAccess.Binder.class, virtualBlockBinder);
        this.sessionListenerReg = sessions.addListener(new PipelineSessionListener());
    }

    public ShardedEventLoopGroup eventLoops() {
        return loops;
    }

    public SessionRegistry sessions() {
        return sessions;
    }

    public synchronized void installChannelListener() {
        if (!stopped && !channelListenerInstalled) {
            ChannelInitializeListenerHolder.addListener(LISTENER_KEY, this::onInitChannel);
            channelListenerInstalled = true;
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

    static void checkPipelineOrder(List<String> names, AtomicBoolean orderWarningFlag) {
        int selfIdx = names.indexOf(ProtocolPipeline.HANDLER_NAME);
        if (selfIdx < 0) return;
        for (int i = 0; i < selfIdx; i++) {
            String lower = names.get(i).toLowerCase(Locale.ROOT);
            for (String marker : EXTERNAL_HANDLER_MARKERS) {
                if (lower.contains(marker)) {
                    if (orderWarningFlag.compareAndSet(false, true)) {
                        LOG.warn("Aether protocol handler placed after external handler '{}'", names.get(i));
                    }
                    return;
                }
            }
        }
    }

    public boolean hasPipelineOrderWarning() {
        return pipelineOrderWarning.get();
    }

    /** Binds the engine's internal virtual-block packet hook until the returned registration closes. */
    Registration bindVirtualBlocks(VirtualBlockAccess access) {
        Objects.requireNonNull(access, "access");
        virtualBlocks.set(access);
        return () -> virtualBlocks.compareAndSet(access, null);
    }

    @HotPath
    public boolean hasInboundHooksFor(Class<?> packetType) {
        return PacketTags.hasInbound(packetType);
    }

    @HotPath
    public boolean hasOutboundHooksFor(Class<?> packetType) {
        return PacketTags.hasOutbound(packetType);
    }

    /** Stop packet callbacks before the host drains accepted frames and releases scene state. */
    public void stopIngress() {
        synchronized (this) {
            if (stopped) return;
            stopped = true;
            if (channelListenerInstalled) ChannelInitializeListenerHolder.removeListener(LISTENER_KEY);
        }
        sessionListenerReg.close();
        sessionInternal.setPacketObserver(null);
        for (Channel channel : installedChannels) {
            removeHandlerFromChannel(channel);
        }
        installedChannels.clear();
        routes.clear();
    }

    @Override
    public void close() {
        stopIngress();
        sessions.unbindCapability(ExternalMountAccess.class, externalMounts);
        sessions.unbindCapability(VirtualBlockAccess.Binder.class, virtualBlockBinder);
        externalMounts.clear();
        virtualBlocks.set(null);
    }

    @HotPath
    @Nullable Connection connectionOf(UUID playerId) {
        return sessionInternal.connectionOf(playerId);
    }

    ExternalMountRegistry externalMounts() {
        return externalMounts;
    }

    ProtocolDuplexHandler createDuplexHandler(UUID playerId, @Nullable Player player, @Nullable UUID initialWorldId) {
        var handler = new ProtocolDuplexHandler(duplexShared, null);
        handler.bindPlayer(Objects.requireNonNull(playerId, "playerId"), player, player == null ? 0 : player.getEntityId(), initialWorldId);
        return handler;
    }

    private void attachPlayer(Player player) {
        UUID playerId = player.getUniqueId();
        ServerPlayer sp = ((CraftPlayer) player).getHandle();
        Connection conn = sp.connection.connection;
        UUID worldId = sp.level().uuid;
        ensureHandlerInstalled(conn, playerId, player, sp.getId(), worldId,
                sp.getX(), sp.getY(), sp.getZ(), sp.getYRot(), sp.getXRot(), sp.onGround());
    }

    private void onInitChannel(Channel channel) {
        if (channel.pipeline().get(HandlerNames.PACKET_HANDLER) instanceof Connection connection) {
            install(channel, new ProtocolDuplexHandler(duplexShared, connection));
        }
    }

    void install(Channel channel, ProtocolDuplexHandler handler) {
        if (stopped) return;
        var pipeline = channel.pipeline();
        if (pipeline.get(HANDLER_NAME) != null) pipeline.remove(HANDLER_NAME);
        pipeline.addBefore(HandlerNames.PACKET_HANDLER, HANDLER_NAME, handler);
        installedChannels.add(channel);
        if (stopped) {
            installedChannels.remove(channel);
            if (pipeline.get(HANDLER_NAME) == handler) pipeline.remove(handler);
        }
    }

    private void ensureHandlerInstalled(
            Connection conn, UUID playerId, Player player, int entityId, UUID worldId,
            double x, double y, double z, float yaw, float pitch, boolean onGround
    ) {
        Channel channel = conn.channel;
        if (stopped || channel == null || !channel.isActive()) {
            return;
        }
        ChannelHandler existing = channel.pipeline().get(HANDLER_NAME);
        if (existing instanceof ProtocolDuplexHandler duplex && duplex.belongsTo(duplexShared)) {
            duplex.seedFromEntityThread(playerId, player, entityId, worldId, x, y, z, yaw, pitch, onGround);
            return;
        }
        channel.eventLoop().execute(() -> {
            if (stopped || !channel.isActive()) return;
            var pipeline = channel.pipeline();
            ChannelHandler cur = pipeline.get(HANDLER_NAME);
            if (cur instanceof ProtocolDuplexHandler duplex && duplex.belongsTo(duplexShared)) {
                duplex.seedFromEntityThread(playerId, player, entityId, worldId, x, y, z, yaw, pitch, onGround);
                return;
            }
            if (pipeline.get(HandlerNames.PACKET_HANDLER) != null) {
                var handler = new ProtocolDuplexHandler(duplexShared, conn);
                handler.seedFromEntityThread(playerId, player, entityId, worldId, x, y, z, yaw, pitch, onGround);
                install(channel, handler);
            }
        });
    }

    private void removeHandlerFromChannel(Channel channel) {
        if (!channel.isActive()) {
            return;
        }
        Runnable remove = () -> {
            var pipeline = channel.pipeline();
            if (pipeline.get(HANDLER_NAME) instanceof ProtocolDuplexHandler handler && handler.belongsTo(duplexShared)) {
                pipeline.remove(handler);
            }
        };
        var loop = channel.eventLoop();
        if (loop.inEventLoop()) remove.run();
        else {
            try {
                loop.execute(remove);
            } catch (java.util.concurrent.RejectedExecutionException rejected) {
                org.slf4j.LoggerFactory.getLogger(ProtocolPipeline.class)
                    .warn("Channel loop stopped before protocol cleanup for {}", channel.id(), rejected);
            }
        }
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


    }
}
