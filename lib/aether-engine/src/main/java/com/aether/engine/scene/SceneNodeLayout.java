package com.aether.engine.scene;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.engine.internal.ExternalMountAccess;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.network.protocol.game.VecDelta;
import net.minecraft.network.protocol.game.VecDeltaCodec;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Predicate;

/**
 * Package-private lazy layout state for {@link ManagedScene}: combines persistent mounts
 * ({@link SceneMountState}), decoupled per-node anchors (lazy {@link VecDeltaCodec} quantization),
 * and per-node dynamic visibility into a single 64-bit move-skip bitmask.
 */
@ThreadSafe
final class SceneNodeLayout {

    /** Immutable snapshot pairing allocated entity IDs/UUIDs, live node specs, and layout state. */
    record NodeGroup(int[] entityIds, UUID[] entityUuids, AtomicReferenceArray<SceneSpec> nodes, SceneNodeLayout layout) {}

    private final int nodeCount;
    private final SceneMountState mounts;
    private final SceneExternalMount externalMount;
    private final boolean[] nodeLocalized;
    private volatile boolean anyLocalized;
    private final AtomicLong detachedMask = new AtomicLong();
    private volatile @Nullable boolean[] extraDetached;
    private final AtomicLong hiddenMask = new AtomicLong();
    private volatile @Nullable boolean[] extraHidden;
    private volatile @Nullable Vec3 @Nullable [] detachedPositions;
    private @Nullable VecDeltaCodec @Nullable [] nodeCodecs;

    SceneNodeLayout(SceneSpec[] initialNodes) {
        this.nodeCount = initialNodes.length;
        this.mounts = new SceneMountState(nodeCount);
        this.externalMount = new SceneExternalMount(nodeCount);
        this.nodeLocalized = new boolean[nodeCount];
        boolean localized = false;
        for (int i = 0; i < nodeCount; i++) {
            localized |= (this.nodeLocalized[i] = SceneMetadataCodec.requiresPerViewerLocale(initialNodes[i]));
        }
        this.anyLocalized = localized;
    }

    boolean isAnyLocalized() { return anyLocalized; }
    boolean isNodeLocalized(int index) { return nodeLocalized[index]; }

    boolean refreshNodeLocale(int index, SceneSpec prev, SceneSpec nextSpec) {
        boolean localized = nodeLocalized[index];
        if (SceneMetadataDiff.textReferenceChanged(prev, nextSpec)) {
            localized = SceneMetadataCodec.requiresPerViewerLocale(nextSpec);
            if (localized != nodeLocalized[index]) {
                nodeLocalized[index] = localized;
                recomputeAnyLocalized();
            }
        }
        return localized;
    }

    private void recomputeAnyLocalized() {
        for (boolean flag : nodeLocalized) {
            if (flag) {
                this.anyLocalized = true;
                return;
            }
        }
        this.anyLocalized = false;
    }

    boolean isMounted(int index) {
        return mounts.isMounted(index) || externalMount.isMounted(index);
    }

    boolean isExternallyMounted(int index) {
        return externalMount.isMounted(index);
    }

    int externalVehicleEntityId() {
        return externalMount.vehicleEntityId();
    }

    boolean isDetached(int index) {
        if (index < 64) return (detachedMask.get() & (1L << index)) != 0L;
        boolean[] extra = this.extraDetached;
        return extra != null && index < extra.length && extra[index];
    }

    boolean isHidden(int index) {
        if (index < 64) return (hiddenMask.get() & (1L << index)) != 0L;
        boolean[] extra = this.extraHidden;
        return extra != null && index < extra.length && extra[index];
    }

    /** O(1) hot-path check skipping mounted, independently anchored, or hidden nodes during anchor moves. */
    boolean isSkippedByAnchorMove(int index) {
        if (index < 64) {
            long skip = detachedMask.get() | hiddenMask.get() | mounts.mountedMask() | externalMount.mountedMask();
            return (skip & (1L << index)) != 0L;
        }
        return isDetached(index) || isHidden(index) || mounts.isMounted(index) || externalMount.isMounted(index);
    }

    @Nullable Vec3 detachedPositionOf(int index) {
        Vec3[] arr = this.detachedPositions;
        return arr != null ? arr[index] : null;
    }

    void appendGroupSpawn(
            int[] entityIds, UUID[] entityUuids, AtomicReferenceArray<SceneSpec> nodes,
            double sx, double sy, double sz, float syaw, float spitch, float shead,
            ExternalMountAccess externalAccess, List<Packet<? super ClientGamePacketListener>> out
    ) {
        for (int i = 0, n = nodes.length(); i < n; i++) {
            if (!isHidden(i)) appendSingleNodeSpawn(i, entityIds, entityUuids, nodes, sx, sy, sz, syaw, spitch, shead, out);
        }
        mounts.appendSpawnMounts(out);
        externalMount.appendSpawnMount(externalAccess, out);
    }

    /** Appends absolute position packets for all visible non-mounted nodes (anchor + detached) for LOD resync. */
    void appendAbsoluteMoveResync(
            int[] entityIds, AtomicReferenceArray<SceneSpec> nodes,
            double sx, double sy, double sz, float syaw, float spitch, float shead,
            List<Packet<? super ClientGamePacketListener>> out
    ) {
        for (int i = 0, n = nodes.length(); i < n; i++) {
            if (isHidden(i)) continue;
            SceneSpec spec = nodes.get(i);
            if (isMounted(i)) {
                if (externalMount.isMounted(i)) {
                    SceneMetadataCodec.appendMovePackets(entityIds[i], sx, sy, sz, syaw, spitch, shead, VecDelta.ZERO, true, true, spec, out);
                }
                continue;
            }
            Vec3 detached = detachedPositionOf(i);
            double nx = detached != null ? detached.x : sx;
            double ny = detached != null ? detached.y : sy;
            double nz = detached != null ? detached.z : sz;
            SceneMetadataCodec.appendMovePackets(entityIds[i], nx, ny, nz, syaw, spitch, shead, null, true, true, spec, out);
        }
    }

    /** Appends absolute teleport packets for all visible detached nodes. */
    void appendDetachedResync(
            int[] entityIds, AtomicReferenceArray<SceneSpec> nodes,
            List<Packet<? super ClientGamePacketListener>> out
    ) {
        Vec3[] arr = this.detachedPositions;
        if (arr == null) return;
        for (int i = 0, n = nodes.length(); i < n; i++) {
            Vec3 pos = arr[i];
            if (pos != null && !isHidden(i) && isDetached(i)) {
                out.add(SceneMetadataCodec.buildMovePacket(entityIds[i], pos.x, pos.y, pos.z, 0.0F, 0.0F, nodes.get(i).localOffset()));
            }
        }
    }

    /** Appends absolute position/metadata resync packets when an unpinned scene mutates mid-spawn. */
    void appendResync(
            int[] entityIds, AtomicReferenceArray<SceneSpec> nodes,
            double sx, double sy, double sz, float syaw, float spitch, float shead,
            ExternalMountAccess externalAccess, List<Packet<? super ClientGamePacketListener>> out
    ) {
        for (int i = 0, n = nodes.length(); i < n; i++) {
            if (isHidden(i)) continue;
            SceneSpec spec = nodes.get(i);
            Vec3 detached = detachedPositionOf(i);
            double nx = detached != null ? detached.x : sx;
            double ny = detached != null ? detached.y : sy;
            double nz = detached != null ? detached.z : sz;
            if (!isMounted(i)) {
                SceneMetadataCodec.appendMovePackets(entityIds[i], nx, ny, nz, syaw, spitch, shead, null, true, true, spec, out);
            }
            out.add(SceneMetadataCodec.buildMetadataPacket(entityIds[i], spec));
        }
        mounts.appendSpawnMounts(out);
        externalMount.appendSpawnMount(externalAccess, out);
    }

    void appendSingleNodeSpawn(
            int i, int[] entityIds, UUID[] entityUuids, AtomicReferenceArray<SceneSpec> nodes,
            double sx, double sy, double sz, float syaw, float spitch, float shead,
            List<Packet<? super ClientGamePacketListener>> out
    ) {
        Vec3 detached = detachedPositionOf(i);
        double nx = detached != null ? detached.x : sx;
        double ny = detached != null ? detached.y : sy;
        double nz = detached != null ? detached.z : sz;
        SceneMetadataCodec.appendSpawnPackets(entityIds[i], entityUuids[i], nx, ny, nz, syaw, spitch, shead, nodes.get(i), out);
    }

    List<Packet<? super ClientGamePacketListener>> buildShowNodeBatch(
            int index, int[] entityIds, UUID[] entityUuids, AtomicReferenceArray<SceneSpec> nodes,
            double sx, double sy, double sz, float syaw, float spitch, float shead,
            ExternalMountAccess externalAccess
    ) {
        List<Packet<? super ClientGamePacketListener>> batch = new ArrayList<>(6);
        appendSingleNodeSpawn(index, entityIds, entityUuids, nodes, sx, sy, sz, syaw, spitch, shead, batch);
        mounts.appendMountPacketsForShownNode(index, entityIds, this::isHidden, batch);
        ClientboundSetPassengersPacket extPkt = externalMount.updateVisibility(index, entityIds, this::isHidden, externalAccess);
        if (extPkt != null) batch.add(extPkt);
        return batch;
    }

    List<Packet<? super ClientGamePacketListener>> buildMoveBatch(
            int[] entityIds, AtomicReferenceArray<SceneSpec> nodes, double x, double y, double z,
            float yaw, float pitch, float headYaw, @Nullable VecDelta delta,
            boolean bodyRotChanged, boolean headRotChanged
    ) {
        int count = nodes.length();
        List<Packet<? super ClientGamePacketListener>> batch = new ArrayList<>(count + 1);
        for (int i = 0; i < count; i++) {
            if (!isSkippedByAnchorMove(i)) {
                SceneMetadataCodec.appendMovePackets(entityIds[i], x, y, z, yaw, pitch, headYaw, delta, bodyRotChanged, headRotChanged, nodes.get(i), batch);
            } else if (externalMount.isMounted(i) && !isHidden(i) && (bodyRotChanged || headRotChanged)) {
                SceneMetadataCodec.appendMovePackets(entityIds[i], x, y, z, yaw, pitch, headYaw, VecDelta.ZERO, bodyRotChanged, headRotChanged, nodes.get(i), batch);
            }
        }
        return batch;
    }

    List<Packet<? super ClientGamePacketListener>> buildHeadBatch(
            int[] entityIds, AtomicReferenceArray<SceneSpec> nodes, float headYaw
    ) {
        int count = nodes.length();
        List<Packet<? super ClientGamePacketListener>> batch = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            if (!isHidden(i) && SceneActorCodec.hasHeadRotation(nodes.get(i))) {
                batch.add(SceneMetadataCodec.buildRotateHeadPacket(entityIds[i], headYaw));
            }
        }
        return batch;
    }

    /**
     * Toggles hidden state for node {@code index}, rebuilding pre-built spawn mounts when changed.
     * Returns {@code false} if the node was already in the requested visibility state.
     */
    boolean setHidden(int index, boolean hidden, int[] entityIds) {
        if (isHidden(index) == hidden) return false;
        if (index < 64) {
            if (hidden) setBit(hiddenMask, index);
            else clearBit(hiddenMask, index);
        } else {
            boolean[] extra = this.extraHidden;
            if (extra == null) extra = new boolean[nodeCount];
            extra[index] = hidden;
            this.extraHidden = extra;
        }
        mounts.rebuildSpawnPackets(entityIds, this::isHidden);
        return true;
    }

    @Nullable List<Packet<? super ClientGamePacketListener>> setPassengers(
            int vehicleIndex, int[] passengerIndices, int[] entityIds
    ) {
        return mounts.setPassengers(vehicleIndex, passengerIndices, entityIds, this::isHidden, this::clearDetachedForMounted);
    }

    @Nullable List<Packet<? super ClientGamePacketListener>> setExternalMount(
            int vehicleEntityId, int[] nodeIndices, int[] entityIds,
            Predicate<UUID> viewerActive, ExternalMountAccess access
    ) {
        return externalMount.mount(vehicleEntityId, nodeIndices, entityIds, this::isHidden, viewerActive, access, this::clearDetachedForMounted);
    }

    @Nullable List<Packet<? super ClientGamePacketListener>> clearExternalMount(
            int[] entityIds, AtomicReferenceArray<SceneSpec> nodes,
            double anchorX, double anchorY, double anchorZ, float yaw, float pitch, float headYaw,
            ExternalMountAccess access
    ) {
        int[] prevNodes = externalMount.currentNodeIndices();
        int[] countHolder = new int[1];
        List<Packet<? super ClientGamePacketListener>> restore = externalMount.unmount(access, countHolder);
        if (restore == null) return null;
        List<Packet<? super ClientGamePacketListener>> batch = new ArrayList<>(1 + prevNodes.length * 2);
        batch.addAll(restore);
        for (int idx : prevNodes) {
            if (!isHidden(idx)) {
                SceneMetadataCodec.appendMovePackets(entityIds[idx], anchorX, anchorY, anchorZ, yaw, pitch, headYaw, null, true, true, nodes.get(idx), batch);
            }
        }
        return batch;
    }

    void syncExternalHide(int index, int[] entityIds, ExternalMountAccess access) {
        externalMount.updateVisibility(index, entityIds, this::isHidden, access);
    }

    void closeExternalMount() {
        externalMount.close();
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
            if (!wasDetached) publishDetached(index, new Vec3(anchorX, anchorY, anchorZ));
            return null;
        }
        VecDelta delta = codec.tryEncode(target);
        if (delta != null) {
            Vec3 q = codec.decode(qdx, qdy, qdz);
            codec.setBase(q);
            publishDetached(index, q);
            return isHidden(index) ? null
                    : SceneMetadataCodec.buildStepPacket(entityId, q.x, q.y, q.z, 0.0F, 0.0F, delta, false, spec.localOffset());
        }
        codec.setBase(target);
        publishDetached(index, target);
        return isHidden(index) ? null
                : SceneMetadataCodec.buildMovePacket(entityId, nextX, nextY, nextZ, 0.0F, 0.0F, spec.localOffset());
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
        return isHidden(index) ? null
                : SceneMetadataCodec.buildMovePacket(entityId, anchorX, anchorY, anchorZ, yaw, pitch, spec.localOffset());
    }

    private VecDeltaCodec ensureNodeCodec(int index, double anchorX, double anchorY, double anchorZ) {
        if (nodeCodecs == null) nodeCodecs = new VecDeltaCodec[nodeCount];
        VecDeltaCodec codec = nodeCodecs[index];
        if (codec == null) {
            codec = new VecDeltaCodec();
            Vec3 existing = detachedPositionOf(index);
            codec.setBase(existing != null ? existing : new Vec3(anchorX, anchorY, anchorZ));
            nodeCodecs[index] = codec;
        }
        return codec;
    }

    private void publishDetached(int index, Vec3 pos) {
        Vec3[] arr = this.detachedPositions;
        if (arr == null) {
            arr = new Vec3[nodeCount];
            this.detachedPositions = arr;
        }
        arr[index] = pos;
        if (index < 64) {
            setBit(detachedMask, index);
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
            clearBit(detachedMask, index);
        } else if (extraDetached != null && index < extraDetached.length) {
            extraDetached[index] = false;
        }
    }

    private static void setBit(AtomicLong mask, int index) {
        long bit = 1L << index;
        long cur;
        do {
            cur = mask.get();
        } while ((cur & bit) == 0L && !mask.compareAndSet(cur, cur | bit));
    }

    private static void clearBit(AtomicLong mask, int index) {
        long bit = 1L << index;
        long cur;
        do {
            cur = mask.get();
        } while ((cur & bit) != 0L && !mask.compareAndSet(cur, cur & ~bit));
    }

    boolean isVisibleEntity(int[] ids, int entityId) {
        for (int i = 0; i < ids.length; i++) {
            if (ids[i] == entityId) return !isHidden(i);
        }
        return false;
    }
}
