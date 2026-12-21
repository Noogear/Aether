package com.aether.engine.scene;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.network.protocol.game.VecDelta;
import net.minecraft.network.protocol.game.VecDeltaCodec;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Package-private lazy layout state for {@link ManagedScene}: persistent intra-scene passenger mounts
 * (pre-built immutable spawn packets + O(1) bitmask move skipping), decoupled per-node anchors
 * (lazy {@link VecDeltaCodec} quantization + tear-free spawn coordinates), and viewer-filtered sound packets.
 */
@ThreadSafe
final class SceneNodeLayout {

    private static final int[] EMPTY_INTS = new int[0];

    record NodePos(double x, double y, double z) {}

    private record MountSnapshot(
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
    private volatile @Nullable MountSnapshot mountSnapshot;
    private volatile long detachedMask;
    private volatile @Nullable boolean[] extraDetached;
    private volatile @Nullable NodePos @Nullable [] detachedPositions;
    private @Nullable VecDeltaCodec @Nullable [] nodeCodecs;

    SceneNodeLayout(int nodeCount) {
        this.nodeCount = nodeCount;
    }

    boolean isMounted(int index) {
        MountSnapshot snap = this.mountSnapshot;
        return snap != null && snap.isMounted(index);
    }

    boolean isDetached(int index) {
        if (index < 64) return (detachedMask & (1L << index)) != 0L;
        boolean[] extra = this.extraDetached;
        return extra != null && index < extra.length && extra[index];
    }

    /** O(1) hot-path check skipping mounted passengers and independently anchored nodes during anchor moves. */
    boolean isSkippedByAnchorMove(int index) {
        MountSnapshot snap = this.mountSnapshot;
        if (index < 64) {
            long skip = detachedMask | (snap != null ? snap.mountedMask : 0L);
            return (skip & (1L << index)) != 0L;
        }
        return isDetached(index) || (snap != null && snap.isMounted(index));
    }

    @Nullable NodePos detachedPositionOf(int index) {
        NodePos[] arr = this.detachedPositions;
        return arr != null ? arr[index] : null;
    }

    void appendSpawnMounts(List<Packet<? super ClientGamePacketListener>> out) {
        MountSnapshot snap = this.mountSnapshot;
        if (snap == null) return;
        for (ClientboundSetPassengersPacket pkt : snap.spawnPackets) out.add(pkt);
    }

    /**
     * Updates persistent intra-scene mounts for {@code vehicleIndex} with idempotency, auto-detachment
     * from any prior vehicle, cycle protection, and pre-built spawn packets for late-joining viewers.
     */
    @Nullable List<Packet<? super ClientGamePacketListener>> setPassengers(
            int vehicleIndex, int[] passengerIndices, int[] entityIds
    ) {
        int[] normalized = normalizePassengers(vehicleIndex, passengerIndices);
        MountSnapshot prev = this.mountSnapshot;
        int[][] nextTable = copyMountTable(prev);
        if (Arrays.equals(nextTable[vehicleIndex], normalized)) return null;

        List<Packet<? super ClientGamePacketListener>> deltaPackets = new ArrayList<>(2);
        detachFromPreviousVehicles(vehicleIndex, normalized, nextTable, entityIds, deltaPackets);
        nextTable[vehicleIndex] = normalized;
        validateAcyclic(nextTable);
        clearDetachedForMounted(normalized);

        ClientboundSetPassengersPacket primaryPkt = buildMountPacket(vehicleIndex, normalized, entityIds);
        deltaPackets.add(primaryPkt);
        this.mountSnapshot = buildSnapshot(nextTable, entityIds);
        return deltaPackets;
    }

    /** Independently moves a non-mounted node with quantized {@link VecDeltaCodec} zero-delta suppression. */
    @Nullable Packet<? super ClientGamePacketListener> moveNode(
            int index, int entityId, double nextX, double nextY, double nextZ,
            SceneSpec spec, double anchorX, double anchorY, double anchorZ
    ) {
        if (isMounted(index)) {
            throw new IllegalStateException("Cannot independently move mounted passenger node " + index);
        }
        VecDeltaCodec codec = ensureNodeCodec(index, anchorX, anchorY, anchorZ);
        Vec3 target = new Vec3(nextX, nextY, nextZ);
        long qdx = codec.encodeX(target), qdy = codec.encodeY(target), qdz = codec.encodeZ(target);
        boolean wasDetached = isDetached(index);
        if (qdx == 0L && qdy == 0L && qdz == 0L) {
            if (!wasDetached) publishDetached(index, new NodePos(anchorX, anchorY, anchorZ));
            return null;
        }
        VecDelta delta = codec.tryEncode(target);
        if (delta != null) {
            Vec3 q = codec.decode(qdx, qdy, qdz);
            codec.setBase(q);
            publishDetached(index, new NodePos(q.x, q.y, q.z));
            return SceneMetadataCodec.buildStepPacket(entityId, q.x, q.y, q.z, 0.0F, 0.0F, delta, false, spec.localOffset());
        }
        codec.setBase(target);
        publishDetached(index, new NodePos(nextX, nextY, nextZ));
        return SceneMetadataCodec.buildMovePacket(entityId, nextX, nextY, nextZ, 0.0F, 0.0F, spec.localOffset());
    }

    /** Re-attaches a detached node back to the scene's shared anchor position. */
    @Nullable Packet<? super ClientGamePacketListener> resetNodeToAnchor(
            int index, int entityId, double anchorX, double anchorY, double anchorZ,
            float yaw, float pitch, SceneSpec spec
    ) {
        if (!isDetached(index)) return null;
        clearDetachedBit(index);
        if (detachedPositions != null) detachedPositions[index] = null;
        if (nodeCodecs != null) nodeCodecs[index] = null;
        return SceneMetadataCodec.buildMovePacket(entityId, anchorX, anchorY, anchorZ, yaw, pitch, spec.localOffset());
    }

    private VecDeltaCodec ensureNodeCodec(int index, double anchorX, double anchorY, double anchorZ) {
        if (nodeCodecs == null) nodeCodecs = new VecDeltaCodec[nodeCount];
        VecDeltaCodec codec = nodeCodecs[index];
        if (codec == null) {
            codec = new VecDeltaCodec();
            NodePos existing = detachedPositionOf(index);
            codec.setBase(existing != null ? new Vec3(existing.x, existing.y, existing.z) : new Vec3(anchorX, anchorY, anchorZ));
            nodeCodecs[index] = codec;
        }
        return codec;
    }

    private void publishDetached(int index, NodePos pos) {
        NodePos[] arr = this.detachedPositions;
        if (arr == null) {
            arr = new NodePos[nodeCount];
            this.detachedPositions = arr;
        }
        arr[index] = pos;
        if (index < 64) {
            this.detachedMask |= (1L << index);
        } else {
            boolean[] extra = this.extraDetached;
            if (extra == null) extra = new boolean[nodeCount];
            extra[index] = true;
            this.extraDetached = extra;
        }
    }

    private void clearDetachedForMounted(int[] mounted) {
        for (int idx : mounted) {
            clearDetachedBit(idx);
            if (detachedPositions != null) detachedPositions[idx] = null;
            if (nodeCodecs != null) nodeCodecs[idx] = null;
        }
    }

    private void clearDetachedBit(int index) {
        if (index < 64) {
            this.detachedMask &= ~(1L << index);
        } else if (extraDetached != null && index < extraDetached.length) {
            extraDetached[index] = false;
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
            if (idx == vehicleIndex) {
                throw new IllegalArgumentException("Node " + idx + " cannot mount itself");
            }
            if (!contains(dedup, count, idx)) dedup[count++] = idx;
        }
        return count == dedup.length ? dedup : Arrays.copyOf(dedup, count);
    }

    private int[][] copyMountTable(@Nullable MountSnapshot prev) {
        int[][] table = new int[nodeCount][];
        for (int i = 0; i < nodeCount; i++) {
            table[i] = (prev != null && prev.vehiclePassengers[i].length > 0)
                    ? prev.vehiclePassengers[i].clone() : EMPTY_INTS;
        }
        return table;
    }

    private void detachFromPreviousVehicles(
            int targetVehicle, int[] incoming, int[][] table, int[] entityIds,
            List<Packet<? super ClientGamePacketListener>> deltaPackets
    ) {
        if (incoming.length == 0) return;
        for (int v = 0; v < nodeCount; v++) {
            if (v == targetVehicle || table[v].length == 0) continue;
            int[] filtered = removeAll(table[v], incoming);
            if (filtered != table[v]) {
                table[v] = filtered;
                deltaPackets.add(buildMountPacket(v, filtered, entityIds));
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

    private @Nullable MountSnapshot buildSnapshot(int[][] table, int[] entityIds) {
        long mask = 0L;
        boolean[] extra = nodeCount > 64 ? new boolean[nodeCount] : null;
        List<ClientboundSetPassengersPacket> spawnPkts = new ArrayList<>(2);
        for (int v = 0; v < nodeCount; v++) {
            int[] pax = table[v];
            if (pax.length == 0) continue;
            spawnPkts.add(buildMountPacket(v, pax, entityIds));
            for (int p : pax) {
                if (p < 64) mask |= (1L << p);
                else if (extra != null) extra[p] = true;
            }
        }
        return spawnPkts.isEmpty() ? null
                : new MountSnapshot(mask, extra, table, spawnPkts.toArray(ClientboundSetPassengersPacket[]::new));
    }

    private static ClientboundSetPassengersPacket buildMountPacket(int vehicleIndex, int[] passengerIndices, int[] entityIds) {
        int[] paxEntityIds = passengerIndices.length == 0 ? EMPTY_INTS : new int[passengerIndices.length];
        for (int i = 0; i < passengerIndices.length; i++) paxEntityIds[i] = entityIds[passengerIndices[i]];
        return NativeEntityAccessors.buildPassengersPacket(entityIds[vehicleIndex], paxEntityIds);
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
