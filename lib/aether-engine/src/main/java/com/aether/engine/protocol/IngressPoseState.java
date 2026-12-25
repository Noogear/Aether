package com.aether.engine.protocol;

import com.aether.core.contract.ThreadContracts.NettyThreadSafe;
import com.aether.engine.internal.PlayerPacketObserver;
import net.minecraft.core.PositionAndRotation;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.network.protocol.game.ServerboundPlayerInputPacket;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.phys.Vec3;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Set;
import java.util.UUID;

/**
 * Netty-thread-confined dual-channel position &amp; pose tracker owned by {@link ProtocolDuplexHandler}.
 * Emits unfiltered 20Hz pose samples ({@code onPlayerPose}) while preserving the 2-block deadband
 * and chunk-crossing filter for coarse visibility callbacks ({@code onPlayerPosition}).
 */
@NettyThreadSafe
final class IngressPoseState {

    private static final double MOVE_DEADBAND_SQ = 4.0D;

    private volatile double seededX = Double.NaN, seededY = Double.NaN, seededZ = Double.NaN;
    private volatile float seededYaw, seededPitch;
    private volatile boolean seededOnGround = true;

    private double lastX = Double.NaN, lastY = Double.NaN, lastZ = Double.NaN;
    private float lastYaw, lastPitch;
    private boolean lastOnGround = true;
    private byte lastInputFlags;
    private double lastNotifiedX = Double.NaN, lastNotifiedZ = Double.NaN;
    private int lastNotifiedCx = Integer.MIN_VALUE, lastNotifiedCz = Integer.MIN_VALUE;

    boolean isSneaking() {
        return (lastInputFlags & PlayerPacketObserver.INPUT_SHIFT) != 0;
    }

    void seedFromEntityThread(double x, double y, double z, float yaw, float pitch, boolean onGround) {
        this.seededX = x;
        this.seededY = y;
        this.seededZ = z;
        this.seededYaw = yaw;
        this.seededPitch = pitch;
        this.seededOnGround = onGround;
    }

    void reset() {
        this.lastX = Double.NaN;
        this.lastY = Double.NaN;
        this.lastZ = Double.NaN;
        this.lastInputFlags = 0;
        this.lastNotifiedX = Double.NaN;
        this.lastNotifiedZ = Double.NaN;
        this.lastNotifiedCx = Integer.MIN_VALUE;
        this.lastNotifiedCz = Integer.MIN_VALUE;
    }

    void observeInput(
            @Nullable PlayerPacketObserver observer, @Nullable UUID playerId, ServerboundPlayerInputPacket packet
    ) {
        Input in = packet.input();
        byte next = (byte) ((in.forward() ? PlayerPacketObserver.INPUT_FORWARD : 0)
                | (in.backward() ? PlayerPacketObserver.INPUT_BACKWARD : 0)
                | (in.left() ? PlayerPacketObserver.INPUT_LEFT : 0)
                | (in.right() ? PlayerPacketObserver.INPUT_RIGHT : 0)
                | (in.jump() ? PlayerPacketObserver.INPUT_JUMP : 0)
                | (in.shift() ? PlayerPacketObserver.INPUT_SHIFT : 0)
                | (in.sprint() ? PlayerPacketObserver.INPUT_SPRINT : 0));
        if (next == this.lastInputFlags) return;
        boolean jumpEdge = ((next & PlayerPacketObserver.INPUT_JUMP) != 0)
                && ((this.lastInputFlags & PlayerPacketObserver.INPUT_JUMP) == 0);
        this.lastInputFlags = next;
        if (observer != null && playerId != null) {
            observer.onPlayerInput(playerId, next, jumpEdge);
        }
    }

    void observeMove(
            PlayerPacketObserver observer, @Nullable UUID playerId, @Nullable Player player,
            @Nullable Connection conn, @Nullable UUID worldId, ServerboundMovePlayerPacket move
    ) {
        hydrateFromSeedIfEmpty();
        double nextX = move.hasPosition() ? move.getX(lastX) : lastX;
        double nextY = move.hasPosition() ? move.getY(lastY) : lastY;
        double nextZ = move.hasPosition() ? move.getZ(lastZ) : lastZ;
        float nextYaw = move.hasRotation() ? move.getYRot(lastYaw) : lastYaw;
        float nextPitch = move.hasRotation() ? move.getXRot(lastPitch) : lastPitch;
        boolean nextOnGround = move.isOnGround();
        if (Float.isFinite(nextYaw)) this.lastYaw = nextYaw;
        if (Float.isFinite(nextPitch)) this.lastPitch = nextPitch;
        this.lastOnGround = nextOnGround;
        if (!Double.isFinite(nextX) || !Double.isFinite(nextY) || !Double.isFinite(nextZ)) return;
        this.lastX = nextX;
        this.lastY = nextY;
        this.lastZ = nextZ;
        emitChannels(observer, playerId, player, conn, worldId, move.hasPosition(), false);
    }

    void observeVehicle(
            PlayerPacketObserver observer, @Nullable UUID playerId, @Nullable Player player,
            @Nullable Connection conn, @Nullable UUID worldId, ServerboundMoveVehiclePacket vehicle
    ) {
        PositionAndRotation target = vehicle.movingTo();
        Vec3 pos = target.position();
        if (!Double.isFinite(pos.x) || !Double.isFinite(pos.y) || !Double.isFinite(pos.z)) return;
        this.lastX = pos.x;
        this.lastY = pos.y;
        this.lastZ = pos.z;
        if (Float.isFinite(target.yRot())) this.lastYaw = target.yRot();
        if (Float.isFinite(target.xRot())) this.lastPitch = target.xRot();
        this.lastOnGround = vehicle.onGround();
        emitChannels(observer, playerId, player, conn, worldId, true, false);
    }

    void observeTeleport(
            PlayerPacketObserver observer, @Nullable UUID playerId, @Nullable Player player,
            @Nullable Connection conn, @Nullable UUID worldId, ClientboundPlayerPositionPacket tp
    ) {
        PositionMoveRotation ch = tp.change();
        Vec3 pos = ch.position();
        Set<Relative> rel = tp.relatives();
        double fbX = Double.isNaN(seededX) ? 0.0D : seededX;
        double fbY = Double.isNaN(seededY) ? 0.0D : seededY;
        double fbZ = Double.isNaN(seededZ) ? 0.0D : seededZ;
        double nextX = resolveAxis(lastX, pos.x, rel.contains(Relative.X), fbX);
        double nextY = resolveAxis(lastY, pos.y, rel.contains(Relative.Y), fbY);
        double nextZ = resolveAxis(lastZ, pos.z, rel.contains(Relative.Z), fbZ);
        if (!Double.isFinite(nextX) || !Double.isFinite(nextY) || !Double.isFinite(nextZ)) return;
        float nextYaw = rel.contains(Relative.Y_ROT) ? lastYaw + ch.yRot() : ch.yRot();
        float nextPitch = rel.contains(Relative.X_ROT) ? lastPitch + ch.xRot() : ch.xRot();
        this.lastX = nextX;
        this.lastY = nextY;
        this.lastZ = nextZ;
        if (Float.isFinite(nextYaw)) this.lastYaw = nextYaw;
        if (Float.isFinite(nextPitch)) this.lastPitch = nextPitch;
        emitChannels(observer, playerId, player, conn, worldId, true, true);
    }

    private void emitChannels(
            PlayerPacketObserver observer, @Nullable UUID playerId, @Nullable Player player,
            @Nullable Connection conn, @Nullable UUID worldId, boolean hasPos, boolean forceCoarse
    ) {
        if (playerId == null || worldId == null) return;
        observer.onPlayerPose(playerId, player, conn, worldId, lastX, lastY, lastZ, lastYaw, lastPitch, lastOnGround);
        if (!hasPos) return;
        int cx = ((int) Math.floor(lastX)) >> 4, cz = ((int) Math.floor(lastZ)) >> 4;
        if (!forceCoarse && withinMoveDeadband(lastX, lastZ, cx, cz)) return;
        this.lastNotifiedX = lastX;
        this.lastNotifiedZ = lastZ;
        this.lastNotifiedCx = cx;
        this.lastNotifiedCz = cz;
        observer.onPlayerPosition(playerId, player, conn, worldId, lastX, lastY, lastZ);
    }

    private void hydrateFromSeedIfEmpty() {
        if (!Double.isNaN(lastX) || Double.isNaN(seededX)) return;
        this.lastX = seededX;
        this.lastY = seededY;
        this.lastZ = seededZ;
        this.lastYaw = seededYaw;
        this.lastPitch = seededPitch;
        this.lastOnGround = seededOnGround;
    }

    private boolean withinMoveDeadband(double x, double z, int cx, int cz) {
        if (Double.isNaN(lastNotifiedX) || cx != lastNotifiedCx || cz != lastNotifiedCz) return false;
        double dx = x - lastNotifiedX, dz = z - lastNotifiedZ;
        return dx * dx + dz * dz < MOVE_DEADBAND_SQ;
    }

    private static double resolveAxis(double cached, double value, boolean relative, double fallback) {
        return !relative ? value : (Double.isNaN(cached) ? fallback : cached) + value;
    }
}
