package com.aether.pets.app.pet;

import com.aether.core.loop.ShardedEventLoop;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.math.FastTrig;
import com.aether.engine.scene.SceneInterpolation;
import com.aether.engine.spatial.FlightSpace;
import com.aether.engine.spatial.PlayerPose;
import com.aether.engine.spatial.SpatialProbe;
import com.aether.pets.api.ActivePet;
import com.aether.pets.api.PetMode;
import com.aether.pets.app.action.ActionStateMachine;
import com.aether.pets.app.config.PetsRuntimeConfig;
import com.aether.pets.app.navigation.PetNavigator;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Shard-owned navigation output, interpolation and scene movement thresholds. */
final class PetMotion {
    private static final Logger LOG = LoggerFactory.getLogger(PetMotion.class);
    final PetNavigator.NavStepResult navOut = new PetNavigator.NavStepResult();
    final SceneInterpolation.PoseSmoother smoother = new SceneInterpolation.PoseSmoother();
    private final PetSceneFactory.SpawnContext ctx;
    private final PetNavigator navigator;
    private volatile @Nullable FlightSpace sampled;
    private final Consumer<FlightSpace> receive = space -> sampled = space;
    private final UUID worldId;
    private static final long SAMPLE_TIMEOUT_TICKS = 40L;
    private long sampleRequestedTick;
    private boolean sampling;
    private final AtomicBoolean readingSize = new AtomicBoolean();
    private double sampledEye;
    private final int phaseSeed;
    private final double heightOffset;
    private final PetsRuntimeConfig.PerformanceConfig perf;
    private final double width, height;
    private final PetSceneFactory.RuntimeDeps deps;
    private long lastForceSyncTick;
    private double eyeHeight;
    private boolean headMounted;
    volatile double lastSentX, lastSentY, lastSentZ;
    volatile float lastSentBodyYaw, lastSentPitch, lastSentHeadYaw;
    private boolean firstMove = true;
    private int stationaryTicksSinceMove;

    PetMotion(PetSceneFactory.SpawnContext ctx, PetSceneFactory.RuntimeDeps deps, PetNavigator navigator, PetMode initialMode) {
        this.ctx = ctx;
        worldId = ctx.scene().world().getUID();
        this.eyeHeight = sampledEye = ctx.owner().eyeHeight();
        this.deps = deps;
        this.navigator = navigator;
        this.headMounted = initialMode == PetMode.HEAD_MOUNT;
        phaseSeed = ctx.owner().uuid().hashCode() & 0xFF;
        var def = ctx.template().definition();
        var app = def.appearance();
        var dims = com.aether.engine.scene.EntityStatePatch.defaultDimensions(app.entityType(), app.baby());
        double scale = def.visual().scale();
        width = Math.clamp(dims.width() * scale, 0.1, 32.0);
        height = Math.clamp(dims.height() * scale, 0.1, 32.0);
        this.heightOffset = ctx.template().definition().visual().heightOffset()
                + ctx.config().core().settings().scale().defaultHeightOffset();
        this.perf = ctx.config().runtime().performance();
        lastSentX = ctx.scene().x();
        lastSentY = ctx.scene().y();
        lastSentZ = ctx.scene().z();
        lastSentBodyYaw = ctx.scene().yaw();
        lastSentHeadYaw = ctx.scene().yaw();
    }

    void onModeChanged(PetMode nextMode) {
        boolean nextMounted = nextMode == PetMode.HEAD_MOUNT;
        navigator.setShoulderFollow(nextMode == PetMode.SHOULDER_FOLLOW);
        if (headMounted != nextMounted) {
            headMounted = nextMounted;
            if (nextMounted) {
                sampling = false;
                sampled = null;
            } else {
                navigator.snapTo(lastSentX, lastSentY, lastSentZ, lastSentBodyYaw, lastSentPitch);
            }
        }
        firstMove = true;
    }

    void tick(long tick, PlayerPose pose, ActionStateMachine.FrameOutput actionFrame) {
        if (headMounted) {
            tickHeadMount(pose);
        } else {
            tickFlight(tick, pose, actionFrame);
        }
    }

    private void tickHeadMount(PlayerPose pose) {
        double tx = pose.x();
        double ty = pose.y() + eyeHeight + heightOffset;
        double tz = pose.z();
        float baseYaw = SceneInterpolation.normalizeAngle(pose.yaw());
        float basePitch = pose.pitch();
        navigator.snapTo(tx, ty, tz, baseYaw, basePitch);
        navOut.bodyYaw = baseYaw;
        navOut.headYaw = baseYaw;
        navOut.pitch = basePitch;
        float tb = baseYaw + smoother.bodyYaw();
        float tp = basePitch + smoother.pitch();
        float th = baseYaw + smoother.headYaw();
        boolean moved = firstMove || exceedsMoveEpsilon(tx, ty, tz);
        if (!moved && !hasTurned(tb, tp, th)) {
            maybeSettleFarTail();
            return;
        }
        ctx.scene().move(tx, ty, tz, tb, tp, th);
        recordPose(tx, ty, tz, tb, tp, th);
    }

    private void tickFlight(long tick, PlayerPose pose, ActionStateMachine.FrameOutput actionFrame) {
        if (sampling) acceptSample(tick);
        double worldOffX = 0.0D;
        double worldOffZ = 0.0D;
        double worldOffY = smoother.y();
        if (smoother.x() != 0.0D || smoother.z() != 0.0D) {
            double rad = Math.toRadians(lastSentBodyYaw);
            double sin = FastTrig.sin(rad);
            double cos = FastTrig.cos(rad);
            worldOffX = FastTrig.localToWorldX(sin, cos, smoother.x(), smoother.z());
            worldOffZ = FastTrig.localToWorldZ(sin, cos, smoother.x(), smoother.z());
        }
        if (actionFrame.blockingMovement) {
            navigator.stepFrozen(worldOffX, worldOffY, worldOffZ, navOut);
        } else {
            navigator.step(tick, phaseSeed, pose.x(), pose.y(), pose.z(),
                    eyeHeight, pose.yaw(), actionFrame.suppressBobbing,
                    heightOffset, worldOffX, worldOffY, worldOffZ, navOut);
            if (!sampling) requestSample(tick);
        }
        dispatchFlightMove(tick, actionFrame.active);
    }

    private void acceptSample(long tick) {
        FlightSpace ready = sampled;
        if (ready == null) {
            if (tick - sampleRequestedTick >= SAMPLE_TIMEOUT_TICKS) {
                sampling = false;
            }
            return;
        }
        sampled = null;
        sampling = false;
        if (worldId.equals(ready.request().world())) navigator.publish(ready, tick);
    }

    private void requestSample(long tick) {
        var request = navigator.sample(tick, worldId, width, height);
        if (request == null) return;
        sampleRequestedTick = tick;
        sampling = true;
        try {
            SpatialProbe.sampleFlight(deps.scheduler(), ctx.scene().world(), request, receive);
        } catch (RuntimeException failure) {
            sampling = false;
            throw failure;
        }
    }

    private void dispatchFlightMove(long tick, boolean actionActive) {
        if (shouldThrottleIdle(tick, actionActive)) {
            return;
        }
        float tb = navOut.bodyYaw + smoother.bodyYaw();
        float tp = navOut.pitch + smoother.pitch();
        float th = navOut.headYaw + smoother.headYaw();
        boolean moved = hasMovedFlight(tick);
        if (!moved && !hasTurned(tb, tp, th)) {
            maybeSettleFarTail();
            return;
        }
        ctx.scene().move(navOut.renderX, navOut.renderY, navOut.renderZ, tb, tp, th);
        if (ctx.hitboxNodeIndex() >= 0) {
            ctx.scene().moveNode(ctx.hitboxNodeIndex(), navOut.physicsX, navOut.physicsY, navOut.physicsZ);
        }
        recordPose(navOut.renderX, navOut.renderY, navOut.renderZ, tb, tp, th);
        if (moved) {
            lastForceSyncTick = tick;
        }
    }

    private void maybeSettleFarTail() {
        int farInterval = perf.crowd().farMoveIntervalTicks();
        if (firstMove || farInterval <= 1 || stationaryTicksSinceMove < 0) return;
        if (++stationaryTicksSinceMove >= farInterval) {
            stationaryTicksSinceMove = -1;
            ctx.scene().move(lastSentX, lastSentY, lastSentZ, lastSentBodyYaw, lastSentPitch, lastSentHeadYaw);
        }
    }

    private boolean shouldThrottleIdle(long tick, boolean actionActive) {
        int lodIdle = perf.lodIdleIntervalTicks();
        return lodIdle > 1 && !firstMove && !navOut.teleported
                && !actionActive && !smoother.isRecovering()
                && navigator.isIdle() && (tick % lodIdle) != 0L;
    }

    private void recordPose(double x, double y, double z, float tb, float tp, float th) {
        lastSentX = x;
        lastSentY = y;
        lastSentZ = z;
        lastSentBodyYaw = tb;
        lastSentPitch = tp;
        lastSentHeadYaw = th;
        firstMove = false;
        stationaryTicksSinceMove = 0;
    }

    private boolean hasMovedFlight(long tick) {
        return firstMove || navOut.teleported || exceedsMoveEpsilon(navOut.renderX, navOut.renderY, navOut.renderZ)
                || (perf.forceTeleportIntervalTicks() > 0 && tick - lastForceSyncTick >= perf.forceTeleportIntervalTicks());
    }

    private boolean exceedsMoveEpsilon(double x, double y, double z) {
        double eps = perf.moveEpsilon();
        return Math.abs(x - lastSentX) >= eps || Math.abs(y - lastSentY) >= eps || Math.abs(z - lastSentZ) >= eps;
    }

    private boolean hasTurned(float tb, float tp, float th) {
        double eps = perf.rotationEpsilon();
        return firstMove || Math.abs(SceneInterpolation.angleDelta(lastSentBodyYaw, tb)) >= eps
                || Math.abs(SceneInterpolation.angleDelta(lastSentHeadYaw, th)) >= eps
                || Math.abs(tp - lastSentPitch) >= eps;
    }

    void requestEyeHeight(Player player, ActivePetImpl pet) {
        if (!readingSize.compareAndSet(false, true)) return;
        deps.scheduler().deferOnEntity(player, () -> {
            readingSize.set(false);
            if (!pet.isActive()) return;
            double eye = player.getEyeHeight();
            if (sampledEye == eye) return;
            sampledEye = eye;
            deps.loops().executeFor(pet.ownerUuid(), () -> pet.applyEyeHeight(eye));
        }, () -> readingSize.set(false));
    }

    void applyEyeHeight(double eye) {
        eyeHeight = eye;
    }

    ActivePet.State snapshot(ActivePet pet, org.bukkit.entity.@Nullable Pose pose, java.util.Set<EquipmentSlot> equipped) {
        var physics = new ActivePet.Position(worldId, navigator.physicsX(), navigator.physicsY(), navigator.physicsZ());
        var display = new ActivePet.Position(worldId, lastSentX, lastSentY, lastSentZ);
        var nav = headMounted ? ActivePet.Navigation.MOUNTED : navigator.routing()
                ? ActivePet.Navigation.PATH : navigator.isIdle() ? ActivePet.Navigation.IDLE : ActivePet.Navigation.FOLLOWING;
        return new ActivePet.State(physics, display, ctx.scene().viewerIds(), pet.mode(), nav, pet.currentActionId(), pose, equipped);
    }

    static CompletableFuture<Map<ActivePet, ActivePet.State>> sample(
            Collection<ActivePetImpl> pets, ShardedEventLoopGroup loops
    ) {
        var groups = new LinkedHashMap<ShardedEventLoop, List<ActivePetImpl>>();
        var ordered = new ArrayList<ActivePetImpl>(12);
        for (var pet : pets) {
            ordered.add(pet);
            groups.computeIfAbsent(loops.shardFor(pet.ownerUuid()), unused -> new ArrayList<>()).add(pet);
            if (ordered.size() == 12) break;
        }
        Map<ActivePet, ActivePet.State> results = new java.util.concurrent.ConcurrentHashMap<>();
        var reads = new ArrayList<CompletableFuture<?>>();
        groups.forEach((loop, group) -> reads.add(loop.submit(() -> {
            for (var pet : group) {
                if (pet.isActive()) results.put(pet, pet.readState());
            }
            return true;
        }, 5, TimeUnit.SECONDS)));
        return CompletableFuture.allOf(reads.toArray(CompletableFuture[]::new)).handle((ok, failure) -> {
            if (failure != null) {
                LOG.error("Pet diagnostics sampling failed", failure);
            }
            Map<ActivePet, ActivePet.State> out = new LinkedHashMap<>();
            for (var pet : ordered) {
                var state = results.get(pet);
                if (state != null) out.put(pet, state);
            }
            return out;
        });
    }
}
