package com.aether.pets.app.navigation;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ZeroAlloc;
import com.aether.core.math.FastTrig;
import com.aether.engine.spatial.BoundedAStar3D;
import com.aether.engine.spatial.FlightSpace;
import com.aether.engine.spatial.ObstacleAvoidance;
import com.aether.engine.spatial.SpringMover;
import com.aether.pets.app.config.PetsRuntimeConfig;
import org.jspecify.annotations.Nullable;

/**
 * Per-pet hot-path flight navigator coordinating comfort-hover hysteresis, yaw-deadzone shoulder
 * following, voxel passability avoidance, and bounded 3D A* pathing.
 */
@HotPath
public final class PetNavigator {
    private static final long IDLE_SAMPLE_GRACE = 180L;

    /** Reusable primitive step output carrier filled on every flight simulation tick. */
    public static final class NavStepResult {
        public double renderX, renderY, renderZ;
        public double physicsX, physicsY, physicsZ;
        public float bodyYaw, pitch, headYaw;
        public boolean teleported;
    }

    private @Nullable FlightSpace voxels;
    private final BoundedAStar3D search;
    private int idleTicks;
    private boolean resting;
    private double restX, restY, restZ;
    private float restYaw;
    private double probeX, probeY, probeZ;
    private boolean wide;
    private boolean resampleNeeded;
    private int teleportFails;
    private long expires;

    public void publish(FlightSpace sample, long tick) {
        if (sample.request().revision() + 20 <= tick) return;
        if (voxels != null && sample.request().revision() <= voxels.request().revision()) return;
        voxels = sample;
        resting = false;
        expires = sample.request().revision() + 20;
    }

    public FlightSpace.@Nullable Request sample(long tick, java.util.UUID world, double width, double height) {
        int x = (int) Math.floor(probeX), y = (int) Math.floor(probeY), z = (int) Math.floor(probeZ);
        boolean needWide = wide || spring.velocityLengthSq() > 4.0D || moveCfg.spring().maxSpeed() > 12.0D;
        if (!resampleNeeded && voxels != null) {
            var s = voxels.request();
            boolean same = x == s.x() && y == s.y() && z == s.z() && (!needWide || s.radius() == 3) && s.world().equals(world);
            if (same && (tick < expires || (isIdle() && tick < expires + IDLE_SAMPLE_GRACE))) return null;
        }
        resampleNeeded = false;
        return new FlightSpace.Request(world, x, y, z, needWide ? 3 : 1, width, height, tick);
    }

    private final PetsRuntimeConfig.MovementConfig moveCfg;
    private final SpringMover spring;
    private final double[] steerScratch = new double[3];
    private final double[] targetScratch = new double[3];
    private final double[] renderScratch = new double[3];
    private final double[] pathScratch = new double[BoundedAStar3D.DEFAULT_MAX_NODES * 3];

    private boolean shoulderFollow;
    private double lockedYaw;
    private double lastAnchorX;
    private double lastAnchorZ;
    private boolean anchorInit;
    private int pathCount;
    private int pathIndex;
    private int stallTicks;

    public PetNavigator(
            double startX, double startY, double startZ,
            PetsRuntimeConfig.MovementConfig moveCfg,
            boolean shoulderFollow,
            BoundedAStar3D search
    ) {
        this.moveCfg = moveCfg;
        this.search = search;
        this.spring = new SpringMover(
                startX, startY, startZ,
                moveCfg.spring().stiffness(), moveCfg.spring().damping(), moveCfg.spring().maxSpeed(),
                moveCfg.bobbing().amplitude(), moveCfg.bobbing().frequency()
        );
        this.shoulderFollow = shoulderFollow;
    }

    public boolean isShoulderFollow() { return shoulderFollow; }
    public double physicsX() { return spring.x(); }
    public double physicsY() { return spring.y(); }
    public double physicsZ() { return spring.z(); }

    /** Returns {@code true} when the pet's spring velocity is effectively settled. */
    @ZeroAlloc
    public boolean isIdle() {
        return idleTicks >= moveCfg.idleDelayTicks() && spring.velocityLengthSq() < 1.0e-4D;
    }

    public void setShoulderFollow(boolean shoulderFollow) {
        resting = false;
        this.shoulderFollow = shoulderFollow;
        this.pathCount = 0;
        this.pathIndex = 0;
        this.stallTicks = 0;
    }

    /** Snaps pet physics and yaw trackers immediately to a new world coordinate. */
    @ZeroAlloc
    public void snapTo(double x, double y, double z, float yaw, float pitch) {
        resting = false;
        idleTicks = 0;
        spring.snapTo(x, y, z, yaw, pitch);
        lockedYaw = yaw;
        lastAnchorX = x;
        lastAnchorZ = z;
        anchorInit = true;
        pathCount = 0;
        pathIndex = 0;
        stallTicks = 0;
    }

    /** Returns false only when an unchanged hover can be interpolated without advancing physics. */
    @ZeroAlloc
    public boolean step(
            long tick, int phaseSeed, int idleInterval,
            double ownerX, double anchorY, double ownerZ, float ownerYaw, boolean suppressBobbing,
            double offX, double offY, double offZ, NavStepResult out
    ) {
        out.teleported = false;
        if (resting && idleInterval > 1 && !suppressBobbing && spring.bobbingFactor() == 1 && tick < expires + IDLE_SAMPLE_GRACE
                && unchanged(ownerX, anchorY, ownerZ, ownerYaw)) {
            if ((tick + (phaseSeed >>> 3)) % idleInterval != 0) return false;
        } else {
            stepFlight(tick, ownerX, anchorY, ownerZ, ownerYaw, idleInterval, out);
        }
        spring.computeRenderPosition(tick, phaseSeed, offX, offY, offZ, suppressBobbing, renderScratch);
        writeResult(out);
        return true;
    }

    private boolean unchanged(double x, double y, double z, float yaw) {
        return x == restX && y == restY && z == restZ && yaw == restYaw;
    }

    /** Holds the physics anchor stationary while applying local action lunge/recoil offsets. */
    @ZeroAlloc
    public void stepFrozen(double offX, double offY, double offZ, NavStepResult out) {
        resting = false;
        renderScratch[0] = spring.x() + offX;
        renderScratch[1] = spring.y() + offY;
        renderScratch[2] = spring.z() + offZ;
        writeResult(out);
        out.teleported = false;
    }

    private void stepFlight(
            long tick, double ownerX, double anchorY, double ownerZ,
            float ownerYaw, int idleInterval, NavStepResult out
    ) {
        resting = false;
        if (!anchorInit) snapTo(ownerX, anchorY, ownerZ, ownerYaw, 0.0F);
        updateLockedYaw(ownerX, ownerZ, ownerYaw);
        double dx = ownerX - spring.x();
        double dy = anchorY - spring.y();
        double dz = ownerZ - spring.z();
        double distSq = dx * dx + dy * dy + dz * dz;
        double tpDist = moveCfg.teleportDistance();
        if (voxels != null && tick >= expires && !isIdle()) voxels = null;
        if (distSq > tpDist * tpDist) {
            if (tick >= expires) voxels = null;
            teleportNearOwner(ownerX, anchorY, ownerZ, ownerYaw, out);
        } else {
            probeX = spring.x();
            probeY = spring.y();
            probeZ = spring.z();
            if (voxels == null) return;
            float yaw = spring.yaw(), pitch = spring.pitch();
            stepSteering(ownerX, anchorY, ownerZ, dx * dx + dz * dz);
            if (idleInterval > 1 && canRest(yaw, pitch)) {
                resting = true;
                restX = ownerX;
                restY = anchorY;
                restZ = ownerZ;
                restYaw = ownerYaw;
            }
        }
    }

    private boolean canRest(float yaw, float pitch) {
        return idleTicks >= moveCfg.idleDelayTicks() && spring.velocityLengthSq() == 0
                && spring.yaw() == yaw && spring.pitch() == pitch
                && !resampleNeeded && !routing() && stallTicks == 0 && !wide && teleportFails == 0;
    }

    private void teleportNearOwner(double ownerX, double anchorY, double ownerZ, float ownerYaw, NavStepResult out) {
        probeX = ownerX;
        probeY = anchorY;
        probeZ = ownerZ;
        wide = true;
        if (voxels == null || voxels.request().radius() != 3) return;
        var sample = voxels.request();
        int ox = (int) Math.floor(ownerX), oy = (int) Math.floor(anchorY), oz = (int) Math.floor(ownerZ);
        if (Math.abs(sample.x() - ox) > 1 || Math.abs(sample.y() - oy) > 1 || Math.abs(sample.z() - oz) > 1) return;
        if (!ObstacleAvoidance.findSafeSpiralPoint(voxels, ownerX, anchorY, ownerZ, targetScratch)) {
            if (++teleportFails < 6) return;
            targetScratch[0] = ownerX;
            targetScratch[1] = anchorY;
            targetScratch[2] = ownerZ;
        }
        wide = false;
        teleportFails = 0;
        spring.snapTo(targetScratch[0], targetScratch[1], targetScratch[2], ownerYaw, 0.0F);
        pathCount = 0;
        pathIndex = 0;
        stallTicks = 0;
        out.teleported = true;
    }

    private void stepSteering(double ownerX, double anchorY, double ownerZ, double distSq) {
        computeFlightTarget(ownerX, anchorY, ownerZ, distSq);
        invalidatePathIfShifted(distSq);
        double tx = targetScratch[0];
        double ty = targetScratch[1];
        double tz = targetScratch[2];
        if (pathIndex < pathCount) {
            int base = pathIndex * 3;
            tx = pathScratch[base];
            ty = pathScratch[base + 1];
            tz = pathScratch[base + 2];
            double wx = tx - spring.x();
            double wy = ty - spring.y();
            double wz = tz - spring.z();
            if (wx * wx + wy * wy + wz * wz < 0.36D) {
                pathIndex++;
            }
        }
        ObstacleAvoidance.computeAvoidanceForce(
                voxels, spring.x(), spring.y(), spring.z(), 0.55D, moveCfg.avoidanceStrength(), steerScratch
        );
        float desiredYaw = SpringMover.computeYawTo(spring.x(), spring.z(), ownerX, ownerZ, spring.yaw());
        float desiredPitch = SpringMover.computePitchTo(spring.x(), spring.y(), spring.z(), ownerX, anchorY, ownerZ);
        spring.step(tx, ty, tz, steerScratch[0], steerScratch[1], steerScratch[2], desiredYaw, desiredPitch);
        if (!voxels.contains(spring.x(), spring.y(), spring.z())) {
            resampleNeeded = true;
        } else if (!voxels.clear(probeX, probeY, probeZ, spring.x(), spring.y(), spring.z())) {
            spring.snapTo(probeX, probeY, probeZ, desiredYaw, desiredPitch);
        }
        idleTicks = spring.velocityLengthSq() < 1.0e-4D ? idleTicks + 1 : 0;
        updateStallPathing(targetScratch[0], targetScratch[1], targetScratch[2]);
    }

    private void invalidatePathIfShifted(double distSq) {
        if (pathCount <= pathIndex) return;
        int end = (pathCount - 1) * 3;
        double dx = pathScratch[end] - targetScratch[0];
        double dy = pathScratch[end + 1] - targetScratch[1];
        double dz = pathScratch[end + 2] - targetScratch[2];
        if (distSq <= 2.25D || dx * dx + dy * dy + dz * dz > 16.0D) {
            pathCount = 0;
            pathIndex = 0;
        }
    }

    private void writeResult(NavStepResult out) {
        out.physicsX = spring.x();
        out.physicsY = spring.y();
        out.physicsZ = spring.z();
        out.renderX = renderScratch[0];
        out.renderY = renderScratch[1];
        out.renderZ = renderScratch[2];
        out.bodyYaw = spring.yaw();
        out.headYaw = spring.yaw();
        out.pitch = spring.pitch();
    }

    private void computeFlightTarget(double ownerX, double anchorY, double ownerZ, double distSq) {
        if (shoulderFollow) {
            double rad = Math.toRadians(lockedYaw);
            double sin = FastTrig.sin(rad);
            double cos = FastTrig.cos(rad);
            var off = moveCfg.shoulderOffset();
            targetScratch[0] = ownerX + FastTrig.localToWorldX(sin, cos, off.x(), off.z());
            targetScratch[1] = anchorY + off.y();
            targetScratch[2] = ownerZ + FastTrig.localToWorldZ(sin, cos, off.x(), off.z());
            return;
        }
        double comfort = moveCfg.radii().comfortRadius();
        double personal = moveCfg.radii().personalRadius();
        double stop = moveCfg.radii().stopRadius();
        if (distSq <= comfort * comfort && distSq >= personal * personal) {
            targetScratch[0] = spring.x();
            targetScratch[1] = anchorY + moveCfg.shoulderOffset().y();
            targetScratch[2] = spring.z();
            return;
        }
        double hx = spring.x() - ownerX;
        double hz = spring.z() - ownerZ;
        double hLen = Math.sqrt(hx * hx + hz * hz);
        if (hLen < 1.0e-4D) {
            double rad = Math.toRadians(lockedYaw + 135.0D);
            hx = -FastTrig.sin(rad);
            hz = FastTrig.cos(rad);
            hLen = 1.0D;
        }
        double inv = stop / hLen;
        targetScratch[0] = ownerX + hx * inv;
        targetScratch[1] = anchorY + moveCfg.shoulderOffset().y();
        targetScratch[2] = ownerZ + hz * inv;
    }

    private void updateStallPathing(double goalX, double goalY, double goalZ) {
        double gdx = goalX - spring.x();
        double gdz = goalZ - spring.z();
        double distSq = gdx * gdx + gdz * gdz;
        if (distSq > 2.25D && spring.velocityLengthSq() < 0.04D
                && !ObstacleAvoidance.hasLineOfSight(voxels, spring.x(), spring.y(), spring.z(), goalX, goalY, goalZ)) {
            if (++stallTicks >= 10) {
                wide = true;
                if (voxels.request().radius() < 3) return;
                wide = false;
                pathCount = search.findPath(
                        voxels, spring.x(), spring.y(), spring.z(), goalX, goalY, goalZ,
                        BoundedAStar3D.DEFAULT_MAX_NODES, pathScratch
                );
                pathIndex = 0;
                stallTicks = 0;
            }
        } else {
            wide = false;
            stallTicks = 0;
        }
    }

    private void updateLockedYaw(double ownerX, double ownerZ, float ownerYaw) {
        double dx = ownerX - lastAnchorX;
        double dz = ownerZ - lastAnchorZ;
        if (dx * dx + dz * dz > 0.0036D) {
            lockedYaw = ownerYaw;
            lastAnchorX = ownerX;
            lastAnchorZ = ownerZ;
        }
    }

    public boolean routing() { return pathIndex < pathCount; }
}
