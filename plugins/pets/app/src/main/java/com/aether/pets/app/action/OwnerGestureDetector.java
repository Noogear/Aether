package com.aether.pets.app.action;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ZeroAlloc;
import com.aether.engine.scene.SceneInterpolation;
import com.aether.pets.app.action.ActionTriggers.ImpulseRule;
import com.aether.pets.app.action.ActionTriggers.SustainedKind;
import com.aether.pets.app.action.ActionTriggers.SustainedRule;

import java.util.concurrent.ThreadLocalRandom;

/**
 * Per-pet owner state, head gesture (nod/shake), jump rising-edge, sustained dwell, and idle
 * standstill detector running on {@code ShardedEventLoopGroup} without extra Bukkit move events.
 */
@HotPath
public final class OwnerGestureDetector {

    private static final int PENDING_NONE = 0;
    private static final int PENDING_SUSTAINED = 1;
    private static final int PENDING_JUMP = 2;
    private static final int PENDING_GESTURE = 3;
    private static final int REJECT_BACKOFF_TICKS = 20;

    /** Output commands emitted by {@link #step} to start or stop reactions/idle actions. */
    public static final class TriggerSignal {
        public @org.jspecify.annotations.Nullable String startActionId;
        public @org.jspecify.annotations.Nullable String stopActionId;
        public boolean idleTriggered;
        public int priority;
        public long stopInstance;
        private @org.jspecify.annotations.Nullable SustainedKind requested;
        private int pendingKind;
        private int pendingCooldown;

        void reset() {
            startActionId = null;
            stopActionId = null;
            idleTriggered = false;
            priority = -1;
            requested = null;
            stopInstance = 0;
            pendingKind = PENDING_NONE;
            pendingCooldown = 0;
        }
    }

    private boolean initialized;
    private float anchorPitch;
    private float anchorYaw;
    private int pitchDir;
    private int yawDir;
    private int pitchReversals;
    private int yawReversals;
    private int pitchAge;
    private int yawAge;
    private int gestureCooldown;
    private long lastJumpSeq = -1L;
    private int jumpCooldown;
    private double lastX;
    private double lastY;
    private double lastZ;
    private int idleTicks;
    private int idleAttemptTicks;

    private static final int SUSTAINED_COUNT = SustainedKind.values().length;

    private long instance;
    private final int[] cooldown = new int[SUSTAINED_COUNT];
    private final int[] dwellTicks = new int[SUSTAINED_COUNT];
    private final String[] activeSustained = new String[SUSTAINED_COUNT];
    private @org.jspecify.annotations.Nullable SustainedKind activeSustainedKind;
    private final int[] impulseCooldowns = new int[3]; // 0=hurt, 1=attack, 2=consume

    /** Samples current owner pose/flags and writes reaction start/stop signals into {@code out}. */
    @ZeroAlloc
    public void step(
            ActionTriggers triggers,
            double x, double y, double z, float yaw, float pitch, long jumpSeq,
            boolean sneaking, boolean sprinting, boolean gliding, boolean swimming,
            boolean sleeping, boolean riding, boolean actionBusy,
            TriggerSignal out
    ) {
        out.reset();
        decrementCooldowns();
        if (!initialized) {
            initialize(x, y, z, yaw, pitch, jumpSeq);
            return;
        }
        boolean moved = hasMoved(x, y, z);
        lastX = x;
        lastY = y;
        lastZ = z;
        if (triggers.reactions().enabled()) {
            stepSustained(triggers.reactions(), sleeping, gliding, swimming, sprinting, sneaking, riding, out);
            stepJump(triggers.reactions().impulses().jump(), jumpSeq, sneaking, out.startActionId == null, out);
            if (out.startActionId == null) {
                stepHeadGestures(triggers.reactions().impulses(), yaw, pitch, out);
            }
        } else {
            stopActiveSustained(out);
            lastJumpSeq = jumpSeq;
        }
        stepIdle(triggers.idle(), moved, actionBusy || out.startActionId != null, out);
    }

    /** Advances the selected impulse's cooldown only on the owning shard. */
    public @org.jspecify.annotations.Nullable String trigger(int index, ImpulseRule rule) {
        if (impulseCooldowns[index] > 0) return null;
        impulseCooldowns[index] = rule.cooldownTicks();
        return rule.actions().pick(ThreadLocalRandom.current());
    }

    private void initialize(double x, double y, double z, float yaw, float pitch, long jumpSeq) {
        initialized = true;
        lastX = x;
        lastY = y;
        lastZ = z;
        anchorYaw = yaw;
        anchorPitch = pitch;
        lastJumpSeq = jumpSeq;
    }

    private void decrementCooldowns() {
        if (gestureCooldown > 0) {
            gestureCooldown--;
        }
        if (jumpCooldown > 0) {
            jumpCooldown--;
        }
        for (int i = 0; i < impulseCooldowns.length; i++) {
            if (impulseCooldowns[i] > 0) {
                impulseCooldowns[i]--;
            }
        }
    }

    private boolean hasMoved(double x, double y, double z) {
        double dx = x - lastX;
        double dy = y - lastY;
        double dz = z - lastZ;
        return dx * dx + dy * dy + dz * dz > 0.0009D;
    }

    public void started(TriggerSignal signal, String routedId, long sequence, ActionTriggers triggers) {
        if (signal.pendingKind == PENDING_JUMP) {
            jumpCooldown = Math.max(0, signal.pendingCooldown);
            return;
        }
        if (signal.pendingKind == PENDING_GESTURE) {
            gestureCooldown = Math.max(0, signal.pendingCooldown);
            return;
        }
        if (signal.requested == null) return;
        activeSustainedKind = signal.requested;
        int i = activeSustainedKind.ordinal();
        activeSustained[i] = routedId;
        instance = sequence;
        cooldown[i] = triggers.reactions().sustained(activeSustainedKind).cooldownTicks();
    }

    public void rejected(TriggerSignal signal) {
        if (signal.requested != null) {
            int i = signal.requested.ordinal();
            cooldown[i] = Math.max(cooldown[i], REJECT_BACKOFF_TICKS);
        }
    }

    private void stopActiveSustained(TriggerSignal out) {
        if (activeSustainedKind == null) return;
        int idx = activeSustainedKind.ordinal();
        out.stopInstance = instance;
        out.stopActionId = activeSustained[idx];
        activeSustained[idx] = null;
        activeSustainedKind = null;
    }

    public void ended(long sequence) {
        if (instance == sequence && activeSustainedKind != null) {
            activeSustained[activeSustainedKind.ordinal()] = null;
            activeSustainedKind = null;
        }
    }

    private void stepSustained(
            ActionTriggers.ReactionsConfig reactions,
            boolean sleeping, boolean gliding, boolean swimming,
            boolean sprinting, boolean sneaking, boolean riding,
            TriggerSignal out
    ) {
        SustainedKind desired = pickPriorityState(reactions, sleeping, gliding, swimming, sprinting, sneaking, riding);
        for (int i = 0; i < SUSTAINED_COUNT; i++) {
            if (desired == null || desired.ordinal() != i) dwellTicks[i] = 0;
            if (cooldown[i] > 0) cooldown[i]--;
        }
        if (activeSustainedKind != null && activeSustainedKind != desired) {
            stopActiveSustained(out);
        }
        if (desired == null) return;
        int idx = desired.ordinal();
        SustainedRule rule = reactions.sustained(desired);
        dwellTicks[idx]++;
        if (activeSustainedKind == null && cooldown[idx] == 0 && dwellTicks[idx] >= rule.holdTicks()) {
            String picked = rule.actions().pick(ThreadLocalRandom.current());
            if (picked != null) {
                out.requested = desired;
                out.pendingKind = PENDING_SUSTAINED;
                out.priority = rule.priority();
                out.startActionId = picked;
            }
        }
    }

    private static @org.jspecify.annotations.Nullable SustainedKind pickPriorityState(
            ActionTriggers.ReactionsConfig r,
            boolean sleeping, boolean gliding, boolean swimming,
            boolean sprinting, boolean sneaking, boolean riding
    ) {
        if (sleeping && r.sustained(SustainedKind.SLEEP).enabled()) return SustainedKind.SLEEP;
        if (gliding && r.sustained(SustainedKind.GLIDE).enabled()) return SustainedKind.GLIDE;
        if (swimming && r.sustained(SustainedKind.SWIM).enabled()) return SustainedKind.SWIM;
        if (sprinting && r.sustained(SustainedKind.SPRINT).enabled()) return SustainedKind.SPRINT;
        if (sneaking && r.sustained(SustainedKind.SNEAK).enabled()) return SustainedKind.SNEAK;
        if (riding && r.sustained(SustainedKind.RIDE).enabled()) return SustainedKind.RIDE;
        return null;
    }

    private void stepJump(ImpulseRule rule, long jumpSeq, boolean sneaking, boolean canEmit, TriggerSignal out) {
        boolean rising = jumpSeq > lastJumpSeq;
        lastJumpSeq = jumpSeq;
        if (!canEmit || !rising || !rule.enabled() || jumpCooldown > 0 || (rule.flag() && sneaking)) {
            return;
        }
        String picked = rule.actions().pick(ThreadLocalRandom.current());
        if (picked != null) {
            out.priority = rule.priority();
            out.pendingKind = PENDING_JUMP;
            out.pendingCooldown = rule.cooldownTicks();
            out.startActionId = picked;
        }
    }

    private void stepHeadGestures(ActionTriggers.ImpulseRules impulses, float yaw, float pitch, TriggerSignal out) {
        if (gestureCooldown > 0) {
            anchorYaw = yaw;
            anchorPitch = pitch;
            return;
        }
        if (impulses.nod().enabled() && stepPitchOscillation(impulses.nod(), yaw, pitch, out)) {
            return;
        }
        if (impulses.shake().enabled()) {
            stepYawOscillation(impulses.shake(), yaw, pitch, out);
        }
    }

    private boolean stepPitchOscillation(ImpulseRule rule, float yaw, float pitch, TriggerSignal out) {
        if (++pitchAge > rule.windowTicks()) {
            pitchReversals = 0;
            pitchDir = 0;
            anchorPitch = pitch;
            pitchAge = 0;
            return false;
        }
        float delta = pitch - anchorPitch;
        if (Math.abs(delta) < rule.threshold()) {
            return false;
        }
        int dir = delta > 0.0F ? 1 : -1;
        if (pitchDir != 0 && dir != pitchDir && ++pitchReversals >= 2) {
            String picked = rule.actions().pick(ThreadLocalRandom.current());
            resetGestures(yaw, pitch, 0);
            if (picked != null) {
                out.priority = rule.priority();
                out.pendingKind = PENDING_GESTURE;
                out.pendingCooldown = rule.cooldownTicks();
                out.startActionId = picked;
                return true;
            }
            return false;
        }
        pitchDir = dir;
        anchorPitch = pitch;
        pitchAge = 0;
        return false;
    }

    private boolean stepYawOscillation(ImpulseRule rule, float yaw, float pitch, TriggerSignal out) {
        if (++yawAge > rule.windowTicks()) {
            yawReversals = 0;
            yawDir = 0;
            anchorYaw = yaw;
            yawAge = 0;
            return false;
        }
        float delta = SceneInterpolation.angleDelta(anchorYaw, yaw);
        if (Math.abs(delta) < rule.threshold()) {
            return false;
        }
        int dir = delta > 0.0F ? 1 : -1;
        if (yawDir != 0 && dir != yawDir && ++yawReversals >= 2) {
            String picked = rule.actions().pick(ThreadLocalRandom.current());
            resetGestures(yaw, pitch, 0);
            if (picked != null) {
                out.priority = rule.priority();
                out.pendingKind = PENDING_GESTURE;
                out.pendingCooldown = rule.cooldownTicks();
                out.startActionId = picked;
                return true;
            }
            return false;
        }
        yawDir = dir;
        anchorYaw = yaw;
        yawAge = 0;
        return false;
    }

    private void resetGestures(float yaw, float pitch, int cooldownTicks) {
        pitchReversals = 0;
        yawReversals = 0;
        pitchDir = 0;
        yawDir = 0;
        pitchAge = 0;
        yawAge = 0;
        anchorYaw = yaw;
        anchorPitch = pitch;
        gestureCooldown = Math.max(0, cooldownTicks);
    }

    private void stepIdle(ActionTriggers.IdleTriggers idle, boolean moved, boolean busy, TriggerSignal out) {
        if (!idle.enabled() || moved || busy) {
            idleTicks = 0;
            idleAttemptTicks = 0;
            return;
        }
        if (++idleTicks < idle.delayTicks()) {
            return;
        }
        if (++idleAttemptTicks >= idle.attemptIntervalTicks()) {
            idleAttemptTicks = 0;
            if (idle.chance() >= 1.0D || ThreadLocalRandom.current().nextDouble() < idle.chance()) {
                out.idleTriggered = true;
            }
        }
    }
}
