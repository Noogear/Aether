package com.aether.engine.spatial;

import java.util.UUID;

/**
 * World-scoped flight snapshot. Each owning region populates its own slice before publication.
 * Boxes are expanded by the actor dimensions so movement tests only sweep its origin.
 */
public final class FlightSpace implements ObstacleAvoidance.PassabilityGrid {
    /** Requested center, search radius, actor bounds and sampling revision. */
    public record Request(UUID world, int x, int y, int z, int radius, double width, double height, long revision) {
        public Request {
            if (radius != 1 && radius != 3 || !(width > 0 && width <= 32 && height > 0 && height <= 32)) {
                throw new IllegalArgumentException("Invalid flight sample bounds");
            }
        }
    }

    static final class Slice {
        double[] boxes = new double[0];
        int end;

        void add(double x, double y, double z, double a, double b, double c) {
            if (end == boxes.length) boxes = java.util.Arrays.copyOf(boxes, Math.max(48, end * 2));
            boxes[end++] = x;
            boxes[end++] = y;
            boxes[end++] = z;
            boxes[end++] = a;
            boxes[end++] = b;
            boxes[end++] = c;
        }
    }

    private final Request request;
    private final Slice[] slices;
    private long[] blocked = EMPTY;
    private static final long[] EMPTY = new long[0];

    FlightSpace(Request request, int count) {
        this.request = request;
        slices = new Slice[count];
    }

    Slice slice(int index) {
        Slice slice = new Slice();
        slices[index] = slice;
        return slice;
    }

    public static FlightSpace empty(Request request) { return new FlightSpace(request, 0); }
    public Request request() { return request; }

    @Override
    public boolean isPassable(int x, int y, int z) {
        int radius = request.radius(), side = radius * 2 + 1;
        int a = x - request.x() + radius, b = y - request.y() + radius, c = z - request.z() + radius;
        if (a < 0 || a >= side || b < 0 || b >= side || c < 0 || c >= side) return false;
        int i = a + side * (b + side * c);
        return blocked.length == 0 || (blocked[i >>> 6] & (1L << i)) == 0;
    }

    public boolean clear(double x, double y, double z, double a, double b, double c) {
        if (!contains(x, y, z) || !contains(a, b, c)) return false;
        for (Slice slice : slices) {
            double[] boxes = slice.boxes;
            for (int i = 0; i < slice.end; i += 6) {
                if (Math.max(x, a) > boxes[i] && Math.min(x, a) < boxes[i + 3]
                        && Math.max(y, b) > boxes[i + 1] && Math.min(y, b) < boxes[i + 4]
                        && Math.max(z, c) > boxes[i + 2] && Math.min(z, c) < boxes[i + 5]
                        && intersects(boxes, i, x, y, z, a - x, b - y, c - z)) return false;
            }
        }
        return true;
    }

    /** Returns {@code true} if {@code (x, y, z)} lies inside this snapshot's sampled bounds. */
    public boolean contains(double x, double y, double z) {
        int r = request.radius();
        return x >= request.x() - r && x < request.x() + r + 1
                && y >= request.y() - r && y < request.y() + r + 1
                && z >= request.z() - r && z < request.z() + r + 1;
    }

    // Called once after the last region completes. A cell is blocked only if its center lies inside a box.
    FlightSpace seal() {
        int r = request.radius(), side = 2 * r + 1;
        int ox = request.x() - r, oy = request.y() - r, oz = request.z() - r;
        for (Slice slice : slices) {
            for (int i = 0; i < slice.end; i += 6) {
                markBoxBlocked(slice.boxes, i, ox, oy, oz, side);
            }
        }
        return this;
    }

    private void markBoxBlocked(double[] box, int i, int ox, int oy, int oz, int side) {
        int x0 = Math.max(0, (int) Math.floor(box[i] - ox + 0.5));
        int y0 = Math.max(0, (int) Math.floor(box[i + 1] - oy + 0.5));
        int z0 = Math.max(0, (int) Math.floor(box[i + 2] - oz + 0.5));
        int x1 = Math.min(side, (int) Math.ceil(box[i + 3] - ox - 0.5));
        int y1 = Math.min(side, (int) Math.ceil(box[i + 4] - oy - 0.5));
        int z1 = Math.min(side, (int) Math.ceil(box[i + 5] - oz - 0.5));
        if (blocked.length == 0) {
            blocked = new long[(side * side * side + 63) >>> 6];
        }
        for (int z = z0; z < z1; z++) {
            for (int y = y0; y < y1; y++) {
                for (int x = x0; x < x1; x++) {
                    int bit = x + side * (y + side * z);
                    blocked[bit >>> 6] |= 1L << bit;
                }
            }
        }
    }

    // Broad phase already verified stationary axes. Keep edge contacts blocked to avoid cutting through diagonal corners.
    private static boolean intersects(double[] box, int i, double x, double y, double z,
                                      double dx, double dy, double dz) {
        double enter = 0, exit = 1;
        if (dx != 0) {
            double p = (box[i] - x) / dx, q = (box[i + 3] - x) / dx;
            enter = Math.max(enter, Math.min(p, q));
            exit = Math.min(exit, Math.max(p, q));
        }
        if (dy != 0) {
            double p = (box[i + 1] - y) / dy, q = (box[i + 4] - y) / dy;
            enter = Math.max(enter, Math.min(p, q));
            exit = Math.min(exit, Math.max(p, q));
        }
        if (dz != 0) {
            double p = (box[i + 2] - z) / dz, q = (box[i + 5] - z) / dz;
            enter = Math.max(enter, Math.min(p, q));
            exit = Math.min(exit, Math.max(p, q));
        }
        return enter <= exit;
    }
}
