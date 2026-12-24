package com.aether.pets.app.navigation;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ZeroAlloc;
import com.aether.core.math.FastTrig;
import com.aether.engine.scene.SceneInterpolation;
import com.aether.engine.spatial.BoundedAStar3D;
import com.aether.engine.spatial.FlightSpace;
import com.aether.engine.spatial.ObstacleAvoidance;
import com.aether.engine.spatial.SpringMover;
import com.aether.pets.api.PetMode;
import com.aether.pets.app.config.PetsRuntimeConfig;
import org.jspecify.annotations.Nullable;

/**
 * Per-pet hot-path navigator coordinating all 5 {@link PetMode}s with a region-sampled voxel
 * passability mask, comfort-hover hysteresis, yaw-deadzone shoulder flight, bounded 3D A*,
 * head mounts, and mob/display shoulder perches.
 */
@HotPath
public final class PetNavigator {

    /** Reusable primitive step output carrier filled on every simulation tick. */
    public static final class NavStepResult {
        public double renderX, renderY, renderZ;
        public double physicsX, physicsY, physicsZ;
        public float bodyYaw, pitch, headYaw;
        public boolean teleported;
        public boolean perchedActive;
        public boolean suppressBobbing;
    }

    private @Nullable FlightSpace voxels;
    private final BoundedAStar3D search;
    private int idleTicks;
    private double probeX, probeY, probeZ;
    private boolean wide;
    private boolean resampleNeeded;
    private int teleportFails;
    private long expires;

    public void publish(FlightSpace sample, long tick) {
        if (sample.request().revision() + 20 <= tick) return;
        if (voxels != null && sample.request().revision() <= voxels.request().revision()) return;
        voxels = sample;
        expires = sample.request().revision() + 20;
    }

    public FlightSpace.@Nullable Request sample(long tick, java.util.UUID world, double width, double height) {
        int x = (int) Math.floor(probeX), y = (int) Math.floor(probeY), z = (int) Math.floor(probeZ);
        boolean needWide = wide || spring.velocityLengthSq() > 4.0D || moveCfg.spring().maxSpeed() > 12.0D;
        if (!resampleNeeded && voxels != null) {
            var s = voxels.request();
            boolean same = x == s.x() && y == s.y() && z == s.z() && (!needWide || s.radius() == 3) && s.world().equals(world);
            if (same && (tick < expires || (isIdle() && tick < expires + 180L))) return null;
        }
        resampleNeeded = false;
        return new FlightSpace.Request(world, x, y, z, needWide ? 3 : 1, width, height, tick);
    }

    private final PetsRuntimeConfig.MovementConfig moveCfg;
    private final SpringMover spring;
    private final ShoulderPerchTracker perchTracker;
    private final double[] steerScratch = new double[3];
    private final double[] targetScratch = new double[3];
    private final double[] renderScratch = new double[3];
    private final double[] pathScratch = new double[BoundedAStar3D.DEFAULT_MAX_NODES * 3];

    private PetMode mode;
    private boolean displayMountable;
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
            PetsRuntimeConfig.PerchConfig perchCfg,
            PetMode initialMode,
            boolean displayMountable, BoundedAStar3D search
    ) {
        this.moveCfg = moveCfg;
        this.search = search;
        this.spring = new SpringMover(
                startX, startY, startZ,
                moveCfg.spring().stiffness(), moveCfg.spring().damping(), moveCfg.spring().maxSpeed(),
                moveCfg.bobbing().amplitude(), moveCfg.bobbing().frequency()
        );
        this.perchTracker = new ShoulderPerchTracker(perchCfg);
        this.mode = initialMode;
        this.displayMountable = displayMountable;
    }

    public PetMode mode() { return mode; }
    public double physicsX() { return spring.x(); }
    public double physicsY() { return spring.y(); }
    public double physicsZ() { return spring.z(); }

    /** Updates the owner's entity scale factor forwarded to shoulder perch tracking. */
    public void setOwnerScale(double scale) {
        perchTracker.setOwnerScale(scale);
    }

    /** Returns {@code true} when the pet's spring velocity is effectively settled. */
    @ZeroAlloc
    public boolean isIdle() {
        return idleTicks >= moveCfg.idleDelayTicks() && spring.velocityLengthSq() < 1.0e-4D;
    }

    public void setMode(PetMode nextMode, boolean isDisplayMountable) {
        this.mode = nextMode;
        this.displayMountable = isDisplayMountable;
        this.pathCount = 0;
        this.pathIndex = 0;
        this.stallTicks = 0;
    }

    /** Snaps pet physics and yaw trackers immediately to a new world coordinate. */
    @ZeroAlloc
    public void snapTo(double x, double y, double z, float yaw, float pitch) {
        spring.snapTo(x, y, z, yaw, pitch);
        lockedYaw = yaw;
        lastAnchorX = x;
        lastAnchorZ = z;
        anchorInit = true;
        pathCount = 0;
        pathIndex = 0;
        stallTicks = 0;
        perchTracker.reset(x, z, yaw);
    }

    /** Steps navigation for one 20Hz simulation tick writing output into {@code out}. */
    @ZeroAlloc
    public void step(
            long tick, int phaseSeed,
            double ownerX, double ownerY, double ownerZ, double ownerEyeHeight,
            float ownerYaw, float ownerPitch, boolean sprinting, boolean gliding,
            boolean suppressBobbing, double heightOffset,
            double offX, double offY, double offZ, NavStepResult out
    ) {
        out.teleported = false;
        out.perchedActive = false;
        out.suppressBobbing = suppressBobbing;
        if (!anchorInit) {
            snapTo(ownerX, ownerY + ownerEyeHeight + heightOffset, ownerZ, ownerYaw, 0.0F);
        }
        updateLockedYaw(ownerX, ownerZ, ownerYaw);
        if (mode == PetMode.HEAD_MOUNT || (mode.isPerched() && displayMountable)) {
            stepExternalMount(ownerX, ownerY + ownerEyeHeight + heightOffset, ownerZ, ownerYaw, ownerPitch, out);
            return;
        }
        if (mode.isPerched() && perchTracker.update(mode, ownerX, ownerY, ownerZ, ownerEyeHeight + heightOffset,
                ownerYaw, sprinting, gliding, targetScratch)) {
            stepMobPerch(ownerPitch, offX, offY, offZ, out);
            return;
        }
        stepFlight(tick, phaseSeed, ownerX, ownerY + ownerEyeHeight + heightOffset, ownerZ,
                ownerYaw, suppressBobbing, offX, offY, offZ, out);
    }

    /** Holds the physics anchor stationary while applying local action lunge/recoil offsets. */
    @ZeroAlloc
    public void stepFrozen(double offX, double offY, double offZ, NavStepResult out) {
        renderScratch[0] = spring.x() + offX;
        renderScratch[1] = spring.y() + offY;
        renderScratch[2] = spring.z() + offZ;
        writeResult(out);
        out.teleported = false;
        out.perchedActive = false;
        out.suppressBobbing = true;
    }

    private void stepExternalMount(
            double tx, double ty, double tz, float ownerYaw, float ownerPitch, NavStepResult out
    ) {
        spring.snapTo(tx, ty, tz, ownerYaw, ownerPitch);
        writePerch(tx, ty, tz, 0, 0, 0, ownerYaw, ownerPitch, out);
    }

    private void stepMobPerch(float ownerPitch, double offX, double offY, double offZ, NavStepResult out) {
        float yaw = perchTracker.emulatedBodyYaw();
        spring.snapTo(targetScratch[0], targetScratch[1], targetScratch[2], yaw, ownerPitch);
        writePerch(spring.x(), spring.y(), spring.z(), offX, offY, offZ, yaw, ownerPitch, out);
    }

    private static void writePerch(double x, double y, double z, double ox, double oy, double oz,
                                   float yaw, float pitch, NavStepResult out) {
        out.physicsX = x;
        out.physicsY = y;
        out.physicsZ = z;
        out.renderX = x + ox;
        out.renderY = y + oy;
        out.renderZ = z + oz;
        out.bodyYaw = SceneInterpolation.normalizeAngle(yaw);
        out.headYaw = out.bodyYaw;
        out.pitch = pitch;
        out.perchedActive = true;
        out.suppressBobbing = true;
    }

    private void stepFlight(
            long tick, int phaseSeed, double ownerX, double anchorY, double ownerZ,
            float ownerYaw, boolean suppressBobbing, double offX, double offY, double offZ, NavStepResult out
    ) {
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
            if (voxels != null) stepSteering(ownerX, anchorY, ownerZ, dx * dx + dz * dz);
        }
        spring.computeRenderPosition(tick, phaseSeed, offX, offY, offZ, suppressBobbing, renderScratch);
        writeResult(out);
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
        if (mode == PetMode.SHOULDER_FOLLOW || (mode == PetMode.PERCH_LEFT || mode == PetMode.PERCH_RIGHT)) {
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
