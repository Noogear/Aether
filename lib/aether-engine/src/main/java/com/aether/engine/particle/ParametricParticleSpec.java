package com.aether.engine.particle;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlNode;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.math.CompiledFormula;
import com.aether.core.math.FormulaEngine;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;

/**
 * Compiled parametric 3D particle trajectory driven by {@link FormulaEngine} expressions
 * over fixed variables {@code (t, p, i, n, r)} and immutable {@link Frame} transforms.
 */
@ThreadSafe
public record ParametricParticleSpec(
        CompiledFormula x,
        CompiledFormula y,
        CompiledFormula z,
        double maxExtent,
        boolean closedLoop
) {
    /** Fixed variable signature exposed to trajectory formulas: time, progress, index, count, scale. */
    public static final List<String> VARIABLES = List.of("t", "p", "i", "n", "r");

    /** Default bounding radius in blocks when callers omit an explicit extent. */
    public static final double DEFAULT_MAX_EXTENT = 4.0D;

    /**
     * World-space origin, optional Y-axis yaw rotation (radians), elapsed time, and radius scale
     * supplied for a single parametric emission frame.
     */
    public record Frame(double cx, double cy, double cz, double yawRadians, double time, double scale) {
        public Frame {
            requireFinite(cx, "cx");
            requireFinite(cy, "cy");
            requireFinite(cz, "cz");
            requireFinite(yawRadians, "yawRadians");
            requireFinite(time, "time");
            requireFinite(scale, "scale");
        }

        /** Creates an unrotated frame at unit scale. */
        public static Frame at(double cx, double cy, double cz, double time) {
            return new Frame(cx, cy, cz, 0.0D, time, 1.0D);
        }

        /** Creates an unrotated frame with explicit radius scale {@code r}. */
        public static Frame at(double cx, double cy, double cz, double time, double scale) {
            return new Frame(cx, cy, cz, 0.0D, time, scale);
        }

        /** Creates a yaw-oriented frame with explicit radius scale {@code r}. */
        public static Frame oriented(double cx, double cy, double cz, double yawRadians, double time, double scale) {
            return new Frame(cx, cy, cz, yawRadians, time, scale);
        }
    }

    public ParametricParticleSpec {
        Objects.requireNonNull(x, "x");
        Objects.requireNonNull(y, "y");
        Objects.requireNonNull(z, "z");
        validateVariables("x", x);
        validateVariables("y", y);
        validateVariables("z", z);
        if (!Double.isFinite(maxExtent) || maxExtent < 0.0D) {
            throw new IllegalArgumentException("maxExtent must be finite and >= 0: " + maxExtent);
        }
    }

    /** Compiles an open parametric trajectory with {@link #DEFAULT_MAX_EXTENT}. */
    public static ParametricParticleSpec compile(String xExpr, String yExpr, String zExpr) {
        return compile(xExpr, yExpr, zExpr, DEFAULT_MAX_EXTENT, false);
    }

    /** Compiles a NaN-safe parametric trajectory over {@link #VARIABLES}. */
    public static ParametricParticleSpec compile(
            String xExpr, String yExpr, String zExpr, double maxExtent, boolean closedLoop
    ) {
        CompiledFormula fx = FormulaEngine.compileSafe(Objects.requireNonNull(xExpr, "xExpr"), VARIABLES);
        CompiledFormula fy = FormulaEngine.compileSafe(Objects.requireNonNull(yExpr, "yExpr"), VARIABLES);
        CompiledFormula fz = FormulaEngine.compileSafe(Objects.requireNonNull(zExpr, "zExpr"), VARIABLES);
        return new ParametricParticleSpec(fx, fy, fz, maxExtent, closedLoop);
    }

    /** Returns a declarative {@link YamlCodec} decoding {@code x}, {@code y}, {@code z}, {@code max-extent}, and {@code closed-loop}. */
    public static YamlCodec<ParametricParticleSpec> codec() {
        YamlCodec<CompiledFormula> axisCodec = ParametricParticleSpec::decodeAxis;
        CompiledFormula zero = FormulaEngine.compileSafe("0", VARIABLES);
        return YamlCodec.record(
                axisCodec.optional("x", zero),
                axisCodec.optional("y", zero),
                axisCodec.optional("z", zero),
                YamlCodec.doubleRange(0.0D, 64.0D).optional("max-extent", DEFAULT_MAX_EXTENT),
                YamlCodec.BOOL.optional("closed-loop", false),
                ParametricParticleSpec::new
        );
    }

    double effectiveRadius(double baseViewRadius, double scale) {
        return Math.max(baseViewRadius, Math.abs(scale) * maxExtent + 16.0D);
    }

    private static @Nullable CompiledFormula decodeAxis(YamlNode node, ConfigDiagnostics diag) {
        if (!(node instanceof YamlNode.Scalar scalar)) {
            diag.error(node.span(), node.path(), "Expected formula string or number");
            return null;
        }
        try {
            CompiledFormula compiled = FormulaEngine.compileSafe(scalar.asString(), VARIABLES);
            validateVariables(node.path(), compiled);
            return compiled;
        } catch (IllegalArgumentException ex) {
            diag.error(node.span(), node.path(), "Invalid trajectory formula: " + ex.getMessage());
            return null;
        }
    }

    private static void validateVariables(String axis, CompiledFormula formula) {
        if (formula.variableCount() > VARIABLES.size()) {
            String unknown = formula.variableNames().get(VARIABLES.size());
            throw new IllegalArgumentException(
                    "Unsupported variable '" + unknown + "' in trajectory axis '" + axis + "'; allowed: " + VARIABLES
            );
        }
    }

    private static void requireFinite(double value, String name) {
        if (!Double.isFinite(value)) {
            throw new IllegalArgumentException(name + " must be finite: " + value);
        }
    }
}
