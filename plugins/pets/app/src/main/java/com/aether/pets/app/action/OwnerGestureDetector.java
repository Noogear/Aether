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

    /** Output commands emitted by {@link #step} to start or stop reactions/idle actions. */
    public static final class TriggerSignal {
        public @org.jspecify.annotations.Nullable String startActionId;
        public @org.jspecify.annotations.Nullable String stopActionId;
        public boolean idleTriggered;

        void reset() {
            startActionId = null;
            stopActionId = null;
            idleTriggered = false;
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
            if (out.startActionId == null) {
                stepJump(triggers.reactions().impulses().jump(), jumpSeq, sneaking, out);
            }
            if (out.startActionId == null) {
                stepHeadGestures(triggers.reactions().impulses(), yaw, pitch, out);
            }
        }
        stepIdle(triggers.idle(), moved, actionBusy || out.startActionId != null, out);
    }

    /** Evaluates an owner hurt impulse against {@code min-damage} and cooldown. */
    public @org.jspecify.annotations.Nullable String onHurt(ActionTriggers triggers, double damage) {
        ImpulseRule rule = triggers.reactions().impulses().hurt();
        if (!triggers.reactions().enabled() || !rule.enabled() || damage < rule.threshold() || impulseCooldowns[0] > 0) {
            return null;
        }
        impulseCooldowns[0] = rule.cooldownTicks();
        return rule.actions().pick(ThreadLocalRandom.current());
    }

    /** Evaluates an owner attack or arm-swing impulse against {@code include-swing} and cooldown. */
    public @org.jspecify.annotations.Nullable String onAttack(ActionTriggers triggers, boolean isSwing) {
        ImpulseRule rule = triggers.reactions().impulses().attack();
        if (!triggers.reactions().enabled() || !rule.enabled() || (isSwing && !rule.flag()) || impulseCooldowns[1] > 0) {
            return null;
        }
        impulseCooldowns[1] = rule.cooldownTicks();
        return rule.actions().pick(ThreadLocalRandom.current());
    }

    /** Evaluates an owner item-consume impulse against cooldown. */
    public @org.jspecify.annotations.Nullable String onConsume(ActionTriggers triggers) {
        ImpulseRule rule = triggers.reactions().impulses().consume();
        if (!triggers.reactions().enabled() || !rule.enabled() || impulseCooldowns[2] > 0) {
            return null;
        }
        impulseCooldowns[2] = rule.cooldownTicks();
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

    private void stepSustained(
            ActionTriggers.ReactionsConfig reactions,
            boolean sleeping, boolean gliding, boolean swimming,
            boolean sprinting, boolean sneaking, boolean riding,
            TriggerSignal out
    ) {
        SustainedKind desired = pickPriorityState(reactions, sleeping, gliding, swimming, sprinting, sneaking, riding);
        if (activeSustainedKind != null && activeSustainedKind != desired) {
            int idx = activeSustainedKind.ordinal();
            out.stopActionId = activeSustained[idx];
            activeSustained[idx] = null;
            activeSustainedKind = null;
        }
        if (desired == null) {
            for (int i = 0; i < dwellTicks.length; i++) {
                dwellTicks[i] = 0;
            }
            return;
        }
        int idx = desired.ordinal();
        SustainedRule rule = reactions.sustained(desired);
        dwellTicks[idx]++;
        if (activeSustainedKind == null && dwellTicks[idx] >= rule.holdTicks()) {
            String picked = rule.actions().pick(ThreadLocalRandom.current());
            if (picked != null) {
                activeSustained[idx] = picked;
                activeSustainedKind = desired;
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

    private void stepJump(ImpulseRule rule, long jumpSeq, boolean sneaking, TriggerSignal out) {
        boolean rising = jumpSeq > lastJumpSeq;
        lastJumpSeq = jumpSeq;
        if (!rising || !rule.enabled() || jumpCooldown > 0 || (rule.flag() && sneaking)) {
            return;
        }
        String picked = rule.actions().pick(ThreadLocalRandom.current());
        if (picked != null) {
            jumpCooldown = rule.cooldownTicks();
            out.startActionId = picked;
        }
    }

    private void stepHeadGestures(ActionTriggers.ImpulseRules impulses, float yaw, float pitch, TriggerSignal out) {
        if (gestureCooldown > 0) {
            anchorYaw = yaw;
            anchorPitch = pitch;
            return;
        }
        if (detectOscillation(impulses.nod(), pitch - anchorPitch, true, yaw, pitch, out)) {
            return;
        }
        detectOscillation(impulses.shake(), SceneInterpolation.angleDelta(anchorYaw, yaw), false, yaw, pitch, out);
    }

    private boolean detectOscillation(
            ImpulseRule rule, float delta, boolean isNod, float yaw, float pitch, TriggerSignal out
    ) {
        if (!rule.enabled()) {
            return false;
        }
        return isNod
                ? stepPitchOscillation(rule, delta, yaw, pitch, out)
                : stepYawOscillation(rule, delta, yaw, pitch, out);
    }

    private boolean stepPitchOscillation(ImpulseRule rule, float delta, float yaw, float pitch, TriggerSignal out) {
        if (++pitchAge > rule.windowTicks()) {
            pitchReversals = 0;
            pitchDir = 0;
            anchorPitch = pitch;
            pitchAge = 0;
        }
        if (Math.abs(delta) < rule.threshold()) {
            return false;
        }
        int dir = delta > 0.0F ? 1 : -1;
        if (pitchDir != 0 && dir != pitchDir && ++pitchReversals >= 2) {
            resetGestures(yaw, pitch, rule.cooldownTicks());
            out.startActionId = rule.actions().pick(ThreadLocalRandom.current());
            return true;
        }
        pitchDir = dir;
        anchorPitch = pitch;
        pitchAge = 0;
        return false;
    }

    private boolean stepYawOscillation(ImpulseRule rule, float delta, float yaw, float pitch, TriggerSignal out) {
        if (++yawAge > rule.windowTicks()) {
            yawReversals = 0;
            yawDir = 0;
            anchorYaw = yaw;
            yawAge = 0;
        }
        if (Math.abs(delta) < rule.threshold()) {
            return false;
        }
        int dir = delta > 0.0F ? 1 : -1;
        if (yawDir != 0 && dir != yawDir && ++yawReversals >= 2) {
            resetGestures(yaw, pitch, rule.cooldownTicks());
            out.startActionId = rule.actions().pick(ThreadLocalRandom.current());
            return true;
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
