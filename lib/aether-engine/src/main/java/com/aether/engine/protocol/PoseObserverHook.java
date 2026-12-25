package com.aether.engine.protocol;

import com.aether.core.contract.ThreadContracts.NettyThreadSafe;
import com.aether.engine.internal.PlayerPacketObserver;
import com.aether.engine.internal.SessionInternalAccess;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketListener;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ClientboundStartConfigurationPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import net.minecraft.network.protocol.game.CommonPlayerSpawnInfo;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.network.protocol.game.ServerboundPlayerInputPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.ai.attributes.Attributes;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.function.Supplier;

/**
 * Orthogonal inbound/outbound hook observing movement, vehicle motion, inputs, teleports,
 * dimension resets, configuration phase transitions, and entity scale updates.
 */
@NettyThreadSafe
final class PoseObserverHook {

    private final SessionInternalAccess sessions;
    private final Supplier<@Nullable PlayerPacketObserver> observerSupplier;
    private final PacketHook inboundHook = new InboundHook();
    private final PacketHook outboundHook = new OutboundHook();

    PoseObserverHook(SessionInternalAccess sessions, Supplier<@Nullable PlayerPacketObserver> observerSupplier) {
        this.sessions = sessions;
        this.observerSupplier = observerSupplier;
    }

    PacketHook inbound() {
        return inboundHook;
    }

    PacketHook outbound() {
        return outboundHook;
    }

    private final class InboundHook implements PacketHook {
        @Override public Phase phase() { return Phase.INBOUND; }

        @Override
        public void handle(PacketContext ctx) {
            Object pkt = ctx.packet();
            if (pkt instanceof ServerboundMovePlayerPacket move) {
                PlayerPacketObserver obs = observerSupplier.get();
                if (obs != null) {
                    ctx.pose().observeMove(obs, ctx.playerId(), ctx.bukkitPlayer(), ctx.connection(), ctx.worldId(), move);
                }
            } else if (pkt instanceof ServerboundMoveVehiclePacket vehicle) {
                PlayerPacketObserver obs = observerSupplier.get();
                if (obs != null) {
                    ctx.pose().observeVehicle(obs, ctx.playerId(), ctx.bukkitPlayer(), ctx.connection(), ctx.worldId(), vehicle);
                }
            } else if (pkt instanceof ServerboundPlayerInputPacket input) {
                ctx.pose().observeInput(observerSupplier.get(), ctx.playerId(), input);
            }
        }
    }

    private final class OutboundHook implements PacketHook {
        @Override public Phase phase() { return Phase.OUTBOUND_OBSERVE; }

        @Override
        public void handle(PacketContext ctx) {
            PlayerPacketObserver obs = observerSupplier.get();
            if (obs == null) {
                return;
            }
            Object pkt = ctx.packet();
            if (pkt instanceof ClientboundPlayerPositionPacket tp) {
                ctx.pose().observeTeleport(obs, ctx.playerId(), ctx.bukkitPlayer(), ctx.connection(), ctx.worldId(), tp);
            } else if (pkt instanceof ClientboundRespawnPacket respawn) {
                observeWorldReset(ctx, obs, respawn.commonPlayerSpawnInfo());
            } else if (pkt instanceof ClientboundLoginPacket login) {
                observeWorldReset(ctx, obs, login.commonPlayerSpawnInfo());
            } else if (pkt instanceof ClientboundStartConfigurationPacket) {
                observeConfigurationReset(ctx, obs);
            } else if (pkt instanceof ClientboundUpdateAttributesPacket attrs) {
                observeAttributes(ctx, obs, attrs);
            }
        }
    }

    private void observeWorldReset(PacketContext ctx, PlayerPacketObserver obs, CommonPlayerSpawnInfo spawnInfo) {
        UUID playerId = ctx.playerId();
        UUID worldId = resolveWorldIdForSpawnInfo(ctx, spawnInfo);
        if (worldId != null) {
            ctx.setWorldId(worldId);
        }
        ctx.pose().reset();
        if (playerId != null && worldId != null) {
            sessions.resetWorldChunks(playerId, worldId);
            obs.onPlayerWorldReset(playerId, ctx.bukkitPlayer(), ctx.connection(), worldId);
        }
    }

    private void observeConfigurationReset(PacketContext ctx, PlayerPacketObserver obs) {
        ctx.setWorldId(null);
        ctx.pose().reset();
        UUID playerId = ctx.playerId();
        if (playerId != null) {
            sessions.setPhase(playerId, SessionInternalAccess.PHASE_CONFIGURATION);
            obs.onPlayerDisconnected(playerId);
        }
    }

    private static void observeAttributes(
            PacketContext ctx, PlayerPacketObserver obs, ClientboundUpdateAttributesPacket packet
    ) {
        Player player = ctx.bukkitPlayer();
        if (player == null || player.getEntityId() != packet.getEntityId()) {
            return;
        }
        for (var update : packet.getValues()) {
            if (update.attribute().equals(Attributes.SCALE)) {
                obs.onScaleChanged(player);
                return;
            }
        }
    }

    private static @Nullable UUID resolveWorldIdForSpawnInfo(PacketContext ctx, CommonPlayerSpawnInfo spawnInfo) {
        Connection conn = ctx.connection();
        ServerPlayer sp = null;
        if (conn != null) {
            PacketListener listener = conn.getPacketListener();
            if (listener instanceof ServerGamePacketListenerImpl game) {
                sp = game.player;
            }
        }
        if (sp == null) {
            return ctx.worldId();
        }
        MinecraftServer server = MinecraftServer.getServer();
        ServerLevel target = server != null ? server.getLevel(spawnInfo.dimension()) : null;
        return target != null ? target.uuid : ctx.worldId();
    }
}
