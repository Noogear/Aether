package com.aether.pets.app.action;

import com.aether.core.contract.HotPath;
import com.aether.core.math.FastTrig;
import com.aether.engine.particle.ParticleFx;
import com.aether.engine.scene.SceneAction;
import com.aether.engine.scene.SceneInterpolation;
import com.aether.engine.spatial.PlayerPose;
import com.aether.pets.api.ActivePet;
import com.aether.pets.api.PetAction;
import com.aether.pets.app.action.ActionDslCompiler.CompiledAction;
import com.aether.pets.app.action.ActionDslCompiler.NativeSpec;
import com.aether.pets.app.appearance.EntityCapabilityTable;
import org.bukkit.entity.EntityType;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;

/**
 * Per-pet shard-thread action playback state machine handling priority preemption, timeline ops,
 * repeating orbit particles, 18 motion segments, native spatial actions, and clean rollback.
 */
@HotPath
public final class ActionStateMachine {

    /** Output offsets emitted for the current simulation tick in pet-local frame. */
    public static final class FrameOutput {
        public double right, up, forward;
        public float yaw, pitch;
        public boolean suppressBobbing;
        public boolean blockingMovement;
        public boolean active;
        public boolean shouldBlend;

        void reset() {
            right = up = forward = 0.0D;
            yaw = pitch = 0.0F;
            suppressBobbing = false;
            blockingMovement = false;
            active = false;
            shouldBlend = false;
        }
    }

    private final ActionHost host;
    private final ActionHost.ActionVisualState visual = new ActionHost.ActionVisualState();
    private final ActionMotion.MotionOutput motionOut = new ActionMotion.MotionOutput();
    private final Vector3f scratchVec = new Vector3f();
    private final PlayerPose scanPose = new PlayerPose();
    private final PetAction.Context spiCtx = new SpiContextView();

    private @Nullable CompiledAction currentCompiled;
    private @Nullable PetAction currentSpi;
    private @Nullable String currentId;
    private int currentPriority;
    private int elapsedTick;
    private int timelineCursor;
    private double startOwnerX;
    private double startOwnerZ;
    private boolean pendingBlend;
    private boolean hasLookTarget;
    private double lookTargetX;
    private double lookTargetY;
    private double lookTargetZ;

    public ActionStateMachine(ActionHost host) {
        this.host = Objects.requireNonNull(host, "host");
    }

    public @Nullable String currentActionId() { return currentId; }
    public boolean isRunning() { return currentId != null; }

    /** Attempts to start a compiled YAML action, honoring entity support, priority, and start event. */
    public PetAction.Result startCompiled(CompiledAction action) {
        EntityType entityType = host.template().definition().appearance().entityType();
        if (!action.supports(entityType)) {
            return PetAction.Result.UNSUPPORTED;
        }
        if (!canPreempt(action.priority())) {
            return PetAction.Result.BLOCKED;
        }
        if (!host.fireActionStart(action.id(), action.category())) {
            return PetAction.Result.BLOCKED;
        }
        stopInternal(PetAction.StopReason.PREEMPTED);
        this.currentCompiled = action;
        this.currentId = action.id();
        this.currentPriority = action.priority();
        this.elapsedTick = 0;
        this.timelineCursor = 0;
        this.startOwnerX = host.ownerX();
        this.startOwnerZ = host.ownerZ();
        this.pendingBlend = true;
        this.hasLookTarget = false;
        host.notifyActionState(action.id(), action.priority());
        if (action.nativeSpec() instanceof NativeSpec.CuriousLook look) {
            acquireNearestPlayerTarget(look.radius());
        }
        return PetAction.Result.STARTED;
    }

    /** Attempts to start a custom plugin-registered {@link PetAction}. */
    public PetAction.Result startSpi(PetAction action) {
        EntityType entityType = host.template().definition().appearance().entityType();
        if (!action.supports(entityType)) {
            return PetAction.Result.UNSUPPORTED;
        }
        int priority = action.category().priority();
        if (!canPreempt(priority)) {
            return PetAction.Result.BLOCKED;
        }
        if (!host.fireActionStart(action.id(), action.category())) {
            return PetAction.Result.BLOCKED;
        }
        stopInternal(PetAction.StopReason.PREEMPTED);
        this.currentSpi = action;
        this.currentId = action.id();
        this.currentPriority = priority;
        this.elapsedTick = 0;
        this.pendingBlend = true;
        host.notifyActionState(action.id(), priority);
        action.onStart(spiCtx);
        return PetAction.Result.STARTED;
    }

    /** Stops the currently playing action and rolls back temporary visual overrides. */
    public void stop(PetAction.StopReason reason) {
        stopInternal(reason);
    }

    /** Stops the current action only if its ID matches {@code expectedActionId}. */
    public void stopIfMatches(@Nullable String expectedActionId, PetAction.StopReason reason) {
        if (expectedActionId != null && expectedActionId.equalsIgnoreCase(currentId)) {
            stopInternal(reason);
        }
    }

    /** Advances the active action by 1 shard tick and writes pet-local motion offsets into {@code out}. */
    public void tick(FrameOutput out) {
        out.reset();
        if (currentId == null) {
            return;
        }
        if (pendingBlend) {
            out.shouldBlend = true;
            pendingBlend = false;
        }
        if (currentSpi != null) {
            tickSpi(currentSpi, out);
            return;
        }
        CompiledAction action = currentCompiled;
        if (action == null) {
            return;
        }
        if (checkOwnerMovedStop(action)) {
            stopInternal(PetAction.StopReason.OWNER_MOVED);
            return;
        }
        int tick = elapsedTick;
        if (action.durationTicks() > 0 && tick >= action.durationTicks()) {
            stopInternal(PetAction.StopReason.COMPLETED);
            return;
        }
        out.active = true;
        out.suppressBobbing = action.suppressBobbing();
        out.blockingMovement = action.blockingMovement();
        fireTimelineOps(action, tick);
        fireRepeatOps(action, tick);
        evaluateMotions(action, tick, out);
        evaluateNative(action, tick, out);
        if (visual.dirty) {
            host.applyVisualOverrides(visual);
            visual.dirty = false;
        }
        elapsedTick = tick + 1;
    }

    private void tickSpi(PetAction spi, FrameOutput out) {
        if (spi.durationTicks() > 0 && elapsedTick >= spi.durationTicks()) {
            stopInternal(PetAction.StopReason.COMPLETED);
            return;
        }
        out.active = true;
        spi.onTick(spiCtx);
        elapsedTick++;
    }

    private boolean canPreempt(int nextPriority) {
        return currentId == null || nextPriority >= currentPriority;
    }

    private boolean checkOwnerMovedStop(CompiledAction action) {
        if (!action.stopOnOwnerMove()) {
            return false;
        }
        double dx = host.ownerX() - startOwnerX;
        double dz = host.ownerZ() - startOwnerZ;
        return dx * dx + dz * dz > 0.04D;
    }

    private void fireTimelineOps(CompiledAction action, int tick) {
        int[] ticks = action.timelineTicks();
        ActionOp[][] opsTable = action.timelineOps();
        while (timelineCursor < ticks.length && ticks[timelineCursor] <= tick) {
            ActionOp[] ops = opsTable[timelineCursor];
            for (ActionOp op : ops) {
                executeOp(op, 0.0D, 0.0D, 0.0D);
            }
            timelineCursor++;
        }
    }

    private void fireRepeatOps(CompiledAction action, int tick) {
        ActionOp.RepeatRule[] repeats = action.repeats();
        for (int i = 0; i < repeats.length; i++) {
            ActionOp.RepeatRule r = repeats[i];
            if (tick % r.everyTicks() != 0) {
                continue;
            }
            double ox = 0.0D;
            double oz = 0.0D;
            if (r.orbitRadius() > 0.0D) {
                double angle = tick * r.orbitSpeed();
                ox = FastTrig.cos(angle) * r.orbitRadius();
                oz = FastTrig.sin(angle) * r.orbitRadius();
            }
            executeOp(r.op(), ox, 0.0D, oz);
        }
    }

    private void evaluateMotions(CompiledAction action, int tick, FrameOutput out) {
        ActionMotion[] motions = action.motions();
        if (motions.length == 0) {
            return;
        }
        EntityType type = host.template().definition().appearance().entityType();
        boolean isDisplay = EntityCapabilityTable.supportsDisplayTransform(type);
        float baseScale = (float) host.template().definition().visual().scale();
        for (int i = 0; i < motions.length; i++) {
            motionOut.reset();
            motions[i].evaluate(tick, baseScale, isDisplay, scratchVec, motionOut);
            out.right += motionOut.right;
            out.up += motionOut.up;
            out.forward += motionOut.forward;
            out.yaw += motionOut.yaw;
            out.pitch += motionOut.pitch;
            if (motionOut.limbUpdated && motionOut.limbPart != null) {
                visual.applyLimb(host, motionOut.limbPart, motionOut.limbX, motionOut.limbY, motionOut.limbZ);
            }
            if (motionOut.displayUpdated) {
                visual.applyDisplayGyro(motionOut.dispScale, motionOut.dispRotY, motionOut.dispRotW, motionOut.dispInterp);
            }
        }
    }

    private void evaluateNative(CompiledAction action, int tick, FrameOutput out) {
        NativeSpec spec = action.nativeSpec();
        if (spec == null) {
            return;
        }
        if (spec instanceof NativeSpec.CuriousLook) {
            stepCuriousLook(action.durationTicks(), tick, out);
        } else if (spec instanceof NativeSpec.DashStrike dash) {
            stepDashStrike(dash, tick, out);
        }
    }

    private void stepCuriousLook(int duration, int tick, FrameOutput out) {
        if (!hasLookTarget || duration <= 0) {
            return;
        }
        double dx = lookTargetX - host.renderX();
        double dy = lookTargetY - host.renderY();
        double dz = lookTargetZ - host.renderZ();
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float targetYaw = (float) -Math.toDegrees(Math.atan2(dx, dz));
        float targetPitch = (float) -Math.toDegrees(Math.atan2(dy, Math.max(1.0e-4D, horiz)));
        double blend = FastTrig.sin((tick / (double) duration) * Math.PI);
        out.yaw += (float) (SceneInterpolation.angleDelta(host.baseBodyYaw(), targetYaw) * blend);
        out.pitch += (float) ((targetPitch - host.basePitch()) * blend * 0.7D);
    }

    private void stepDashStrike(NativeSpec.DashStrike dash, int tick, FrameOutput out) {
        int windup = dash.windupTicks();
        int strike = dash.strikeTicks();
        if (tick < windup) {
            double pull = tick / (double) Math.max(1, windup);
            out.up += 0.18D * pull;
            out.forward += -0.22D * pull;
            out.pitch += (float) (-16.0D * pull);
            return;
        }
        int phase = tick - windup;
        if (phase < strike) {
            if (phase == 2) {
                host.scene().triggerAction(0, SceneAction.swingMainHand());
                if (dash.strikeSound() != null) {
                    host.scene().emitSound(dash.strikeSound());
                }
                if (dash.strikeParticle() != null) {
                    emitLocalParticle(dash.strikeParticle(), ParticleFx.BurstStyle.SINGLE, 0.0D, 0.25D, 0.65D);
                }
            }
            double residual = Math.max(0.0D, 1.0D - phase / 3.0D);
            double lunge = FastTrig.sin((phase / (double) Math.max(1, strike)) * Math.PI) * dash.lungeDistance();
            out.up += 0.18D * residual;
            out.forward += lunge - 0.22D * residual;
            out.pitch += (float) (-16.0D * residual);
        }
    }

    private void acquireNearestPlayerTarget(double radius) {
        double rx = host.renderX();
        double ry = host.renderY();
        double rz = host.renderZ();
        double[] bestDistSq = {radius * radius};
        UUID ownerId = host.pet().ownerUuid();
        host.spatial().forEachTrackedInRadius(host.worldId(), rx, rz, radius, candidateId -> {
            if (candidateId.equals(ownerId)) {
                return;
            }
            if (!host.spatial().readPose(candidateId, scanPose)) {
                return;
            }
            double dx = scanPose.x() - rx;
            double dy = scanPose.y() + 1.4D - ry;
            double dz = scanPose.z() - rz;
            double dSq = dx * dx + dy * dy + dz * dz;
            if (dSq < bestDistSq[0]) {
                bestDistSq[0] = dSq;
                hasLookTarget = true;
                lookTargetX = scanPose.x();
                lookTargetY = scanPose.y() + 1.4D;
                lookTargetZ = scanPose.z();
            }
        });
    }

    private void executeOp(ActionOp op, double extraX, double extraY, double extraZ) {
        EntityType entityType = host.template().definition().appearance().entityType();
        float baseScale = (float) host.template().definition().visual().scale();
        switch (op) {
            case ActionOp.SoundOp sound -> host.scene().emitSound(sound.sound());
            case ActionOp.ParticleOp p -> emitLocalParticle(p.spec(), p.style(), p.ox() + extraX, p.oy() + extraY, p.oz() + extraZ);
            case ActionOp.PoseOp pose -> {
                visual.pose = pose.pose();
                visual.dirty = true;
            }
            case ActionOp.TraitOp trait -> visual.applyTrait(trait, entityType);
            case ActionOp.StatusOp status -> {
                if (status.supports(entityType)) {
                    host.scene().triggerAction(0, status.event());
                }
            }
            case ActionOp.AnimOp anim -> host.scene().triggerAction(0, anim.action());
            case ActionOp.EquipOp equip -> visual.applyEquip(equip, host.items());
            case ActionOp.LimbOp limb -> visual.applyLimb(host, limb.part(), limb.x(), limb.y(), limb.z());
            case ActionOp.DisplayOp disp -> visual.applyDisplay(disp, baseScale);
        }
    }

    private void emitLocalParticle(
            ParticleFx.ParticleSpec spec, ParticleFx.BurstStyle style, double right, double up, double forward
    ) {
        double rad = Math.toRadians(host.baseBodyYaw());
        double sin = FastTrig.sin(rad);
        double cos = FastTrig.cos(rad);
        double wx = host.renderX() - cos * right - sin * forward;
        double wy = host.renderY() + up;
        double wz = host.renderZ() - sin * right + cos * forward;
        host.scene().emitParticle(wx, wy, wz, spec, style);
    }

    private void stopInternal(PetAction.StopReason reason) {
        String endedId = currentId;
        PetAction endedSpi = currentSpi;
        currentCompiled = null;
        currentSpi = null;
        currentId = null;
        currentPriority = 0;
        elapsedTick = 0;
        timelineCursor = 0;
        hasLookTarget = false;
        visual.clear();
        if (visual.dirty) {
            host.applyVisualOverrides(visual);
            visual.dirty = false;
        }
        if (endedId != null) {
            host.notifyActionState(null, 0);
            if (endedSpi != null) {
                endedSpi.onEnd(spiCtx, reason);
            }
            host.fireActionEnd(endedId, reason);
        }
    }

    private final class SpiContextView implements PetAction.Context {
        @Override public ActivePet pet() { return host.pet(); }
        @Override public int tick() { return elapsedTick; }
        @Override public int durationTicks() { return currentSpi != null ? currentSpi.durationTicks() : 0; }
        @Override
        public double progress() {
            int dur = durationTicks();
            return dur <= 0 ? 0.0D : Math.min(1.0D, elapsedTick / (double) dur);
        }
    }
}
