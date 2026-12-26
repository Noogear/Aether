package com.aether.engine.protocol;

import ca.spottedleaf.concurrentutil.map.concurrent.ints.ConcurrentChainedInt2ObjectHashTable;
import com.aether.core.contract.ThreadContracts.NettyThreadSafe;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.internal.ContainerClickRing;
import com.aether.engine.internal.PlayerPacketObserver;
import com.aether.engine.internal.SessionInternalAccess;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import net.minecraft.network.protocol.game.CommonPlayerSpawnInfo;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.network.protocol.game.ServerboundAttackPacket;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.network.protocol.game.ServerboundPlayerInputPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.ai.attributes.Attributes;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Netty-thread-confined {@link ChannelDuplexHandler} classifying the 17 handled game packets via
 * {@link PacketTags} with zero lock contention and a single channel-bound {@link ContainerClickRing}.
 */
@NettyThreadSafe
final class ProtocolDuplexHandler extends ChannelDuplexHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ProtocolPipeline.class);
    private static final String[] EXTERNAL_HANDLER_MARKERS = {
            "packetevents", "pe_encoder", "pe_decoder", "viaversion", "protocol_lib"
    };

    record Shared(
            SessionInternalAccess sessions,
            ShardedEventLoopGroup loops,
            ConcurrentChainedInt2ObjectHashTable<Consumer<VirtualInteraction>> routes,
            ExternalMountRegistry externalMounts,
            AtomicBoolean orderWarningFlag
    ) {}

    private final SessionInternalAccess sessions;
    private final ShardedEventLoopGroup loops;
    private final ConcurrentChainedInt2ObjectHashTable<Consumer<VirtualInteraction>> routes;
    private final ExternalMountRegistry externalMounts;
    private final AtomicBoolean orderWarningFlag;
    private final @Nullable Connection connection;
    private final @Nullable UUID fixedPlayerId;
    private final @Nullable Player fixedPlayer;
    private final ContainerClickRing clickRing = new ContainerClickRing();
    private final IngressPoseState pose = new IngressPoseState();
    private final List<ClientboundSetPassengersPacket> afterOut = new ArrayList<>(4);
    private volatile @Nullable UUID cachedPlayerId;
    private volatile @Nullable Player cachedPlayer;
    private volatile @Nullable UUID lastWorldId;

    ProtocolDuplexHandler(
            Shared shared,
            @Nullable Connection connection,
            @Nullable UUID fixedPlayerId,
            @Nullable Player fixedPlayer,
            @Nullable UUID initialWorldId
    ) {
        this.sessions = shared.sessions();
        this.loops = shared.loops();
        this.routes = shared.routes();
        this.externalMounts = shared.externalMounts();
        this.orderWarningFlag = shared.orderWarningFlag();
        this.connection = connection;
        this.fixedPlayerId = fixedPlayerId;
        this.fixedPlayer = fixedPlayer;
        this.cachedPlayerId = fixedPlayerId;
        this.cachedPlayer = fixedPlayer;
        this.lastWorldId = initialWorldId;
    }

    boolean belongsTo(Shared owner) {
        return routes == owner.routes();
    }

    void seedFromEntityThread(
            UUID playerId, Player player, UUID worldId,
            double x, double y, double z, float yaw, float pitch, boolean onGround
    ) {
        this.cachedPlayerId = playerId;
        this.cachedPlayer = player;
        this.lastWorldId = worldId;
        this.pose.seedFromEntityThread(x, y, z, yaw, pitch, onGround);
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
        ctx.channel().attr(ContainerClickRing.CHANNEL_KEY).set(clickRing);
        checkPipelineOrder(ctx);
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) {
        ctx.channel().attr(ContainerClickRing.CHANNEL_KEY).compareAndSet(clickRing, null);
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        int tag = PacketTags.tagOf(msg.getClass());
        if (tag == PacketTags.NONE || tag >= PacketTags.OUT_BUNDLE) {
            super.channelRead(ctx, msg);
            return;
        }
        if (handleInbound(tag, msg)) {
            return;
        }
        super.channelRead(ctx, msg);
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
        int tag = PacketTags.tagOf(msg.getClass());
        if (tag < PacketTags.OUT_BUNDLE) {
            super.write(ctx, msg, promise);
            return;
        }
        if (tag == PacketTags.OUT_BUNDLE) {
            writeBundle(ctx, (ClientboundBundlePacket) msg, promise);
        } else if (tag == PacketTags.OUT_SET_PASSENGERS) {
            ClientboundSetPassengersPacket pax = (ClientboundSetPassengersPacket) msg;
            ClientboundSetPassengersPacket out = externalMounts.hasBindings()
                    ? externalMounts.rewriteOutboundSetPassengers(resolvePlayerId(), pax)
                    : pax;
            super.write(ctx, out, promise);
        } else if (tag == PacketTags.OUT_ADD_ENTITY) {
            super.write(ctx, msg, promise);
            replayAfterAddEntity(ctx, ((ClientboundAddEntityPacket) msg).getId());
        } else {
            super.write(ctx, msg, promise);
            PlayerPacketObserver obs = sessions.packetObserver();
            observeOutbound(obs, tag, msg);
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        endPlaySession();
        super.channelInactive(ctx);
    }

    private boolean handleInbound(int tag, Object msg) {
        return switch (tag) {
            case PacketTags.IN_MOVE -> {
                PlayerPacketObserver obs = sessions.packetObserver();
                if (obs != null) {
                    pose.observeMove(obs, resolvePlayerId(), resolveBukkitPlayer(), connection, lastWorldId, (ServerboundMovePlayerPacket) msg);
                }
                yield false;
            }
            case PacketTags.IN_VEHICLE -> {
                PlayerPacketObserver obs = sessions.packetObserver();
                if (obs != null) {
                    pose.observeVehicle(obs, resolvePlayerId(), resolveBukkitPlayer(), connection, lastWorldId, (ServerboundMoveVehiclePacket) msg);
                }
                yield false;
            }
            case PacketTags.IN_INPUT -> {
                pose.observeInput(sessions.packetObserver(), resolvePlayerId(), connection, (ServerboundPlayerInputPacket) msg);
                yield false;
            }
            case PacketTags.IN_CLICK -> {
                ServerboundContainerClickPacket click = (ServerboundContainerClickPacket) msg;
                clickRing.record(click.containerId(), click.slotNum(), click.buttonNum(), click.stateId());
                yield false;
            }
            case PacketTags.IN_INTERACT -> dispatchInteract((ServerboundInteractPacket) msg);
            case PacketTags.IN_ATTACK -> dispatchAttack((ServerboundAttackPacket) msg);
            case PacketTags.IN_ACCEPT_TELEPORT -> {
                pose.observeTeleportConfirm((ServerboundAcceptTeleportationPacket) msg);
                yield false;
            }
            default -> false;
        };
    }

    private boolean dispatchInteract(ServerboundInteractPacket interact) {
        if (routes.isEmpty()) return false;
        Consumer<VirtualInteraction> target = routes.get(interact.entityId());
        UUID playerId = target != null ? resolvePlayerId() : null;
        if (target == null || playerId == null) return false;
        EquipmentSlot slot = interact.hand() == InteractionHand.MAIN_HAND ? EquipmentSlot.HAND : EquipmentSlot.OFF_HAND;
        route(target, playerId, interact.entityId(), VirtualInteraction.Kind.INTERACT, slot, interact.usingSecondaryAction());
        return true;
    }

    private boolean dispatchAttack(ServerboundAttackPacket attack) {
        if (routes.isEmpty()) return false;
        Consumer<VirtualInteraction> target = routes.get(attack.entityId());
        UUID playerId = target != null ? resolvePlayerId() : null;
        if (target == null || playerId == null) return false;
        route(target, playerId, attack.entityId(), VirtualInteraction.Kind.ATTACK, EquipmentSlot.HAND, pose.isSneaking());
        return true;
    }

    private void route(
            Consumer<VirtualInteraction> target, UUID playerId, int entityId,
            VirtualInteraction.Kind kind, EquipmentSlot hand, boolean sneaking
    ) {
        if (target instanceof VirtualInteraction.EntityRoute entityRoute) {
            Player actor = resolveBukkitPlayer();
            if (actor != null && entityRoute.accepts(playerId, kind, hand)) {
                entityRoute.dispatch(actor, new VirtualInteraction(playerId, entityId, kind, hand, sneaking));
            }
        } else {
            var event = new VirtualInteraction(playerId, entityId, kind, hand, sneaking);
            loops.executeFor(playerId, () -> {
                if (connection != null && sessions.connectionOf(playerId) != connection) return;
                if (routes.get(entityId) == target) target.accept(event);
            });
        }
    }

    private void writeBundle(ChannelHandlerContext ctx, ClientboundBundlePacket bundle, ChannelPromise promise) throws Exception {
        ClientboundBundlePacket out = bundle;
        if (externalMounts.hasBindings()) {
            afterOut.clear();
            out = externalMounts.rewriteOutboundBundle(resolvePlayerId(), bundle, afterOut);
        }
        super.write(ctx, out, promise);
        if (!afterOut.isEmpty()) {
            try {
                for (int i = 0, n = afterOut.size(); i < n; i++) {
                    super.write(ctx, afterOut.get(i), ctx.voidPromise());
                }
            } finally {
                afterOut.clear();
            }
        }
        PlayerPacketObserver obs = sessions.packetObserver();
        if (obs != null) {
            for (Packet<? super ClientGamePacketListener> sub : bundle.subPackets()) {
                int subTag = PacketTags.tagOf(sub.getClass());
                if (subTag >= PacketTags.OUT_CHUNK) {
                    observeOutbound(obs, subTag, sub);
                }
            }
        }
    }

    private void replayAfterAddEntity(ChannelHandlerContext ctx, int entityId) throws Exception {
        if (!externalMounts.hasBindings()) return;
        ClientboundSetPassengersPacket replay = externalMounts.replayAfterAddEntity(resolvePlayerId(), entityId);
        if (replay != null) {
            super.write(ctx, replay, ctx.voidPromise());
        }
    }

    private void observeOutbound(@Nullable PlayerPacketObserver obs, int tag, Object msg) {
        switch (tag) {
            case PacketTags.OUT_CHUNK -> {
                if (obs != null) observeChunk(obs, (ClientboundLevelChunkWithLightPacket) msg);
            }
            case PacketTags.OUT_FORGET_CHUNK -> {
                if (obs != null) observeForgetChunk(obs, (ClientboundForgetLevelChunkPacket) msg);
            }
            case PacketTags.OUT_TELEPORT -> {
                if (obs != null) {
                    pose.observeTeleport(obs, resolvePlayerId(), resolveBukkitPlayer(), connection, lastWorldId, (ClientboundPlayerPositionPacket) msg);
                }
            }
            case PacketTags.OUT_RESPAWN -> observeWorldReset(obs, ((ClientboundRespawnPacket) msg).commonPlayerSpawnInfo());
            case PacketTags.OUT_LOGIN -> observeWorldReset(obs, ((ClientboundLoginPacket) msg).commonPlayerSpawnInfo());
            case PacketTags.OUT_CONFIG -> endPlaySession();
            case PacketTags.OUT_ATTRS -> {
                if (obs != null) observeAttributes(obs, (ClientboundUpdateAttributesPacket) msg);
            }
            default -> {}
        }
    }

    private void observeChunk(PlayerPacketObserver obs, ClientboundLevelChunkWithLightPacket chunk) {
        UUID playerId = resolvePlayerId();
        UUID worldId = lastWorldId;
        if (playerId != null && worldId != null) {
            obs.onPlayerChunkSent(playerId, resolveBukkitPlayer(), connection, worldId, chunk.x(), chunk.z());
        }
    }

    private void observeForgetChunk(PlayerPacketObserver obs, ClientboundForgetLevelChunkPacket forget) {
        UUID playerId = resolvePlayerId();
        UUID worldId = lastWorldId;
        if (playerId != null && worldId != null) {
            var pos = forget.pos();
            obs.onPlayerChunkForgotten(playerId, resolveBukkitPlayer(), connection, worldId, pos.x(), pos.z());
        }
    }

    private void observeWorldReset(@Nullable PlayerPacketObserver obs, CommonPlayerSpawnInfo spawnInfo) {
        UUID worldId = resolveWorldIdForSpawnInfo(spawnInfo);
        this.lastWorldId = worldId;
        pose.reset();
        UUID playerId = resolvePlayerId();
        if (obs != null && playerId != null && worldId != null) {
            obs.onPlayerWorldReset(playerId, resolveBukkitPlayer(), connection, worldId);
        }
    }

    private void endPlaySession() {
        UUID playerId = resolvePlayerId();
        lastWorldId = null;
        cachedPlayer = null;
        cachedPlayerId = null;
        pose.reset();
        if (playerId != null) sessions.endPlaySession(playerId, connection);
    }

    private void observeAttributes(PlayerPacketObserver obs, ClientboundUpdateAttributesPacket packet) {
        Player player = resolveBukkitPlayer();
        if (player == null || player.getEntityId() != packet.getEntityId()) return;
        for (var update : packet.getValues()) {
            if (update.attribute().equals(Attributes.SCALE)) {
                obs.onScaleChanged(player, update.modifiers().isEmpty() ? (float) update.base() : Float.NaN);
                return;
            }
        }
    }

    private @Nullable UUID resolveWorldIdForSpawnInfo(CommonPlayerSpawnInfo spawnInfo) {
        if (connection != null && connection.getPacketListener() instanceof ServerGamePacketListenerImpl) {
            MinecraftServer server = MinecraftServer.getServer();
            ServerLevel target = server != null ? server.getLevel(spawnInfo.dimension()) : null;
            return target != null ? target.uuid : null;
        }
        return null;
    }

    private void checkPipelineOrder(ChannelHandlerContext ctx) {
        List<String> names = ctx.pipeline().names();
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

    private @Nullable UUID resolvePlayerId() {
        UUID id = fixedPlayerId != null ? fixedPlayerId : cachedPlayerId;
        if (id != null) return id;
        if (connection != null) {
            PacketListener listener = connection.getPacketListener();
            if (listener instanceof ServerGamePacketListenerImpl game) {
                ServerPlayer sp = game.player;
                if (sp != null) {
                    id = sp.getUUID();
                    this.cachedPlayerId = id;
                    return id;
                }
            }
        }
        return null;
    }

    private @Nullable Player resolveBukkitPlayer() {
        return fixedPlayer != null ? fixedPlayer : cachedPlayer;
    }
}
