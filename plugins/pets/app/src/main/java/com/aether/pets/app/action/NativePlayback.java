package com.aether.pets.app.action;

import com.aether.core.math.FastTrig;
import com.aether.engine.particle.ParticleFx;
import com.aether.engine.scene.SceneAction;
import com.aether.engine.scene.SceneInterpolation;
import com.aether.engine.spatial.PlayerPose;
import com.aether.pets.app.action.ActionDslCompiler.CompiledAction;
import com.aether.pets.app.action.ActionDslCompiler.NativeSpec;
import org.bukkit.entity.EntityType;

import java.util.UUID;

import com.aether.pets.app.action.ActionStateMachine.FrameOutput;

/** Per-playback target tracking and native visual effects. Called on the owning shard. */
final class NativePlayback {
    private final ActionHost host;
    final EntityType entityType;
    final float baseScale;
    private final PlayerPose scanPose = new PlayerPose();
    private final java.util.function.Consumer<UUID> candidate = this::visit;
    private double bestDistSq;
    private boolean hasLookTarget;
    private double lookTargetX;
    private double lookTargetY;
    private double lookTargetZ;

    NativePlayback(ActionHost host) {
        this.host = host;
        var definition = host.template().definition();
        entityType = definition.appearance().entityType();
        baseScale = (float) definition.visual().scale();
    }

    void reset() { hasLookTarget = false; }

    void evaluateNative(CompiledAction action, int tick, FrameOutput out) {
        NativeSpec spec = action.timeline().nativeSpec();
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
        if (phase >= strike && phase < strike + dash.recoverTicks()) {
            double recovery = 1.0 - (phase - strike) / (double) dash.recoverTicks();
            out.pitch += (float) (10.0 * recovery);
            out.forward += Math.min(dash.lungeAhead(), dash.lungeDistance()) * 0.15 * recovery;
        }
        if (phase < strike) {
            if (phase == Math.min(2, strike - 1)) {
                host.scene().triggerAction(0, SceneAction.swingMainHand());
                if (dash.strikeSound() != null) {
                    host.scene().emitSound(dash.strikeSound());
                }
                if (dash.strikeParticle() != null) {
                    emitLocalParticle(dash.strikeParticle(), ParticleFx.BurstStyle.SINGLE, 0.0D, 0.25D, 0.65D);
                }
            }
            double residual = Math.max(0.0D, 1.0D - phase / 3.0D);
            double lunge = FastTrig.sin((phase / (double) Math.max(1, strike)) * Math.PI) * Math.min(dash.lungeDistance(), dash.lungeAhead());
            out.up += 0.18D * residual;
            out.forward += lunge - 0.22D * residual;
            out.pitch += (float) (-16.0D * residual);
        }
    }

    void acquireNearestPlayerTarget(double radius) {
        double rx = host.renderX();
        double ry = host.renderY();
        double rz = host.renderZ();
        bestDistSq = radius * radius;
        host.spatial().forEachTrackedInRadius(host.worldId(), rx, rz, radius, candidate);
    }

    private void visit(UUID candidateId) {
        UUID owner = host.pet().ownerUuid();
        if (candidateId.equals(owner) || !host.actions().visible(owner, candidateId)) return;
        double rx = host.renderX(), ry = host.renderY(), rz = host.renderZ();
            if (!host.spatial().readPose(candidateId, scanPose) || !host.worldId().equals(scanPose.worldId())) {
                return;
            }
            double dx = scanPose.x() - rx;
            double dy = scanPose.y() + 1.4D - ry;
            double dz = scanPose.z() - rz;
            double dSq = dx * dx + dy * dy + dz * dz;
            if (dSq < bestDistSq) {
                bestDistSq = dSq;
                hasLookTarget = true;
                lookTargetX = scanPose.x();
                lookTargetY = scanPose.y() + 1.4D;
                lookTargetZ = scanPose.z();
            }
    }

    void emitLocalParticle(
            ParticleFx.ParticleSpec spec, ParticleFx.BurstStyle style, double right, double up, double forward
    ) {
        double rad = Math.toRadians(host.baseBodyYaw());
        double sin = FastTrig.sin(rad);
        double cos = FastTrig.cos(rad);
        double wx = host.renderX() + FastTrig.localToWorldX(sin, cos, right, forward);
        double wy = host.renderY() + up;
        double wz = host.renderZ() + FastTrig.localToWorldZ(sin, cos, right, forward);
        host.scene().emitParticle(wx, wy, wz, spec, style);
    }

    void executeOp(ActionHost.ActionVisualState visual, ActionOp op, double extraX, double extraY, double extraZ) {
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
            case ActionOp.EquipOp equip -> visual.applyEquip(equip, host.actions());
            case ActionOp.LimbOp limb -> visual.applyLimb(host, limb.part(), limb.x(), limb.y(), limb.z());
            case ActionOp.DisplayOp disp -> visual.applyDisplay(disp, baseScale);
        }
    }
}
