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
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.CommonPlayerSpawnInfo;
import net.minecraft.network.protocol.game.ServerboundAttackPacket;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.phys.Vec3;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;
import org.jspecify.annotations.Nullable;

import java.util.Set;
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

    private static final double MOVE_DEADBAND_SQ = 4.0D;

    private final ShardedEventLoopGroup loops;
    private final ConcurrentChainedInt2ObjectHashTable<Consumer<VirtualInteraction>> routes;
    private final Supplier<@Nullable PlayerPacketObserver> observerSupplier;
    private final @Nullable Connection connection;
    private final @Nullable UUID fixedPlayerId;
    private final @Nullable Player fixedPlayer;
    private final ContainerClickRing clickRing = new ContainerClickRing();
    private volatile @Nullable UUID cachedPlayerId;
    private volatile @Nullable Player cachedPlayer;
    private volatile @Nullable UUID lastWorldId;
    private volatile double seededX = Double.NaN, seededY = Double.NaN, seededZ = Double.NaN;
    private double lastX = Double.NaN, lastY = Double.NaN, lastZ = Double.NaN;
    private double lastNotifiedX = Double.NaN, lastNotifiedZ = Double.NaN;
    private int lastNotifiedCx = Integer.MIN_VALUE, lastNotifiedCz = Integer.MIN_VALUE;

    IngressDuplexHandler(
            ShardedEventLoopGroup loops,
            ConcurrentChainedInt2ObjectHashTable<Consumer<VirtualInteraction>> routes,
            Supplier<@Nullable PlayerPacketObserver> observerSupplier,
            @Nullable Connection connection, @Nullable UUID fixedPlayerId,
            @Nullable Player fixedPlayer, @Nullable UUID initialWorldId
    ) {
        this.loops = loops; this.routes = routes; this.observerSupplier = observerSupplier;
        this.connection = connection; this.fixedPlayerId = fixedPlayerId; this.fixedPlayer = fixedPlayer;
        this.cachedPlayerId = fixedPlayerId; this.cachedPlayer = fixedPlayer; this.lastWorldId = initialWorldId;
    }

    /** Seeds immutable/snapshot player identity from the owning entity tick thread (Folia-safe for Netty reads). */
    void seedFromEntityThread(UUID playerId, Player player, UUID worldId, double x, double y, double z) {
        this.cachedPlayerId = playerId;
        this.cachedPlayer = player;
        this.lastWorldId = worldId;
        this.seededX = x;
        this.seededY = y;
        this.seededZ = z;
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
        ctx.channel().attr(ContainerClickRing.CHANNEL_KEY).set(clickRing);
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        int tag = PacketTags.INBOUND.get(msg.getClass());
        if (tag == IN_PASS) { super.channelRead(ctx, msg); return; }
        if (handleTaggedInbound(tag, msg)) return;
        super.channelRead(ctx, msg);
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
        super.write(ctx, msg, promise);
        int tag = PacketTags.OUTBOUND.get(msg.getClass());
        if (tag == OUT_PASS) return;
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
                ServerboundMovePlayerPacket move = (ServerboundMovePlayerPacket) msg;
                if (observer != null && move.hasPosition()) {
                    observePosition(observer, move.getX(lastX), move.getY(lastY), move.getZ(lastZ), false);
                }
            }
            case IN_VEHICLE -> {
                PlayerPacketObserver observer = observerSupplier.get();
                if (observer != null) {
                    Vec3 pos = ((ServerboundMoveVehiclePacket) msg).movingTo().position();
                    observePosition(observer, pos.x, pos.y, pos.z, false);
                }
            }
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
            case OUT_POS -> observeTeleport(observer, (ClientboundPlayerPositionPacket) pkt);
            case OUT_CONFIG -> observeConfigurationReset(observer);
        }
    }

    private boolean dispatchInteract(ServerboundInteractPacket interact) {
        Consumer<VirtualInteraction> target = routes.get(interact.entityId());
        UUID playerId = target != null ? resolvePlayerId() : null;
        if (target == null || playerId == null) return false;
        EquipmentSlot slot = interact.hand() == InteractionHand.MAIN_HAND ? EquipmentSlot.HAND : EquipmentSlot.OFF_HAND;
        VirtualInteraction event = new VirtualInteraction(
                playerId, interact.entityId(), VirtualInteraction.Kind.INTERACT, slot, interact.usingSecondaryAction()
        );
        loops.executeFor(playerId, () -> target.accept(event));
        return true;
    }

    private boolean dispatchAttack(ServerboundAttackPacket attack) {
        Consumer<VirtualInteraction> target = routes.get(attack.entityId());
        UUID playerId = target != null ? resolvePlayerId() : null;
        if (target == null || playerId == null) return false;
        VirtualInteraction event = new VirtualInteraction(
                playerId, attack.entityId(), VirtualInteraction.Kind.ATTACK, EquipmentSlot.HAND, false
        );
        loops.executeFor(playerId, () -> target.accept(event));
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
        resetCachedCoords();
        if (playerId != null && worldId != null) {
            observer.onPlayerWorldReset(playerId, resolveBukkitPlayer(), connection, worldId);
        }
    }

    private void observeConfigurationReset(PlayerPacketObserver observer) {
        this.lastWorldId = null;
        resetCachedCoords();
        UUID playerId = resolvePlayerId();
        if (playerId != null) observer.onPlayerDisconnected(playerId);
    }

    private void resetCachedCoords() {
        this.lastX = Double.NaN; this.lastY = Double.NaN; this.lastZ = Double.NaN;
        this.lastNotifiedX = Double.NaN; this.lastNotifiedZ = Double.NaN;
        this.lastNotifiedCx = Integer.MIN_VALUE; this.lastNotifiedCz = Integer.MIN_VALUE;
    }

    private void observeTeleport(PlayerPacketObserver observer, ClientboundPlayerPositionPacket tp) {
        Vec3 pos = tp.change().position();
        Set<Relative> rel = tp.relatives();
        double fbX = Double.isNaN(seededX) ? 0.0D : seededX;
        double fbY = Double.isNaN(seededY) ? 0.0D : seededY;
        double fbZ = Double.isNaN(seededZ) ? 0.0D : seededZ;
        double nextX = resolveTeleportAxis(lastX, pos.x, rel.contains(Relative.X), fbX);
        double nextY = resolveTeleportAxis(lastY, pos.y, rel.contains(Relative.Y), fbY);
        double nextZ = resolveTeleportAxis(lastZ, pos.z, rel.contains(Relative.Z), fbZ);
        observePosition(observer, nextX, nextY, nextZ, true);
    }

    private static double resolveTeleportAxis(double cached, double value, boolean relative, double fallback) {
        if (!relative) return value;
        return (Double.isNaN(cached) ? fallback : cached) + value;
    }

    private void observePosition(PlayerPacketObserver observer, double x, double y, double z, boolean forceImmediate) {
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) return;
        this.lastX = x; this.lastY = y; this.lastZ = z;
        int cx = ((int) Math.floor(x)) >> 4, cz = ((int) Math.floor(z)) >> 4;
        if (!forceImmediate && withinMoveDeadband(x, z, cx, cz)) return;
        UUID playerId = resolvePlayerId(), worldId = resolveWorldId();
        if (playerId == null || worldId == null) return;
        this.lastNotifiedX = x; this.lastNotifiedZ = z; this.lastNotifiedCx = cx; this.lastNotifiedCz = cz;
        observer.onPlayerPosition(playerId, resolveBukkitPlayer(), connection, worldId, x, y, z);
    }

    private boolean withinMoveDeadband(double x, double z, int cx, int cz) {
        if (Double.isNaN(lastNotifiedX) || cx != lastNotifiedCx || cz != lastNotifiedCz) return false;
        double dx = x - lastNotifiedX, dz = z - lastNotifiedZ;
        return dx * dx + dz * dz < MOVE_DEADBAND_SQ;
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
}
