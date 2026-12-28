package com.aether.gameplay.map;

import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.Objects;

/**
 * Sealed, immutable domain models for web-map markers managed by {@link WebMapService}
 * (zero {@code de.bluecolored.*} or {@code com.flowpowered.*} leakage on public API).
 */
public sealed interface MapMarkerSpec permits
        MapMarkerSpec.PoiMarkerSpec,
        MapMarkerSpec.ShapeMarkerSpec,
        MapMarkerSpec.ExtrudeMarkerSpec {

    String id();
    String label();
    /** Plain text. Backends escape this value when displaying it as HTML. */
    @Nullable String detail();

    /** Visual styling shared by 2D shape and 3D extruded polygon markers. */
    record ShapeStyle(MapColor lineColor, MapColor fillColor, int lineWidth, boolean depthTest) {
        public ShapeStyle {
            Objects.requireNonNull(lineColor, "lineColor");
            Objects.requireNonNull(fillColor, "fillColor");
            if (lineWidth < 0) {
                throw new IllegalArgumentException("lineWidth must be >= 0: " + lineWidth);
            }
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
            requireFinite(x);
            requireFinite(y);
            requireFinite(z);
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
            requireFinite(y);
            Objects.requireNonNull(style, "style");
            validatePolygon(xs, zs);
            xs = copyAxis(xs);
            zs = copyAxis(zs);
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

        @Override public double[] xs() { return xs.clone(); }
        @Override public double[] zs() { return zs.clone(); }

        @Override
        public boolean equals(@Nullable Object obj) {
            return obj instanceof ShapeMarkerSpec o
                    && id.equals(o.id)
                    && label.equals(o.label)
                    && Objects.equals(detail, o.detail)
                    && Arrays.equals(xs, o.xs)
                    && Arrays.equals(zs, o.zs)
                    && Float.compare(y, o.y) == 0
                    && style.equals(o.style);
        }

        @Override
        public int hashCode() {
            int h = Objects.hash(id, label, detail, y, style);
            return 31 * (31 * h + Arrays.hashCode(xs)) + Arrays.hashCode(zs);
        }

        @Override
        public String toString() {
            return "ShapeMarkerSpec[id=" + id + ", label=" + label + ", detail=" + detail
                    + ", xs=" + Arrays.toString(xs) + ", zs=" + Arrays.toString(zs)
                    + ", y=" + y + ", style=" + style + "]";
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
            requireFinite(minY);
            requireFinite(maxY);
            Objects.requireNonNull(style, "style");
            validatePolygon(xs, zs);
            xs = copyAxis(xs);
            zs = copyAxis(zs);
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

        @Override public double[] xs() { return xs.clone(); }
        @Override public double[] zs() { return zs.clone(); }

        @Override
        public boolean equals(@Nullable Object obj) {
            return obj instanceof ExtrudeMarkerSpec o
                    && id.equals(o.id)
                    && label.equals(o.label)
                    && Objects.equals(detail, o.detail)
                    && Arrays.equals(xs, o.xs)
                    && Arrays.equals(zs, o.zs)
                    && Float.compare(minY, o.minY) == 0
                    && Float.compare(maxY, o.maxY) == 0
                    && style.equals(o.style);
        }

        @Override
        public int hashCode() {
            int h = Objects.hash(id, label, detail, minY, maxY, style);
            return 31 * (31 * h + Arrays.hashCode(xs)) + Arrays.hashCode(zs);
        }

        @Override
        public String toString() {
            return "ExtrudeMarkerSpec[id=" + id + ", label=" + label + ", detail=" + detail
                    + ", xs=" + Arrays.toString(xs) + ", zs=" + Arrays.toString(zs)
                    + ", minY=" + minY + ", maxY=" + maxY + ", style=" + style + "]";
        }
    }

    private static void validateIdAndLabel(String id, String label) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(label, "label");
        if (id.isBlank()) throw new IllegalArgumentException("Marker id cannot be blank");
    }

    private static void validatePolygon(double[] xs, double[] zs) {
        Objects.requireNonNull(xs, "xs");
        Objects.requireNonNull(zs, "zs");
        if (xs.length < 3 || xs.length != zs.length) {
            throw new IllegalArgumentException("Polygon requires >= 3 matching (x,z) vertices");
        }
    }

    private static double[] copyAxis(double[] values) {
        var copy = values.clone();
        for (double value : copy) requireFinite(value);
        return copy;
    }

    private static void requireFinite(double value) {
        if (!Double.isFinite(value)) throw new IllegalArgumentException("Non-finite marker coordinate");
    }
}
