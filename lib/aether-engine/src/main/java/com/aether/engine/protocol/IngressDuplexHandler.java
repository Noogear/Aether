package com.aether.engine.protocol;

import ca.spottedleaf.concurrentutil.map.concurrent.ints.ConcurrentChainedInt2ObjectHashTable;
import com.aether.core.contract.ThreadContracts.NettyThreadSafe;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.internal.ContainerClickRing;
import com.aether.engine.internal.PlayerPacketObserver;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketListener;
import net.minecraft.network.protocol.Packet;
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
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static com.aether.engine.protocol.PacketTags.*;

/**
 * Package-private Netty-thread-confined {@link ChannelDuplexHandler} shared by {@link ProtocolIngress}.
 * Uses O(1) {@link PacketTags} dispatch so ~95% of Minecraft traffic exits in a single branch,
 * while intercepting virtual entity clicks and observing movement, teleports, respawns, configuration-phase
 * transitions, and chunk load/unload directly on each player's Netty EventLoop thread.
 */
@NettyThreadSafe
final class IngressDuplexHandler extends ChannelDuplexHandler {

    private final ShardedEventLoopGroup loops;
    private final ConcurrentChainedInt2ObjectHashTable<Consumer<VirtualInteraction>> routes;
    private final ExternalMountRegistry externalMounts;
    private final Supplier<@Nullable PlayerPacketObserver> observerSupplier;
    private final @Nullable Connection connection;
    private final @Nullable UUID fixedPlayerId;
    private final @Nullable Player fixedPlayer;
    private final ContainerClickRing clickRing = new ContainerClickRing();
    private final IngressPoseState pose = new IngressPoseState();
    private @Nullable ArrayList<ClientboundSetPassengersPacket> mountFollowUps;
    private volatile @Nullable UUID cachedPlayerId;
    private volatile @Nullable Player cachedPlayer;
    private volatile @Nullable UUID lastWorldId;

    IngressDuplexHandler(
            ShardedEventLoopGroup loops,
            ConcurrentChainedInt2ObjectHashTable<Consumer<VirtualInteraction>> routes,
            ExternalMountRegistry externalMounts,
            Supplier<@Nullable PlayerPacketObserver> observerSupplier,
            @Nullable Connection connection, @Nullable UUID fixedPlayerId,
            @Nullable Player fixedPlayer, @Nullable UUID initialWorldId
    ) {
        this.loops = loops;
        this.routes = routes;
        this.externalMounts = externalMounts;
        this.observerSupplier = observerSupplier;
        this.connection = connection;
        this.fixedPlayerId = fixedPlayerId;
        this.fixedPlayer = fixedPlayer;
        this.cachedPlayerId = fixedPlayerId;
        this.cachedPlayer = fixedPlayer;
        this.lastWorldId = initialWorldId;
    }

    /** Seeds immutable/snapshot player identity from the owning entity tick thread (Folia-safe for Netty reads). */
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
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        int tag = PacketTags.INBOUND.get(msg.getClass());
        if (tag == IN_PASS) {
            super.channelRead(ctx, msg);
            return;
        }
        if (handleTaggedInbound(tag, msg)) return;
        super.channelRead(ctx, msg);
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
        int tag = PacketTags.OUTBOUND.get(msg.getClass());
        if (tag == OUT_PASS) {
            super.write(ctx, msg, promise);
            return;
        }
        Object outgoing = msg;
        List<ClientboundSetPassengersPacket> followUps = null;
        if (externalMounts.hasBindings()) {
            if (tag == OUT_SET_PASSENGERS) {
                outgoing = externalMounts.rewriteOutboundSetPassengers(resolvePlayerId(), (ClientboundSetPassengersPacket) msg);
            } else if (tag == OUT_BUNDLE) {
                ArrayList<ClientboundSetPassengersPacket> buf = mountFollowUps;
                if (buf == null) mountFollowUps = buf = new ArrayList<>(2);
                else buf.clear();
                followUps = buf;
                outgoing = externalMounts.rewriteOutboundBundle(resolvePlayerId(), (ClientboundBundlePacket) msg, buf);
            }
        }
        super.write(ctx, outgoing, promise);
        if (externalMounts.hasBindings()) {
            try {
                writeMountFollowUps(ctx, tag, msg, followUps);
            } finally {
                if (followUps != null) followUps.clear();
            }
        }
        observeOutbound(tag, msg);
    }

    private void writeMountFollowUps(
            ChannelHandlerContext ctx, int tag, Object originalMsg,
            @Nullable List<ClientboundSetPassengersPacket> bundleFollowUps
    ) throws Exception {
        if (tag == OUT_ADD_ENTITY) {
            int entityId = ((ClientboundAddEntityPacket) originalMsg).getId();
            ClientboundSetPassengersPacket replay = externalMounts.replayAfterAddEntity(resolvePlayerId(), entityId);
            if (replay != null) super.write(ctx, replay, ctx.voidPromise());
        } else if (bundleFollowUps != null && !bundleFollowUps.isEmpty()) {
            for (int i = 0, n = bundleFollowUps.size(); i < n; i++) {
                super.write(ctx, bundleFollowUps.get(i), ctx.voidPromise());
            }
        }
    }

    private void observeOutbound(int tag, Object msg) {
        PlayerPacketObserver observer = observerSupplier.get();
        if (observer == null) return;
        if (tag == OUT_BUNDLE) {
            for (Packet<?> sub : ((ClientboundBundlePacket) msg).subPackets()) {
                int subTag = PacketTags.OUTBOUND.get(sub.getClass());
                if (subTag != OUT_PASS) observeTaggedOutbound(observer, subTag, sub);
            }
        } else {
            observeTaggedOutbound(observer, tag, msg);
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        PlayerPacketObserver observer = observerSupplier.get();
        if (observer != null) {
            UUID playerId = resolvePlayerId();
            if (playerId != null) observer.onPlayerDisconnected(playerId);
        }
        super.channelInactive(ctx);
    }

    private boolean handleTaggedInbound(int tag, Object msg) {
        switch (tag) {
            case IN_INTERACT -> { return !routes.isEmpty() && dispatchInteract((ServerboundInteractPacket) msg); }
            case IN_ATTACK -> { return !routes.isEmpty() && dispatchAttack((ServerboundAttackPacket) msg); }
            case IN_MOVE -> {
                PlayerPacketObserver observer = observerSupplier.get();
                if (observer != null) {
                    pose.observeMove(observer, resolvePlayerId(), resolveBukkitPlayer(), connection,
                            resolveWorldId(), (ServerboundMovePlayerPacket) msg);
                }
            }
            case IN_VEHICLE -> {
                PlayerPacketObserver observer = observerSupplier.get();
                if (observer != null) {
                    pose.observeVehicle(observer, resolvePlayerId(), resolveBukkitPlayer(), connection,
                            resolveWorldId(), (ServerboundMoveVehiclePacket) msg);
                }
            }
            case IN_PLAYER_INPUT -> pose.observeInput(
                    observerSupplier.get(), resolvePlayerId(), (ServerboundPlayerInputPacket) msg
            );
            case IN_CONTAINER_CLICK -> {
                ServerboundContainerClickPacket click = (ServerboundContainerClickPacket) msg;
                clickRing.record(click.containerId(), click.slotNum(), click.buttonNum(), click.stateId());
            }
        }
        return false;
    }

    private void observeTaggedOutbound(PlayerPacketObserver observer, int tag, Object pkt) {
        switch (tag) {
            case OUT_CHUNK -> emitChunkEvent(observer, ((ClientboundLevelChunkWithLightPacket) pkt).x(),
                    ((ClientboundLevelChunkWithLightPacket) pkt).z(), true);
            case OUT_FORGET -> {
                var pos = ((ClientboundForgetLevelChunkPacket) pkt).pos();
                emitChunkEvent(observer, pos.x(), pos.z(), false);
            }
            case OUT_RESPAWN -> observeWorldReset(observer, ((ClientboundRespawnPacket) pkt).commonPlayerSpawnInfo());
            case OUT_LOGIN -> observeWorldReset(observer, ((ClientboundLoginPacket) pkt).commonPlayerSpawnInfo());
            case OUT_POS -> pose.observeTeleport(observer, resolvePlayerId(), resolveBukkitPlayer(),
                    connection, resolveWorldId(), (ClientboundPlayerPositionPacket) pkt);
            case OUT_ATTRIBUTES -> observeAttributes(observer, (ClientboundUpdateAttributesPacket) pkt);
            case OUT_CONFIG -> observeConfigurationReset(observer);
        }
    }

    private boolean dispatchInteract(ServerboundInteractPacket interact) {
        Consumer<VirtualInteraction> target = routes.get(interact.entityId());
        UUID playerId = target != null ? resolvePlayerId() : null;
        if (target == null || playerId == null) return false;
        EquipmentSlot slot = interact.hand() == InteractionHand.MAIN_HAND ? EquipmentSlot.HAND : EquipmentSlot.OFF_HAND;
        return route(target, playerId, interact.entityId(), VirtualInteraction.Kind.INTERACT, slot, interact.usingSecondaryAction());
    }

    private boolean dispatchAttack(ServerboundAttackPacket attack) {
        Consumer<VirtualInteraction> target = routes.get(attack.entityId());
        UUID playerId = target != null ? resolvePlayerId() : null;
        if (target == null || playerId == null) return false;
        return route(target, playerId, attack.entityId(), VirtualInteraction.Kind.ATTACK, EquipmentSlot.HAND, pose.isSneaking());
    }

    private boolean route(Consumer<VirtualInteraction> target, UUID id, int entity, VirtualInteraction.Kind kind,
                          EquipmentSlot hand, boolean sneaking) {
        if (target instanceof VirtualInteraction.EntityRoute route) {
            Player actor = resolveBukkitPlayer();
            if (actor != null && route.accepts(id, kind, hand)) {
                route.dispatch(actor, new VirtualInteraction(id, entity, kind, hand, sneaking));
            }
        } else {
            var event = new VirtualInteraction(id, entity, kind, hand, sneaking);
            loops.executeFor(id, () -> target.accept(event));
        }
        return true;
    }

    private void emitChunkEvent(PlayerPacketObserver observer, int cx, int cz, boolean loaded) {
        UUID playerId = resolvePlayerId();
        UUID worldId = resolveWorldId();
        if (playerId == null || worldId == null) return;
        if (loaded) observer.onPlayerChunkSent(playerId, resolveBukkitPlayer(), connection, worldId, cx, cz);
        else observer.onPlayerChunkForgotten(playerId, resolveBukkitPlayer(), connection, worldId, cx, cz);
    }

    private void observeWorldReset(PlayerPacketObserver observer, CommonPlayerSpawnInfo spawnInfo) {
        UUID playerId = resolvePlayerId();
        UUID worldId = resolveWorldIdForSpawnInfo(resolveServerPlayer(), spawnInfo);
        if (worldId != null) this.lastWorldId = worldId;
        pose.reset();
        if (playerId != null && worldId != null) {
            observer.onPlayerWorldReset(playerId, resolveBukkitPlayer(), connection, worldId);
        }
    }

    private void observeConfigurationReset(PlayerPacketObserver observer) {
        this.lastWorldId = null;
        pose.reset();
        UUID playerId = resolvePlayerId();
        if (playerId != null) observer.onPlayerDisconnected(playerId);
    }

    private @Nullable ServerPlayer resolveServerPlayer() {
        if (connection == null) return null;
        PacketListener listener = connection.getPacketListener();
        return listener instanceof ServerGamePacketListenerImpl game ? game.player : null;
    }

    private @Nullable UUID resolvePlayerId() {
        UUID id = fixedPlayerId != null ? fixedPlayerId : cachedPlayerId;
        if (id != null) return id;
        ServerPlayer sp = resolveServerPlayer();
        if (sp != null) {
            id = sp.getUUID();
            this.cachedPlayerId = id;
        }
        return id;
    }

    private @Nullable Player resolveBukkitPlayer() {
        return fixedPlayer != null ? fixedPlayer : cachedPlayer;
    }

    private @Nullable UUID resolveWorldId() {
        return lastWorldId;
    }

    private @Nullable UUID resolveWorldIdForSpawnInfo(@Nullable ServerPlayer sp, CommonPlayerSpawnInfo spawnInfo) {
        if (sp == null) return lastWorldId;
        MinecraftServer server = MinecraftServer.getServer();
        ServerLevel target = server != null ? server.getLevel(spawnInfo.dimension()) : null;
        return target != null ? target.uuid : lastWorldId;
    }

    private void observeAttributes(PlayerPacketObserver observer, ClientboundUpdateAttributesPacket packet) {
        Player player = resolveBukkitPlayer();
        if (player == null || player.getEntityId() != packet.getEntityId()) return;
        for (var update : packet.getValues()) {
            if (update.attribute().equals(net.minecraft.world.entity.ai.attributes.Attributes.SCALE)) {
                observer.onScaleChanged(player);
                return;
            }
        }
    }
}
