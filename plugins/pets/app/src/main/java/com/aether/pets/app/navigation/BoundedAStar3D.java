package com.aether.pets.app.navigation;

import com.aether.core.contract.HotPath;
import com.aether.core.spatial.PackedPos;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import org.jspecify.annotations.Nullable;

import java.util.Comparator;
import java.util.PriorityQueue;

/**
 * Strictly budgeted 3D voxel A* fallback using FastUtil primitive long collections
 * and {@link PackedPos#packBlock(int, int, int)} keys with zero boxed {@code Long} allocations.
 */
@HotPath
public final class BoundedAStar3D {

    public static final int DEFAULT_MAX_NODES = 32;

    private static final int[][] NEIGHBORS = {
            {1, 0, 0}, {-1, 0, 0},
            {0, 0, 1}, {0, 0, -1},
            {0, 1, 0}, {0, -1, 0},
            {1, 1, 0}, {-1, 1, 0}, {0, 1, 1}, {0, 1, -1}
    };
    private static final Comparator<Node> BY_F = Comparator.comparingDouble(n -> n.f);

    private record Node(int x, int y, int z, double g, double f, @Nullable Node parent) {
        double h() {
            return f - g;
        }
    }

    private BoundedAStar3D() {}

    /**
     * Searches up to {@code maxNodes} expansions and writes {@code (x, y, z)} waypoints sequentially into
     * {@code outXyz}. Returns the number of waypoints written ({@code outXyz.length / 3} maximum).
     */
    public static int findPath(
            ObstacleAvoidance.PassabilityGrid grid,
            double startX, double startY, double startZ,
            double goalX, double goalY, double goalZ,
            int maxNodes,
            double[] outXyz
    ) {
        int maxWaypoints = outXyz.length / 3;
        if (maxWaypoints == 0) {
            return 0;
        }
        int sx = (int) Math.floor(startX);
        int sy = (int) Math.floor(startY);
        int sz = (int) Math.floor(startZ);
        int gx = (int) Math.floor(goalX);
        int gy = (int) Math.floor(goalY);
        int gz = (int) Math.floor(goalZ);
        if (sx == gx && sy == gy && sz == gz) {
            outXyz[0] = goalX;
            outXyz[1] = goalY;
            outXyz[2] = goalZ;
            return 1;
        }
        Node end = search(grid, sx, sy, sz, gx, gy, gz, Math.max(1, maxNodes));
        return end == null ? 0 : writeWaypoints(end, maxWaypoints, outXyz);
    }

    private static @Nullable Node search(
            ObstacleAvoidance.PassabilityGrid grid,
            int sx, int sy, int sz, int gx, int gy, int gz, int maxNodes
    ) {
        PriorityQueue<Node> open = new PriorityQueue<>(maxNodes, BY_F);
        Long2ObjectOpenHashMap<Node> allNodes = new Long2ObjectOpenHashMap<>(maxNodes * 2);
        LongOpenHashSet closed = new LongOpenHashSet(maxNodes * 2);
        Node startNode = new Node(sx, sy, sz, 0.0D, heuristic(sx, sy, sz, gx, gy, gz), null);
        long startKey = PackedPos.packBlock(sx, sy, sz);
        open.add(startNode);
        allNodes.put(startKey, startNode);
        Node best = startNode;
        int expanded = 0;
        while (!open.isEmpty() && expanded < maxNodes) {
            Node current = open.poll();
            long key = PackedPos.packBlock(current.x, current.y, current.z);
            if (!closed.add(key)) {
                continue;
            }
            expanded++;
            if (current.h() < best.h()) {
                best = current;
            }
            if (current.x == gx && current.y == gy && current.z == gz) {
                return current;
            }
            expandNeighbors(grid, current, gx, gy, gz, closed, allNodes, open);
        }
        return best == startNode ? null : best;
    }

    private static void expandNeighbors(
            ObstacleAvoidance.PassabilityGrid grid,
            Node current, int gx, int gy, int gz,
            LongOpenHashSet closed, Long2ObjectOpenHashMap<Node> allNodes, PriorityQueue<Node> open
    ) {
        for (int i = 0; i < NEIGHBORS.length; i++) {
            int[] offset = NEIGHBORS[i];
            int nx = current.x + offset[0];
            int ny = current.y + offset[1];
            int nz = current.z + offset[2];
            long nKey = PackedPos.packBlock(nx, ny, nz);
            if (closed.contains(nKey) || !grid.isPassable(nx, ny, nz)) {
                continue;
            }
            double cost = offset[1] != 0 && (offset[0] != 0 || offset[2] != 0) ? 1.4142D : 1.0D;
            double ng = current.g + cost;
            Node existing = allNodes.get(nKey);
            if (existing == null || ng < existing.g) {
                Node next = new Node(nx, ny, nz, ng, ng + heuristic(nx, ny, nz, gx, gy, gz), current);
                allNodes.put(nKey, next);
                open.add(next);
            }
        }
    }

    private static int writeWaypoints(Node end, int maxWaypoints, double[] outXyz) {
        int count = 0;
        Node cur = end;
        while (cur != null && cur.parent != null) {
            count++;
            cur = cur.parent;
        }
        int take = Math.min(count, maxWaypoints);
        int skip = count - take;
        cur = end;
        for (int i = 0; i < skip && cur != null; i++) {
            cur = cur.parent;
        }
        for (int idx = take - 1; idx >= 0 && cur != null && cur.parent != null; idx--) {
            int base = idx * 3;
            outXyz[base] = cur.x + 0.5D;
            outXyz[base + 1] = cur.y + 0.5D;
            outXyz[base + 2] = cur.z + 0.5D;
            cur = cur.parent;
        }
        return take;
    }

    private static double heuristic(int x, int y, int z, int gx, int gy, int gz) {
        double dx = gx - x;
        double dy = gy - y;
        double dz = gz - z;
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }
}
