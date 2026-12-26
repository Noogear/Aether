package com.aether.engine.protocol;

import com.aether.core.contract.ThreadContracts.NettyThreadSafe;
import com.aether.engine.internal.PlayerPacketObserver;
import net.minecraft.core.PositionAndRotation;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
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
 * Emits deduplicated 20Hz pose samples while enforcing teleport confirmation gating, Minecraft world
 * coordinate bounds, and a 3D 2-block deadband plus chunk-crossing filter for coarse position callbacks.
 */
@NettyThreadSafe
final class IngressPoseState {

    private static final double MOVE_DEADBAND_SQ = 4.0D;
    private static final double MAX_HORIZONTAL_COORD = 30_000_000.0D;
    private static final double MAX_VERTICAL_COORD = 20_000_000.0D;
    static final long TELEPORT_TIMEOUT_NANOS = 2_000_000_000L;

    private volatile double seededX = Double.NaN, seededY = Double.NaN, seededZ = Double.NaN;
    private volatile float seededYaw, seededPitch;
    private volatile boolean seededOnGround = true;

    private double lastX = Double.NaN, lastY = Double.NaN, lastZ = Double.NaN;
    private float lastYaw, lastPitch;
    private boolean lastOnGround = true;
    private byte lastInputFlags;
    private @Nullable UUID lastPublishedWorldId;
    private double lastNotifiedX = Double.NaN, lastNotifiedY = Double.NaN, lastNotifiedZ = Double.NaN;
    private int lastNotifiedCx = Integer.MIN_VALUE, lastNotifiedCz = Integer.MIN_VALUE;
    private boolean awaitingTeleport;
    private int pendingTeleportId;
    private long pendingTeleportDeadlineNanos;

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
        this.lastPublishedWorldId = null;
        this.lastNotifiedX = Double.NaN;
        this.lastNotifiedY = Double.NaN;
        this.lastNotifiedZ = Double.NaN;
        this.lastNotifiedCx = Integer.MIN_VALUE;
        this.lastNotifiedCz = Integer.MIN_VALUE;
        this.awaitingTeleport = false;
        this.pendingTeleportId = 0;
        this.pendingTeleportDeadlineNanos = 0L;
    }

    void observeTeleportConfirm(ServerboundAcceptTeleportationPacket packet) {
        observeTeleportConfirmId(packet.id());
    }

    void observeTeleportConfirmId(int teleportId) {
        if (awaitingTeleport && pendingTeleportId == teleportId) {
            this.awaitingTeleport = false;
        }
    }

    boolean isAwaitingTeleport(long nowNanos) {
        if (!awaitingTeleport) return false;
        if (nowNanos - pendingTeleportDeadlineNanos >= 0L) {
            this.awaitingTeleport = false;
            return false;
        }
        return true;
    }

    void observeInput(
            @Nullable PlayerPacketObserver observer, @Nullable UUID playerId, @Nullable Connection conn, ServerboundPlayerInputPacket packet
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
            observer.onPlayerInput(playerId, conn, next, jumpEdge);
        }
    }

    void observeMove(
            PlayerPacketObserver observer, @Nullable UUID playerId, @Nullable Player player,
            @Nullable Connection conn, @Nullable UUID worldId, ServerboundMovePlayerPacket move
    ) {
        if (isAwaitingTeleport(System.nanoTime())) return;
        hydrateFromSeedIfEmpty();
        boolean hasPos = move.hasPosition();
        double nextX = move.getX(lastX);
        double nextY = move.getY(lastY);
        double nextZ = move.getZ(lastZ);
        if (hasPos && !isValidCoord(nextX, nextY, nextZ)) return;
        float resolvedYaw = finiteOr(move.getYRot(lastYaw), this.lastYaw);
        float resolvedPitch = finiteOr(move.getXRot(lastPitch), this.lastPitch);
        boolean nextOnGround = move.isOnGround();
        if (!isValidCoord(nextX, nextY, nextZ)) {
            this.lastYaw = resolvedYaw;
            this.lastPitch = resolvedPitch;
            this.lastOnGround = nextOnGround;
            return;
        }
        if (canSkipUnchanged(observer, worldId, hasPos, nextX, nextY, nextZ, resolvedYaw, resolvedPitch, nextOnGround)) {
            return;
        }
        commitPose(nextX, nextY, nextZ, resolvedYaw, resolvedPitch, nextOnGround);
        emitChannels(observer, playerId, player, conn, worldId, hasPos, false);
    }

    void observeVehicle(
            PlayerPacketObserver observer, @Nullable UUID playerId, @Nullable Player player,
            @Nullable Connection conn, @Nullable UUID worldId, ServerboundMoveVehiclePacket vehicle
    ) {
        if (isAwaitingTeleport(System.nanoTime())) return;
        PositionAndRotation target = vehicle.movingTo();
        Vec3 pos = target.position();
        if (!isValidCoord(pos.x, pos.y, pos.z)) return;
        float resolvedYaw = finiteOr(target.yRot(), this.lastYaw);
        float resolvedPitch = finiteOr(target.xRot(), this.lastPitch);
        boolean nextOnGround = vehicle.onGround();
        if (canSkipUnchanged(observer, worldId, true, pos.x, pos.y, pos.z, resolvedYaw, resolvedPitch, nextOnGround)) {
            return;
        }
        commitPose(pos.x, pos.y, pos.z, resolvedYaw, resolvedPitch, nextOnGround);
        emitChannels(observer, playerId, player, conn, worldId, true, false);
    }

    void observeTeleport(
            PlayerPacketObserver observer, @Nullable UUID playerId, @Nullable Player player,
            @Nullable Connection conn, @Nullable UUID worldId, ClientboundPlayerPositionPacket tp
    ) {
        hydrateFromSeedIfEmpty();
        PositionMoveRotation ch = tp.change();
        Vec3 pos = ch.position();
        Set<Relative> rel = tp.relatives();
        double nextX = resolveAxis(lastX, pos.x, rel.contains(Relative.X), fallbackCoord(seededX));
        double nextY = resolveAxis(lastY, pos.y, rel.contains(Relative.Y), fallbackCoord(seededY));
        double nextZ = resolveAxis(lastZ, pos.z, rel.contains(Relative.Z), fallbackCoord(seededZ));
        if (!isValidCoord(nextX, nextY, nextZ)) return;
        float nextYaw = rel.contains(Relative.Y_ROT) ? lastYaw + ch.yRot() : ch.yRot();
        float nextPitch = rel.contains(Relative.X_ROT) ? lastPitch + ch.xRot() : ch.xRot();
        commitPose(nextX, nextY, nextZ, finiteOr(nextYaw, lastYaw), finiteOr(nextPitch, lastPitch), lastOnGround);
        armTeleportGate(tp.id(), System.nanoTime());
        emitChannels(observer, playerId, player, conn, worldId, true, true);
    }

    private void emitChannels(
            PlayerPacketObserver observer, @Nullable UUID playerId, @Nullable Player player,
            @Nullable Connection conn, @Nullable UUID worldId, boolean hasPos, boolean forceCoarse
    ) {
        if (playerId == null || worldId == null) return;
        this.lastPublishedWorldId = worldId;
        boolean emitCoarse = shouldEmitCoarse(observer, hasPos, forceCoarse);
        observer.onPlayerPose(
                playerId, player, conn, worldId, lastX, lastY, lastZ, lastYaw, lastPitch, lastOnGround,
                hasPos, emitCoarse
        );
    }

    private boolean shouldEmitCoarse(PlayerPacketObserver observer, boolean hasPos, boolean forceCoarse) {
        if (!hasPos || !observer.tracksCoarsePosition()) return false;
        int cx = ((int) Math.floor(lastX)) >> 4;
        int cz = ((int) Math.floor(lastZ)) >> 4;
        if (!forceCoarse && withinMoveDeadband(lastX, lastY, lastZ, cx, cz)) return false;
        this.lastNotifiedX = lastX;
        this.lastNotifiedY = lastY;
        this.lastNotifiedZ = lastZ;
        this.lastNotifiedCx = cx;
        this.lastNotifiedCz = cz;
        return true;
    }

    private void commitPose(double x, double y, double z, float yaw, float pitch, boolean onGround) {
        this.lastX = x;
        this.lastY = y;
        this.lastZ = z;
        this.lastYaw = yaw;
        this.lastPitch = pitch;
        this.lastOnGround = onGround;
    }

    void armTeleportGate(int teleportId, long nowNanos) {
        this.awaitingTeleport = true;
        this.pendingTeleportId = teleportId;
        this.pendingTeleportDeadlineNanos = nowNanos + TELEPORT_TIMEOUT_NANOS;
    }

    private boolean canSkipUnchanged(
            PlayerPacketObserver observer, @Nullable UUID worldId, boolean hasPos,
            double x, double y, double z, float yaw, float pitch, boolean onGround
    ) {
        if (worldId == null || !worldId.equals(lastPublishedWorldId)) return false;
        if (hasPos && Double.isNaN(lastNotifiedX) && observer.tracksCoarsePosition()) return false;
        return matchesLastPose(x, y, z, yaw, pitch, onGround);
    }

    private boolean matchesLastPose(double x, double y, double z, float yaw, float pitch, boolean onGround) {
        return x == lastX && y == lastY && z == lastZ
                && yaw == lastYaw && pitch == lastPitch && onGround == lastOnGround;
    }

    private static float finiteOr(float candidate, float fallback) {
        return Float.isFinite(candidate) ? candidate : fallback;
    }

    private static double fallbackCoord(double seeded) {
        return Double.isNaN(seeded) ? 0.0D : seeded;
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

    private boolean withinMoveDeadband(double x, double y, double z, int cx, int cz) {
        if (Double.isNaN(lastNotifiedX) || cx != lastNotifiedCx || cz != lastNotifiedCz) return false;
        double dx = x - lastNotifiedX;
        double dy = y - lastNotifiedY;
        double dz = z - lastNotifiedZ;
        return dx * dx + dy * dy + dz * dz < MOVE_DEADBAND_SQ;
    }

    private static boolean isValidCoord(double x, double y, double z) {
        return Double.isFinite(x) && Double.isFinite(y) && Double.isFinite(z)
                && Math.abs(x) <= MAX_HORIZONTAL_COORD
                && Math.abs(y) <= MAX_VERTICAL_COORD
                && Math.abs(z) <= MAX_HORIZONTAL_COORD;
    }

    private static double resolveAxis(double cached, double value, boolean relative, double fallback) {
        return !relative ? value : (Double.isNaN(cached) ? fallback : cached) + value;
    }
}
