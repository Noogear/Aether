package com.aether.pets.app.action;

import com.aether.engine.scene.SceneSpec;
import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlNode;
import com.aether.core.contract.HotPath;
import com.aether.core.contract.ZeroAlloc;
import com.aether.core.math.CompiledFormula;
import com.aether.core.math.FastTrig;
import com.aether.engine.scene.SceneInterpolation;
import com.aether.engine.scene.SceneInterpolation.Keyframe3f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.jspecify.annotations.Nullable;

/**
 * Immutable compiled motion track supporting 18 kinematic primitives, ArmorStand limb
 * keyframes, Display gyro transforms, and bytecode-compiled {@code FormulaEngine} expressions.
 */
@HotPath
public final class ActionMotion {

    /** Motion primitive selector. */
    public enum Kind {
        OFFSET, HOP, LUNGE, ORBIT, FIGURE_EIGHT, SPIN, SWAY, SHIVER, NOD_SHAKE,
        HELIX_ASCENT, SWOOP_DIVE, BACKFLIP_ARC, ZIGZAG_DART, SPRING_BOUNCE,
        KEYFRAMES, LIMB_KEYFRAMES, DISPLAY_GYRO, EXPR
    }

    /** Active tick window and linear fade lengths. */
    record Window(int fromTick, int toTick, int fadeIn, int fadeOut) {
        Window {
            if (fromTick < 0 || toTick <= fromTick || fadeIn < 0 || fadeOut < 0) {
                throw new IllegalArgumentException(
                        "Invalid motion window: from=" + fromTick + ", to=" + toTick + ", fadeIn=" + fadeIn + ", fadeOut=" + fadeOut);
            }
        }
    }

    /** Pre-scaled primitive kinematic parameters. */
    record Params(double a, double b, double c, double d, double e, double f) {
        static final Params ZERO = new Params(0, 0, 0, 0, 0, 0);
    }

    /** Optional keyframe, limb, or compiled formula attachments. */
    record Extra(
            ActionOp.@Nullable LimbPart limb,
            Keyframe3f @Nullable [] frames,
            @Nullable CompiledFormula right,
            @Nullable CompiledFormula up,
            @Nullable CompiledFormula forward,
            @Nullable CompiledFormula yaw,
            @Nullable CompiledFormula pitch
    ) {
        static final Extra NONE = new Extra(null, null, null, null, null, null, null);
    }

    /** Reusable per-tick motion evaluation sink avoiding heap allocations on shard ticks. */
    public static final class MotionOutput {
        public double right, up, forward;
        public float yaw, pitch;
        public boolean limbUpdated;
        public ActionOp.@Nullable LimbPart limbPart;
        public float limbX, limbY, limbZ;
        public boolean displayUpdated;
        public float dispScale, dispRotY, dispRotW;
        public int dispInterp;

        public void reset() {
            right = up = forward = 0.0D;
            yaw = pitch = 0.0F;
            limbUpdated = false;
            limbPart = null;
            displayUpdated = false;
        }
    }

    private static final double TAU = Math.PI * 2.0D;

    private final Kind kind;
    private final Window window;
    private final Params p;
    private final Extra extra;
    private final double invSpan;
    private final double invFadeIn;
    private final double invFadeOut;

    ActionMotion(Kind kind, Window window, Params params, Extra extra) {
        this.kind = kind;
        this.window = window;
        this.p = params;
        this.extra = extra;
        this.invSpan = 1.0D / (window.toTick() - window.fromTick());
        this.invFadeIn = window.fadeIn() > 0 ? 1.0D / window.fadeIn() : 1.0D;
        this.invFadeOut = window.fadeOut() > 0 ? 1.0D / window.fadeOut() : 1.0D;
    }

    public Kind kind() { return kind; }

    /** Decodes one YAML {@code motion} entry using {@link ActionMotionParser}. */
    public static @Nullable ActionMotion compile(
            String actionId, YamlNode.Mapping node, int defaultEnd, ConfigDiagnostics diag
    ) {
        return ActionMotionParser.compile(actionId, node, defaultEnd, diag);
    }

    /** Evaluates this segment into {@code out} without allocating heap objects. */
    @ZeroAlloc
    public void evaluate(int elapsedTick, float baseScale, boolean isDisplay, Vector3f scratch, MotionOutput out) {
        if (elapsedTick < window.fromTick() || elapsedTick >= window.toTick()) {
            return;
        }
        int local = elapsedTick - window.fromTick();
        int remain = window.toTick() - elapsedTick;
        double env = 1.0D;
        if (window.fadeIn() > 0 && local < window.fadeIn()) {
            env = local * invFadeIn;
        }
        if (window.fadeOut() > 0 && remain < window.fadeOut()) {
            double outEnv = remain * invFadeOut;
            if (outEnv < env) {
                env = outEnv;
            }
        }
        double prog = local * invSpan;
        dispatch(local, prog, env, baseScale, isDisplay, scratch, out);
    }

    private void dispatch(
            int local, double prog, double env, float baseScale, boolean isDisplay, Vector3f scratch, MotionOutput out
    ) {
        switch (kind) {
            case OFFSET -> {
                out.right += p.a * env;
                out.up += p.b * env;
                out.forward += p.c * env;
                out.yaw += (float) (p.d * env);
                out.pitch += (float) (p.e * env);
            }
            case HOP -> applyHop(prog, out);
            case LUNGE -> applyLunge(prog, out);
            case ORBIT -> applyOrbit(prog, env, out);
            case FIGURE_EIGHT -> applyFigureEight(prog, env, out);
            case SPIN -> applySpin(prog, env, out);
            case SWAY -> applySway(local, env, out);
            case SHIVER -> applyShiver(local, prog, env, out);
            case NOD_SHAKE -> applyNodShake(prog, env, out);
            case HELIX_ASCENT -> applyHelix(prog, env, out);
            case SWOOP_DIVE -> applySwoop(prog, env, out);
            case BACKFLIP_ARC -> applyBackflip(prog, env, out);
            case ZIGZAG_DART -> applyZigzag(prog, out);
            case SPRING_BOUNCE -> applySpringBounce(prog, out);
            case KEYFRAMES -> applyKeyframes(local, scratch, out);
            case LIMB_KEYFRAMES -> applyLimbKeyframes(local, scratch, out);
            case DISPLAY_GYRO -> applyDisplayGyro(local, prog, baseScale, isDisplay, out);
            case EXPR -> applyExpr(local, prog, env, out);
        }
    }

    private void applyHop(double prog, MotionOutput out) {
        double arc = Math.abs(FastTrig.sin(prog * p.b));
        out.up += p.a * arc;
        out.forward += p.c * arc;
        out.yaw += (float) (prog * p.d);
    }

    private void applyLunge(double prog, MotionOutput out) {
        double arc = FastTrig.sin(prog * Math.PI);
        out.right += p.a * arc;
        out.up += p.b * arc;
        out.forward += p.c * arc;
        out.pitch += (float) (p.d * arc);
    }

    private void applyOrbit(double prog, double env, MotionOutput out) {
        double theta = prog * p.c;
        double r = p.a * env;
        out.right += FastTrig.cos(theta) * r;
        out.up += (p.e + p.b * FastTrig.sin(theta * 2.0D)) * env;
        out.forward += FastTrig.sin(theta) * r;
        out.yaw += (float) (prog * 360.0D * p.d);
    }

    private void applyFigureEight(double prog, double env, MotionOutput out) {
        double theta = prog * TAU;
        out.right += FastTrig.sin(theta) * p.a * env;
        out.up += FastTrig.sin(theta * 2.0D) * p.b * env;
        out.forward += FastTrig.sin(theta * 2.0D) * p.c * env;
        if (p.d != 0.0D) {
            out.yaw += (float) (-Math.toDegrees(Math.atan2(FastTrig.cos(theta) * p.a, FastTrig.cos(theta * 2.0D) * p.c * 2.0D)) * env);
        }
    }

    private void applySpin(double prog, double env, MotionOutput out) {
        double envRot = (window.fadeIn() > 0 || window.fadeOut() > 0) ? env : 1.0D;
        out.yaw += (float) (prog * p.a);
        out.pitch += (float) (p.b * FastTrig.sin(prog * Math.PI));
        if (p.c != 0.0D) {
            out.up += p.c * envRot * FastTrig.sin(prog * Math.PI);
        }
    }

    private void applySway(int local, double env, MotionOutput out) {
        double s = FastTrig.sin(local * p.d) * env;
        out.right += p.a * s;
        out.up += Math.abs(s) * p.b;
        out.forward += p.c * s;
        out.yaw += (float) (p.e * s);
        out.pitch += (float) (p.f * FastTrig.cos(local * p.d) * env);
    }

    private void applyShiver(int local, double prog, double env, MotionOutput out) {
        int step = p.f > 1.0D ? (local / (int) p.f) : local;
        double sign = (step & 1) == 0 ? env : -env;
        out.right += p.a * sign;
        out.up += Math.abs(p.b) * FastTrig.sin(prog * Math.PI);
        out.forward += p.c * sign;
        out.yaw += (float) (p.d * sign);
        out.pitch += (float) (p.e * sign);
    }

    private void applyNodShake(double prog, double env, MotionOutput out) {
        double wave = FastTrig.sin(prog * p.c) * env;
        out.up += Math.abs(wave) * p.d;
        out.yaw += (float) (p.a * wave);
        out.pitch += (float) (p.b * wave);
    }

    private void applyHelix(double prog, double env, MotionOutput out) {
        double bell = FastTrig.sin(prog * Math.PI);
        double theta = prog * p.c;
        double r = p.a * bell * env;
        out.right += FastTrig.cos(theta) * r;
        out.up += p.b * bell;
        out.forward += FastTrig.sin(theta) * r;
        out.yaw += (float) (prog * p.d);
        out.pitch += (float) (p.e * bell);
    }

    private void applySwoop(double prog, double env, MotionOutput out) {
        double theta = prog * TAU;
        out.right += FastTrig.sin(theta * 0.5D) * p.c * env;
        out.up += -p.a * (1.0D - FastTrig.cos(theta)) * 0.5D * env;
        out.forward += FastTrig.sin(theta) * p.b * env;
        out.pitch += (float) (FastTrig.sin(theta) * p.d * env);
    }

    private void applyBackflip(double prog, double env, MotionOutput out) {
        double doubleWave = FastTrig.sin(prog * TAU);
        out.up += p.a * FastTrig.sin(prog * Math.PI);
        out.forward += -p.b * doubleWave * env;
        out.yaw += (float) (prog * p.c);
        out.pitch += (float) (-p.d * doubleWave);
    }

    private void applyZigzag(double prog, MotionOutput out) {
        double bell = FastTrig.sin(prog * Math.PI);
        double zig = FastTrig.sin(prog * p.d) * bell;
        out.right += p.a * zig;
        out.up += p.b * bell;
        out.forward += p.c * bell;
        out.yaw += (float) (p.e * zig);
        out.pitch += (float) (p.f * bell);
    }

    private void applySpringBounce(double prog, MotionOutput out) {
        double env = Math.exp(-p.c * prog) * Math.max(0.0D, 1.0D - prog);
        out.up += p.a * Math.abs(FastTrig.sin(prog * p.b)) * env;
        out.pitch += (float) (p.d * FastTrig.cos(prog * p.b) * env);
    }

    private void applyKeyframes(int local, Vector3f scratch, MotionOutput out) {
        if (extra.frames != null) {
            SceneInterpolation.sampleVec3(extra.frames, local, SceneInterpolation.Easing.LINEAR, scratch);
            out.right += scratch.x;
            out.up += scratch.y;
            out.forward += scratch.z;
        }
    }

    private void applyLimbKeyframes(int local, Vector3f scratch, MotionOutput out) {
        if (extra.limb != null && extra.frames != null && (local & 1) == 0) {
            SceneInterpolation.sampleVec3(extra.frames, local, SceneInterpolation.Easing.LINEAR, scratch);
            out.limbUpdated = true;
            out.limbPart = extra.limb;
            out.limbX = scratch.x;
            out.limbY = scratch.y;
            out.limbZ = scratch.z;
        }
    }

    private void applyDisplayGyro(int local, double prog, float baseScale, boolean isDisplay, MotionOutput out) {
        if ((local & 3) != 0) {
            return;
        }
        if (isDisplay) {
            double half = prog * p.b * 0.5D;
            out.displayUpdated = true;
            out.dispScale = baseScale * (1.0F + (float) (p.a * FastTrig.sin(prog * p.c * TAU)));
            out.dispRotY = (float) FastTrig.sin(half);
            out.dispRotW = (float) FastTrig.cos(half);
            out.dispInterp = 4;
        } else {
            out.yaw += (float) Math.toDegrees(prog * p.b);
        }
    }

    private void applyExpr(int local, double prog, double env, MotionOutput out) {
        if (extra.right != null) {
            out.right += extra.right.evaluate(local, prog, env);
        }
        if (extra.up != null) {
            out.up += extra.up.evaluate(local, prog, env);
        }
        if (extra.forward != null) {
            out.forward += extra.forward.evaluate(local, prog, env);
        }
        if (extra.yaw != null) {
            out.yaw += (float) extra.yaw.evaluate(local, prog, env);
        }
        if (extra.pitch != null) {
            out.pitch += (float) extra.pitch.evaluate(local, prog, env);
        }
    }

    static final int MAX_PREBAKED_TICKS = 2_400;

    SceneSpec @Nullable [] displayFrames(SceneSpec base, Vector3fc baseScale) {
        int span = window.toTick() - window.fromTick();
        if (window.toTick() == Integer.MAX_VALUE || span <= 0 || span > MAX_PREBAKED_TICKS) {
            return null;
        }
        var out = new MotionOutput();
        var frames = new SceneSpec[(span + 3) / 4];
        Vector3f scaled = new Vector3f();
        Quaternionf rot = new Quaternionf();
        for (int i = 0; i < frames.length; i++) {
            int local = i * 4;
            applyDisplayGyro(local, local * invSpan, 1.0F, true, out);
            scaled.set(baseScale).mul(out.dispScale);
            rot.set(0.0F, out.dispRotY, 0.0F, out.dispRotW);
            frames[i] = base.withDisplayTransform(scaled, rot, out.dispInterp);
        }
        return frames;
    }

    int frameIndex(int tick) {
        int local = tick - window.fromTick();
        return local >= 0 && tick < window.toTick() && (local & 3) == 0 ? local / 4 : -1;
    }
}
