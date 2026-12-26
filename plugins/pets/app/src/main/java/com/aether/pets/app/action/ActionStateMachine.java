package com.aether.pets.app.action;

import com.aether.core.contract.HotPath;
import com.aether.core.math.FastTrig;
import com.aether.engine.particle.ParticleBudget;
import com.aether.engine.particle.ParticleFx;
import com.aether.engine.scene.SceneInterpolation;
import com.aether.engine.scene.SceneSpec;
import com.aether.pets.api.ActivePet;
import com.aether.pets.api.PetAction;
import com.aether.pets.app.action.ActionDslCompiler.CompiledAction;
import com.aether.pets.app.action.ActionDslCompiler.NativeSpec;
import com.aether.pets.app.appearance.EntityCapabilityTable;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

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

        public void interpolate(SceneInterpolation.PoseSmoother smoother) {
            if (shouldBlend) smoother.beginBlend(4);
            if (active) smoother.stepActive(right, up, forward, yaw, pitch, yaw);
            else smoother.stepRecover();
        }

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
    private final NativePlayback effects;
    private final boolean isDisplay;
    private final PetAction.Context spiCtx = new SpiContextView();

    private @Nullable CompiledAction currentCompiled;
    private @Nullable PetAction currentSpi;
    private @Nullable String currentId;
    private int currentPriority;
    private long sequence;
    private final FrameOutput spiMotion = new FrameOutput();

    public long sequence() { return sequence; }
    public org.bukkit.entity.@Nullable Pose pose() { return visual.pose; }
    private int elapsedTick;
    private int timelineCursor;
    private double startOwnerX;
    private double startOwnerZ;
    private boolean pendingBlend;
    public ActionStateMachine(ActionHost host) {
        this.host = Objects.requireNonNull(host, "host");
        effects = new NativePlayback(host);
        isDisplay = EntityCapabilityTable.supportsDisplayTransform(effects.entityType);
    }

    public @Nullable String currentActionId() { return currentId; }
    public boolean isRunning() { return currentId != null; }

    /** Checks the running action without resetting its clock when a replacement was rejected. */
    public boolean indefiniteFor(int ticks) {
        if (elapsedTick < ticks) return false;
        if (currentCompiled != null) return currentCompiled.durationTicks() <= 0;
        return currentSpi != null && currentSpi.durationTicks() <= 0;
    }

    /** Attempts to start a compiled YAML action, honoring entity support, priority, and start event. */
    public PetAction.Result startCompiled(CompiledAction action) {
        return startCompiled(action, -1);
    }

    public PetAction.Result startCompiled(CompiledAction action, int override) {
        int priority = override >= 0 ? override : action.priority();
        if (!action.supports(effects.entityType)) {
            return PetAction.Result.UNSUPPORTED;
        }
        if (!canPreempt(priority)) {
            return PetAction.Result.BLOCKED;
        }
        if (!host.fireActionStart(action.id(), action.category())) {
            return PetAction.Result.CANCELLED;
        }
        stopInternal(PetAction.StopReason.PREEMPTED);
        sequence++;
        this.currentCompiled = action;
        this.currentId = action.id();
        this.currentPriority = priority;
        this.elapsedTick = 0;
        this.timelineCursor = 0;
        this.startOwnerX = host.ownerX();
        this.startOwnerZ = host.ownerZ();
        this.pendingBlend = true;
        effects.reset();
        host.notifyActionState(action.id(), priority);
        if (action.timeline().nativeSpec() instanceof NativeSpec.CuriousLook look) {
            effects.acquireNearestPlayerTarget(look.radius());
        }
        return PetAction.Result.STARTED;
    }

    /** Attempts to start a custom plugin-registered {@link PetAction}. */
    public PetAction.Result startSpi(PetAction action) {
        return startSpi(action, -1);
    }

    /** Attempts to start a custom plugin-registered {@link PetAction} with an optional priority override. */
    public PetAction.Result startSpi(PetAction action, int priorityOverride) {
        if (!action.supports(effects.entityType)) {
            return PetAction.Result.UNSUPPORTED;
        }
        int priority = priorityOverride >= 0 ? priorityOverride : action.category().priority();
        if (!canPreempt(priority)) {
            return PetAction.Result.BLOCKED;
        }
        if (!host.fireActionStart(action.id(), action.category())) {
            return PetAction.Result.CANCELLED;
        }
        stopInternal(PetAction.StopReason.PREEMPTED);
        sequence++;
        this.currentSpi = action;
        this.currentId = action.id();
        this.currentPriority = priority;
        this.elapsedTick = 0;
        this.pendingBlend = true;
        host.notifyActionState(action.id(), priority);
        spiMotion.reset();
        try {
            action.onStart(spiCtx);
        } catch (RuntimeException problem) {
            stopInternal(PetAction.StopReason.CANCELLED);
            throw problem;
        }
        return PetAction.Result.STARTED;
    }

    /** Stops the currently playing action and rolls back temporary visual overrides. */
    public void stop(PetAction.StopReason reason) {
        stopInternal(reason);
    }

    /** Stops the current action only if its ID matches {@code expectedActionId}. */
    public void stopIfMatches(String expectedActionId, PetAction.StopReason reason) {
        if (expectedActionId.equalsIgnoreCase(currentId)) {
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
        tickCompiled(action, out);
    }

    private void tickCompiled(CompiledAction action, FrameOutput out) {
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
        out.suppressBobbing = action.movement().suppressBobbing();
        out.blockingMovement = action.movement().blockingMovement();
        fireTimelineOps(action, tick);
        fireRepeatOps(action, tick);
        evaluateMotions(action, tick, out);
        effects.evaluateNative(action, tick, out);
        if (visual.dirty) visual.publish(host);
        elapsedTick = tick + 1;
    }

    private void tickSpi(PetAction spi, FrameOutput out) {
        if (spi.durationTicks() > 0 && elapsedTick >= spi.durationTicks()) {
            stopInternal(PetAction.StopReason.COMPLETED);
            return;
        }
        out.active = true;
        spiMotion.reset();
        try {
            spi.onTick(spiCtx);
        } catch (RuntimeException problem) {
            stopInternal(PetAction.StopReason.CANCELLED);
            throw problem;
        }
        out.right = spiMotion.right;
        out.up = spiMotion.up;
        out.forward = spiMotion.forward;
        if (visual.dirty) visual.publish(host);
        elapsedTick++;
    }

    private boolean canPreempt(int nextPriority) {
        return currentId == null || nextPriority >= currentPriority;
    }

    private boolean checkOwnerMovedStop(CompiledAction action) {
        if (!action.movement().stopOnOwnerMove()) {
            return false;
        }
        double dx = host.ownerX() - startOwnerX;
        double dz = host.ownerZ() - startOwnerZ;
        return dx * dx + dz * dz > 0.04D;
    }

    private void fireTimelineOps(CompiledAction action, int tick) {
        int[] ticks = action.timeline().timelineTicks();
        ActionOp[][] opsTable = action.timeline().timelineOps();
        while (timelineCursor < ticks.length && ticks[timelineCursor] <= tick) {
            ActionOp[] ops = opsTable[timelineCursor];
            for (ActionOp op : ops) {
                effects.executeOp(visual, op, 0.0D, 0.0D, 0.0D);
            }
            timelineCursor++;
        }
    }

    private void fireRepeatOps(CompiledAction action, int tick) {
        ActionOp.RepeatRule[] repeats = action.timeline().repeats();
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
            effects.executeOp(visual, r.op(), ox, 0.0D, oz);
        }
    }

    private void evaluateMotions(CompiledAction action, int tick, FrameOutput out) {
        ActionMotion[] motions = action.timeline().motions();
        if (motions.length == 0) {
            return;
        }
        for (int i = 0; i < motions.length; i++) {
            if (isDisplay && visual.advanceDisplay(motions[i], tick)) continue;
            motionOut.reset();
            motions[i].evaluate(tick, effects.baseScale, isDisplay, scratchVec, motionOut);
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

    private void stopInternal(PetAction.StopReason reason) {
        String endedId = currentId;
        PetAction endedSpi = currentSpi;
        currentCompiled = null;
        currentSpi = null;
        currentId = null;
        currentPriority = 0;
        elapsedTick = 0;
        timelineCursor = 0;
        effects.reset();
        visual.clear();
        if (visual.dirty) visual.publish(host);
        if (endedId != null) {
            host.notifyActionState(null, 0);
            try {
                if (endedSpi != null) endedSpi.onEnd(spiCtx, reason);
            } finally {
                host.fireActionEnd(endedId, reason);
            }
        }
    }

    private final class SpiContextView implements PetAction.Context {
        @Override public double ownerX() { return host.ownerX(); }
        @Override public double ownerZ() { return host.ownerZ(); }
        @Override public void offset(double right, double up, double forward) {
            spiMotion.right = right;
            spiMotion.up = up;
            spiMotion.forward = forward;
        }
        @Override public void pose(org.bukkit.entity.Pose pose) {
            visual.pose = pose;
            visual.dirty = true;
        }
        @Override public void equip(org.bukkit.inventory.EquipmentSlot slot, org.bukkit.inventory.@Nullable ItemStack stack) {
            if (stack == null) {
                visual.tempEquipment.remove(slot);
            } else {
                visual.tempEquipment.put(slot, stack.clone());
            }
            visual.dirty = true;
        }
        @Override public void sound(net.kyori.adventure.sound.Sound sound) { host.scene().emitSound(sound); }
        @Override public void particle(org.bukkit.Particle type) {
            effects.emitLocalParticle(
                    new ParticleFx.ParticleSpec(type, null, 24.0D, ParticleBudget.Priority.DECORATIVE),
                    ParticleFx.BurstStyle.SINGLE, 0, 0, 0);
        }
        @Override public ActivePet pet() { return host.pet(); }
        @Override public int tick() { return elapsedTick; }
        @Override public int durationTicks() { return currentSpi != null ? currentSpi.durationTicks() : 0; }
        @Override
        public double progress() {
            int dur = durationTicks();
            return dur <= 0 ? 0.0D : Math.min(1.0D, elapsedTick / (double) dur);
        }
    }

    public void prepareDisplay(SceneSpec base) {
        visual.prepareDisplay(host, base);
    }
}
