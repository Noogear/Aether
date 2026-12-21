package com.aether.gameplay.hook;

import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * Sealed, immutable domain models for web-map markers managed by {@link BlueMapHook}
 * (zero {@code de.bluecolored.*} or {@code com.flowpowered.*} leakage on public API).
 */
public sealed interface MapMarkerSpec permits
        MapMarkerSpec.PoiMarkerSpec,
        MapMarkerSpec.ShapeMarkerSpec,
        MapMarkerSpec.ExtrudeMarkerSpec {

    String id();
    String label();
    @Nullable String detail();

    /** Visual styling shared by 2D shape and 3D extruded polygon markers. */
    record ShapeStyle(MapColor lineColor, MapColor fillColor, int lineWidth, boolean depthTest) {
        public ShapeStyle {
            Objects.requireNonNull(lineColor, "lineColor");
            Objects.requireNonNull(fillColor, "fillColor");
            lineWidth = Math.max(0, lineWidth);
        }
    }

    /** Point-of-interest icon marker at world coordinates {@code (x, y, z)}. */
    record PoiMarkerSpec(
            String id,
            String label,
            @Nullable String detail,
            double x,
            double y,
            double z,
            @Nullable String iconAddress
    ) implements MapMarkerSpec {
        public PoiMarkerSpec {
            validateIdAndLabel(id, label);
        }
    }

    /** Flat 2D polygon marker rendered at altitude {@code y}. */
    record ShapeMarkerSpec(
            String id,
            String label,
            @Nullable String detail,
            double[] xs,
            double[] zs,
            float y,
            ShapeStyle style
    ) implements MapMarkerSpec {
        public ShapeMarkerSpec {
            validateIdAndLabel(id, label);
            Objects.requireNonNull(style, "style");
            xs = validatePolygonAxis(xs, zs);
            zs = zs.clone();
        }

        public static ShapeMarkerSpec rect(
                String id, String label, @Nullable String detail,
                double minX, double minZ, double maxX, double maxZ, float y, ShapeStyle style
        ) {
            return new ShapeMarkerSpec(
                    id, label, detail,
                    new double[]{minX, maxX, maxX, minX},
                    new double[]{minZ, minZ, maxZ, maxZ},
                    y, style
            );
        }
    }

    /** 3D extruded prism marker spanning {@code [minY, maxY]}. */
    record ExtrudeMarkerSpec(
            String id,
            String label,
            @Nullable String detail,
            double[] xs,
            double[] zs,
            float minY,
            float maxY,
            ShapeStyle style
    ) implements MapMarkerSpec {
        public ExtrudeMarkerSpec {
            validateIdAndLabel(id, label);
            Objects.requireNonNull(style, "style");
            xs = validatePolygonAxis(xs, zs);
            zs = zs.clone();
            if (maxY < minY) throw new IllegalArgumentException("maxY (" + maxY + ") < minY (" + minY + ")");
        }

        public static ExtrudeMarkerSpec rect(
                String id, String label, @Nullable String detail,
                double minX, double minZ, double maxX, double maxZ, float minY, float maxY, ShapeStyle style
        ) {
            return new ExtrudeMarkerSpec(
                    id, label, detail,
                    new double[]{minX, maxX, maxX, minX},
                    new double[]{minZ, minZ, maxZ, maxZ},
                    minY, maxY, style
            );
        }
    }

    private static void validateIdAndLabel(String id, String label) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(label, "label");
        if (id.isBlank()) throw new IllegalArgumentException("Marker id cannot be blank");
    }

    private static double[] validatePolygonAxis(double[] xs, double[] zs) {
        Objects.requireNonNull(xs, "xs");
        Objects.requireNonNull(zs, "zs");
        if (xs.length < 3 || xs.length != zs.length) {
            throw new IllegalArgumentException("Polygon requires >= 3 matching (x,z) vertices");
        }
        return xs.clone();
    }
}
