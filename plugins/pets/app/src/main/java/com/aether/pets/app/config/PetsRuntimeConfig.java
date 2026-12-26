package com.aether.pets.app.config;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlNode;
import com.aether.pets.api.PetMode;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlFieldReader;
import com.aether.pets.api.PetDefinition;
import org.jspecify.annotations.Nullable;

/**
 * Navigation, head-mount, and performance tuning sections for {@code AetherPets}.
 */
public record PetsRuntimeConfig(
        MovementConfig movement,
        HeadMountConfig headMount,
        PerformanceConfig performance
) {
    /** Double-precision 3D offset vector. */
    public record Vec3d(double x, double y, double z) {
        public static final Vec3d DEFAULT_SHOULDER = new Vec3d(0.9D, 0.35D, -0.75D);
    }

    /** Comfort-hover hysteresis radii enforcing {@code personalRadius <= stopRadius <= comfortRadius}. */
    public record HoverRadii(double comfortRadius, double stopRadius, double personalRadius) {
        public static final HoverRadii DEFAULT = new HoverRadii(2.2D, 1.5D, 0.85D);

        public HoverRadii {
            if (!Double.isFinite(comfortRadius) || comfortRadius < 0.0D
                    || !Double.isFinite(stopRadius) || stopRadius < 0.0D
                    || !Double.isFinite(personalRadius) || personalRadius < 0.0D) {
                throw new IllegalArgumentException(
                        "Radii must be finite and >= 0: " + comfortRadius + ", " + stopRadius + ", " + personalRadius);
            }
            if (stopRadius > comfortRadius) {
                throw new IllegalArgumentException("stopRadius (" + stopRadius + ") > comfortRadius (" + comfortRadius + ")");
            }
            if (personalRadius > stopRadius) {
                throw new IllegalArgumentException("personalRadius (" + personalRadius + ") > stopRadius (" + stopRadius + ")");
            }
        }
    }

    /** Critically-damped spring locomotion parameters. */
    public record SpringTuning(double maxSpeed, double stiffness, double damping) {
        public static final SpringTuning DEFAULT = new SpringTuning(11.0D, 26.0D, 9.8D);
    }

    /** Vertical sinusoidal breathing drift parameters. */
    public record BobbingTuning(double amplitude, double frequency) {
        public static final BobbingTuning DEFAULT = new BobbingTuning(0.14D, 0.12D);
    }

    /** Floating follow locomotion and obstacle avoidance parameters. */
    public record MovementConfig(
            HoverRadii radii,
            Vec3d shoulderOffset,
            SpringTuning spring,
            BobbingTuning bobbing,
            double avoidanceStrength,
            double teleportDistance,
            int idleDelayTicks
    ) {
        public static final MovementConfig DEFAULT = new MovementConfig(
                HoverRadii.DEFAULT, Vec3d.DEFAULT_SHOULDER, SpringTuning.DEFAULT, BobbingTuning.DEFAULT,
                16.0D, 24.0D, 20
        );

        /** Merges per-pet visual shoulder offset and movement overrides onto this global config. */
        public MovementConfig withOverrides(
                PetDefinition.VisualSpec visual, PetDefinition.MovementOverride override
        ) {
            double comfort = override.comfortRadius() != null ? override.comfortRadius() : radii.comfortRadius();
            double stop = override.stopRadius() != null ? override.stopRadius() : radii.stopRadius();
            double personal = override.personalRadius() != null ? override.personalRadius() : radii.personalRadius();
            double amp = override.bobbingAmplitude() != null ? override.bobbingAmplitude() : bobbing.amplitude();
            double freq = override.bobbingFrequency() != null ? override.bobbingFrequency() : bobbing.frequency();
            Vec3d offset = new Vec3d(visual.shoulderX(), visual.shoulderY(), visual.shoulderZ());
            return new MovementConfig(
                    new HoverRadii(comfort, stop, personal),
                    offset,
                    spring,
                    new BobbingTuning(amp, freq),
                    avoidanceStrength,
                    teleportDistance,
                    idleDelayTicks
            );
        }
    }

    /** Head-mount scaling and owner visibility tuning. */
    public record HeadMountConfig(
            double scaleMultiplier,
            boolean hideFromOwner
    ) {
        public static final HeadMountConfig DEFAULT = new HeadMountConfig(0.85D, false);
    }

    /** Per-viewer crowd cap and distance-tiered movement LOD for pet scenes. */
    public record CrowdConfig(
            int maxVisibleOtherPets,
            double farMoveRadius,
            int farMoveIntervalTicks
    ) {
        public static final CrowdConfig DEFAULT = new CrowdConfig(24, 16.0D, 4);

        public CrowdConfig {
            if (maxVisibleOtherPets < 0) {
                throw new IllegalArgumentException("maxVisibleOtherPets must be >= 0: " + maxVisibleOtherPets);
            }
            if (!Double.isFinite(farMoveRadius) || farMoveRadius < 1.0D) {
                throw new IllegalArgumentException("farMoveRadius must be finite and >= 1.0: " + farMoveRadius);
            }
            if (farMoveIntervalTicks < 1) {
                throw new IllegalArgumentException("farMoveIntervalTicks must be >= 1: " + farMoveIntervalTicks);
            }
        }
    }

    /** Viewer radius, crowd/LOD throttling, epsilon gates, and periodic autosave interval. */
    public record PerformanceConfig(
            double viewDistance,
            CrowdConfig crowd,
            int lodIdleIntervalTicks,
            double moveEpsilon,
            double rotationEpsilon,
            int forceTeleportIntervalTicks,
            long autoSaveIntervalMs
    ) {
        public static final PerformanceConfig DEFAULT = new PerformanceConfig(
                36.0D, CrowdConfig.DEFAULT, 2, 0.002D, 1.0D, 40, 60_000L
        );
    }

    private static final YamlCodec<Vec3d> VEC3D_CODEC = YamlCodec.record(
            YamlCodec.doubleRange(-8.0D, 8.0D).optional("x", 0.9D),
            YamlCodec.doubleRange(-8.0D, 8.0D).optional("y", 0.35D),
            YamlCodec.doubleRange(-8.0D, 8.0D).optional("z", -0.75D),
            Vec3d::new
    );

    private static final YamlCodec<MovementConfig> MOVEMENT_CODEC = YamlCodec.mapping(
            "Expected YAML mapping for movement", r -> {
                double comfort = r.opt("comfort-radius", YamlCodec.doubleRange(0.2D, 16.0D), 2.2D);
                double stop = r.opt("stop-radius", YamlCodec.doubleRange(0.1D, 16.0D), 1.5D);
                double personal = r.opt("personal-radius", YamlCodec.doubleRange(0.0D, 12.0D), 0.85D);
                Vec3d shoulder = r.opt("shoulder-offset", VEC3D_CODEC, Vec3d.DEFAULT_SHOULDER);
                SpringTuning spring = new SpringTuning(
                        r.opt("max-speed", YamlCodec.doubleRange(0.5D, 64.0D), 11.0D),
                        r.opt("spring-stiffness", YamlCodec.doubleRange(1.0D, 200.0D), 26.0D),
                        r.opt("spring-damping", YamlCodec.doubleRange(0.1D, 100.0D), 9.8D)
                );
                BobbingTuning bobbing = new BobbingTuning(
                        r.opt("bobbing-amplitude", YamlCodec.doubleRange(0.0D, 2.0D), 0.14D),
                        r.opt("bobbing-frequency", YamlCodec.doubleRange(0.0D, 2.0D), 0.12D)
                );
                double avoid = r.opt("avoidance-strength", YamlCodec.doubleRange(0.0D, 100.0D), 16.0D);
                double tpDist = r.opt("teleport-distance", YamlCodec.doubleRange(4.0D, 128.0D), 24.0D);
                int idleTicks = r.opt("idle-delay-ticks", YamlCodec.intRange(0, 1_200), 20);
                r.warnUnknownKeys();
                if (!validateRadii(r.mapping(), comfort, stop, personal, r.diagnostics())) {
                    return null;
                }
                HoverRadii radii = new HoverRadii(comfort, stop, personal);
                return new MovementConfig(radii, shoulder, spring, bobbing, avoid, tpDist, idleTicks);
            }
    );

    private static final YamlCodec<HeadMountConfig> HEAD_MOUNT_CODEC = YamlCodec.record(
            YamlCodec.doubleRange(0.1D, 4.0D).optional("scale-multiplier", 0.85D),
            YamlCodec.BOOL.optional("hide-from-owner", false),
            HeadMountConfig::new
    );

    private static final YamlCodec<PerformanceConfig> PERFORMANCE_CODEC = YamlCodec.mapping(
            "Expected YAML mapping for performance", r -> {
                double viewDist = r.opt("view-distance", YamlCodec.doubleRange(8.0D, 128.0D), 36.0D);
                int maxVisible = r.opt("max-visible-other-pets", YamlCodec.intRange(0, 512), 24);
                double farRadius = r.opt("far-move-radius", YamlCodec.doubleRange(4.0D, 128.0D), 16.0D);
                int farInterval = r.opt("far-move-interval-ticks", YamlCodec.intRange(1, 20), 4);
                int lodIdle = r.opt("lod-idle-interval-ticks", YamlCodec.intRange(1, 20), 2);
                double moveEps = r.opt("move-epsilon", YamlCodec.doubleRange(0.0D, 1.0D), 0.002D);
                double rotEps = r.opt("rotation-epsilon", YamlCodec.doubleRange(0.0D, 45.0D), 1.0D);
                int forceTp = r.opt("force-teleport-interval-ticks", YamlCodec.intRange(0, 1_200), 40);
                int autoSaveSec = r.opt("auto-save-interval-seconds", YamlCodec.intRange(0, 3_600), 60);
                r.warnUnknownKeys();
                CrowdConfig crowd = new CrowdConfig(maxVisible, farRadius, farInterval);
                return new PerformanceConfig(viewDist, crowd, lodIdle, moveEps, rotEps, forceTp, autoSaveSec * 1_000L);
            }
    );

    static PetsRuntimeConfig decodeSections(YamlFieldReader root) {
        return new PetsRuntimeConfig(
                root.opt("movement", MOVEMENT_CODEC, MovementConfig.DEFAULT),
                root.opt("head-mount", HEAD_MOUNT_CODEC, HeadMountConfig.DEFAULT),
                root.opt("performance", PERFORMANCE_CODEC, PerformanceConfig.DEFAULT)
        );
    }

    private static boolean validateRadii(
            YamlNode.Mapping node,
            double comfort,
            double stop,
            double personal,
            ConfigDiagnostics diag
    ) {
        boolean valid = true;
        if (stop > comfort) {
            diag.error(node.span(), node.fullPath("stop-radius"),
                    "stop-radius (" + stop + ") must be <= comfort-radius (" + comfort + ")");
            valid = false;
        }
        if (personal > stop) {
            diag.error(node.span(), node.fullPath("personal-radius"),
                    "personal-radius (" + personal + ") must be <= stop-radius (" + stop + ")");
            valid = false;
        }
        return valid;
    }

    /** Position and follow overrides bound to the containing template. */
    public record ParsedMovement(
            PetDefinition.MovementOverride override, double heightOffset, double sx, double sy, double sz
    ) {}

    public static ParsedMovement parseMovementOverride(
            YamlNode.@Nullable Mapping node, PetsConfig config, ConfigDiagnostics diag
    ) {
        var defaults = config.runtime().movement();
        var shDefault = defaults.shoulderOffset();
        if (node == null) {
            return new ParsedMovement(PetDefinition.MovementOverride.NONE, 0.0D, shDefault.x(), shDefault.y(), shDefault.z());
        }
        YamlFieldReader r = node.reader(diag);
        PetMode mode = r.optNullable("follow-mode", PetsCoreConfig::decodePetMode);
        double hOff = r.opt("height-offset", YamlCodec.doubleRange(-8.0D, 8.0D), 0.0D);
        double sx = shDefault.x();
        double sy = shDefault.y();
        double sz = shDefault.z();
        YamlNode.Mapping sh = r.optMapping("shoulder-offset");
        if (sh != null) {
            YamlFieldReader shr = sh.reader(diag);
            sx = shr.opt("x", YamlCodec.doubleRange(-8.0D, 8.0D), sx);
            sy = shr.opt("y", YamlCodec.doubleRange(-8.0D, 8.0D), sy);
            sz = shr.opt("z", YamlCodec.doubleRange(-8.0D, 8.0D), sz);
            shr.warnUnknownKeys();
        }
        PetDefinition.MovementOverride ov = new PetDefinition.MovementOverride(
                mode,
                r.optNullable("comfort-radius", YamlCodec.doubleRange(0.2D, 16.0D)),
                r.optNullable("stop-radius", YamlCodec.doubleRange(0.1D, 16.0D)),
                r.optNullable("personal-radius", YamlCodec.doubleRange(0.0D, 12.0D)),
                r.optNullable("bobbing-amplitude", YamlCodec.doubleRange(0.0D, 2.0D)),
                r.optNullable("bobbing-frequency", YamlCodec.doubleRange(0.0D, 2.0D))
        );
        HoverRadii base = defaults.radii();
        double comfort = ov.comfortRadius() != null ? ov.comfortRadius() : base.comfortRadius();
        double stop = ov.stopRadius() != null ? ov.stopRadius() : base.stopRadius();
        double personal = ov.personalRadius() != null ? ov.personalRadius() : base.personalRadius();
        validateRadii(node, comfort, stop, personal, diag);
        r.warnUnknownKeys();
        return new ParsedMovement(ov, hOff, sx, sy, sz);
    }
}
