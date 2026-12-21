package com.aether.engine.scene;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.IntPredicate;

/**
 * Package-private persistent intra-scene passenger mount registry for {@link SceneNodeLayout}.
 * Maintains acyclic vehicle-to-passenger graphs, filters hidden vehicles/passengers out of
 * pre-built spawn packets, and emits minimal mount restoration packets when nodes become visible.
 */
@ThreadSafe
final class SceneMountState {

    private static final int[] EMPTY_INTS = new int[0];

    private record Snapshot(
            long mountedMask,
            @Nullable boolean[] extraMounted,
            int[][] vehiclePassengers,
            ClientboundSetPassengersPacket[] spawnPackets
    ) {
        boolean isMounted(int index) {
            return index < 64 ? (mountedMask & (1L << index)) != 0L
                    : (extraMounted != null && index < extraMounted.length && extraMounted[index]);
        }
    }

    private final int nodeCount;
    private volatile @Nullable Snapshot snapshot;

    SceneMountState(int nodeCount) {
        this.nodeCount = nodeCount;
    }

    long mountedMask() {
        Snapshot snap = this.snapshot;
        return snap != null ? snap.mountedMask : 0L;
    }

    boolean isMounted(int index) {
        Snapshot snap = this.snapshot;
        return snap != null && snap.isMounted(index);
    }

    void appendSpawnMounts(List<Packet<? super ClientGamePacketListener>> out) {
        Snapshot snap = this.snapshot;
        if (snap == null) return;
        for (ClientboundSetPassengersPacket pkt : snap.spawnPackets) out.add(pkt);
    }

    @Nullable List<Packet<? super ClientGamePacketListener>> setPassengers(
            int vehicleIndex, int[] passengerIndices, int[] entityIds,
            IntPredicate isHidden, Consumer<int[]> onMounted
    ) {
        int[] normalized = normalizePassengers(vehicleIndex, passengerIndices);
        Snapshot prev = this.snapshot;
        int[][] nextTable = copyMountTable(prev);
        if (Arrays.equals(nextTable[vehicleIndex], normalized)) return null;

        List<Packet<? super ClientGamePacketListener>> deltaPackets = new ArrayList<>(2);
        detachFromPreviousVehicles(vehicleIndex, normalized, nextTable, entityIds, isHidden, deltaPackets);
        nextTable[vehicleIndex] = normalized;
        validateAcyclic(nextTable);
        onMounted.accept(normalized);

        if (!isHidden.test(vehicleIndex)) {
            deltaPackets.add(buildVisibleMountPacket(vehicleIndex, normalized, entityIds, isHidden));
        }
        this.snapshot = buildSnapshot(nextTable, entityIds, isHidden);
        return deltaPackets;
    }

    /** Rebuilds pre-built late-join spawn mount packets after a node's visibility changes. */
    void rebuildSpawnPackets(int[] entityIds, IntPredicate isHidden) {
        Snapshot prev = this.snapshot;
        if (prev == null) return;
        this.snapshot = buildSnapshot(prev.vehiclePassengers, entityIds, isHidden);
    }

    /**
     * Appends {@code SetPassengers} packets required after {@code shownIndex} transitions from hidden
     * to visible: re-attaching it to its visible vehicle (if any) and re-attaching its visible passengers.
     */
    void appendMountPacketsForShownNode(
            int shownIndex, int[] entityIds, IntPredicate isHidden,
            List<Packet<? super ClientGamePacketListener>> out
    ) {
        Snapshot snap = this.snapshot;
        if (snap == null) return;
        for (int v = 0; v < nodeCount; v++) {
            int[] pax = snap.vehiclePassengers[v];
            if (pax.length == 0 || isHidden.test(v)) continue;
            if (v == shownIndex) {
                int[] visiblePax = visiblePassengerIds(pax, entityIds, isHidden);
                if (visiblePax.length > 0) out.add(NativeEntityAccessors.buildPassengersPacket(entityIds[v], visiblePax));
            } else if (contains(pax, pax.length, shownIndex)) {
                out.add(buildVisibleMountPacket(v, pax, entityIds, isHidden));
            }
        }
    }

    private int[] normalizePassengers(int vehicleIndex, int[] passengerIndices) {
        if (passengerIndices.length == 0) return EMPTY_INTS;
        int[] dedup = new int[passengerIndices.length];
        int count = 0;
        for (int idx : passengerIndices) {
            if (idx < 0 || idx >= nodeCount) {
                throw new IndexOutOfBoundsException("Passenger node index " + idx + " out of bounds for " + nodeCount);
            }
            if (idx == vehicleIndex) throw new IllegalArgumentException("Node " + idx + " cannot mount itself");
            if (!contains(dedup, count, idx)) dedup[count++] = idx;
        }
        return count == dedup.length ? dedup : Arrays.copyOf(dedup, count);
    }

    private int[][] copyMountTable(@Nullable Snapshot prev) {
        int[][] table = new int[nodeCount][];
        for (int i = 0; i < nodeCount; i++) {
            table[i] = (prev != null && prev.vehiclePassengers[i].length > 0)
                    ? prev.vehiclePassengers[i].clone() : EMPTY_INTS;
        }
        return table;
    }

    private void detachFromPreviousVehicles(
            int targetVehicle, int[] incoming, int[][] table, int[] entityIds,
            IntPredicate isHidden, List<Packet<? super ClientGamePacketListener>> deltaPackets
    ) {
        if (incoming.length == 0) return;
        for (int v = 0; v < nodeCount; v++) {
            if (v == targetVehicle || table[v].length == 0) continue;
            int[] filtered = removeAll(table[v], incoming);
            if (filtered != table[v]) {
                table[v] = filtered;
                if (!isHidden.test(v)) deltaPackets.add(buildVisibleMountPacket(v, filtered, entityIds, isHidden));
            }
        }
    }

    private void validateAcyclic(int[][] table) {
        byte[] state = new byte[nodeCount];
        for (int i = 0; i < nodeCount; i++) {
            if (state[i] == 0 && hasCycle(i, table, state)) {
                throw new IllegalArgumentException("Circular passenger mount detected in scene");
            }
        }
    }

    private static boolean hasCycle(int node, int[][] table, byte[] state) {
        state[node] = 1;
        for (int child : table[node]) {
            if (state[child] == 1 || (state[child] == 0 && hasCycle(child, table, state))) return true;
        }
        state[node] = 2;
        return false;
    }

    private @Nullable Snapshot buildSnapshot(int[][] table, int[] entityIds, IntPredicate isHidden) {
        long mask = 0L;
        boolean[] extra = nodeCount > 64 ? new boolean[nodeCount] : null;
        boolean anyMount = false;
        List<ClientboundSetPassengersPacket> spawnPkts = new ArrayList<>(2);
        for (int v = 0; v < nodeCount; v++) {
            int[] pax = table[v];
            if (pax.length == 0) continue;
            anyMount = true;
            for (int p : pax) {
                if (p < 64) mask |= (1L << p);
                else if (extra != null) extra[p] = true;
            }
            if (!isHidden.test(v)) {
                int[] visiblePax = visiblePassengerIds(pax, entityIds, isHidden);
                if (visiblePax.length > 0) spawnPkts.add(NativeEntityAccessors.buildPassengersPacket(entityIds[v], visiblePax));
            }
        }
        return !anyMount ? null
                : new Snapshot(mask, extra, table, spawnPkts.toArray(ClientboundSetPassengersPacket[]::new));
    }

    private static ClientboundSetPassengersPacket buildVisibleMountPacket(
            int vehicleIndex, int[] passengerIndices, int[] entityIds, IntPredicate isHidden
    ) {
        return NativeEntityAccessors.buildPassengersPacket(entityIds[vehicleIndex], visiblePassengerIds(passengerIndices, entityIds, isHidden));
    }

    private static int[] visiblePassengerIds(int[] passengerIndices, int[] entityIds, IntPredicate isHidden) {
        if (passengerIndices.length == 0) return EMPTY_INTS;
        int[] buf = new int[passengerIndices.length];
        int kept = 0;
        for (int idx : passengerIndices) {
            if (!isHidden.test(idx)) buf[kept++] = entityIds[idx];
        }
        if (kept == 0) return EMPTY_INTS;
        return kept == buf.length ? buf : Arrays.copyOf(buf, kept);
    }

    private static boolean contains(int[] arr, int len, int val) {
        for (int i = 0; i < len; i++) if (arr[i] == val) return true;
        return false;
    }

    private static int[] removeAll(int[] source, int[] excluded) {
        int[] buf = new int[source.length];
        int kept = 0;
        for (int v : source) if (!contains(excluded, excluded.length, v)) buf[kept++] = v;
        if (kept == source.length) return source;
        return kept == 0 ? EMPTY_INTS : Arrays.copyOf(buf, kept);
    }
}
