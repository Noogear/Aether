package com.aether.engine.scene;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.internal.ExternalMountAccess;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.IntPredicate;
import java.util.function.Predicate;

/**
 * Package-private persistent external-vehicle mount state for {@link SceneNodeLayout}.
 * Tracks scene nodes mounted onto an external world entity (e.g. a real player), keeps
 * {@link ExternalMountAccess} synchronized for outbound packet merging, and emits minimal mount/restore packets.
 */
@ThreadSafe
final class SceneExternalMount {

    private static final int[] EMPTY_INTS = new int[0];

    private record State(
            int vehicleEntityId,
            int[] nodeIndices,
            int[] allIds,
            int[] visibleIds,
            long nodeMask,
            @Nullable boolean[] extraNodes,
            Registration registration
    ) {
        boolean isMounted(int index) {
            return index < 64 ? (nodeMask & (1L << index)) != 0L
                    : (extraNodes != null && index < extraNodes.length && extraNodes[index]);
        }
    }

    private final int nodeCount;
    private volatile @Nullable State state;

    SceneExternalMount(int nodeCount) {
        this.nodeCount = nodeCount;
    }

    int vehicleEntityId() {
        State s = this.state;
        return s != null ? s.vehicleEntityId : -1;
    }

    long mountedMask() {
        State s = this.state;
        return s != null ? s.nodeMask : 0L;
    }

    boolean isMounted(int index) {
        State s = this.state;
        return s != null && s.isMounted(index);
    }

    void appendSpawnMount(ExternalMountAccess access, List<Packet<? super ClientGamePacketListener>> out) {
        State s = this.state;
        if (s != null && s.visibleIds.length > 0) {
            out.add(access.buildMergedPacket(s.vehicleEntityId, s.visibleIds));
        }
    }

    @Nullable List<Packet<? super ClientGamePacketListener>> mount(
            int vehicleEntityId, int[] nodeIndices, int[] entityIds,
            IntPredicate isHidden, Predicate<UUID> viewerActive,
            ExternalMountAccess access, Consumer<int[]> onMounted
    ) {
        if (vehicleEntityId < 0) {
            throw new IllegalArgumentException("External vehicle entity ID must be non-negative: " + vehicleEntityId);
        }
        int[] normalized = normalizeNodes(nodeIndices);
        State prev = this.state;
        if (prev != null && prev.vehicleEntityId == vehicleEntityId && Arrays.equals(prev.nodeIndices, normalized)) {
            return null;
        }
        List<Packet<? super ClientGamePacketListener>> packets = new ArrayList<>(2);
        if (prev != null) {
            this.state = null;
            prev.registration.close();
            if (prev.vehicleEntityId != vehicleEntityId) {
                packets.add(access.buildRestorePacket(prev.vehicleEntityId));
            }
        }
        onMounted.accept(normalized);
        int[] allIds = mapIds(normalized, entityIds);
        int[] visibleIds = visibleIds(normalized, entityIds, isHidden);
        ExternalMountAccess.Binding binding = createBinding(viewerActive);
        Registration reg = access.register(vehicleEntityId, binding);
        this.state = buildState(vehicleEntityId, normalized, allIds, visibleIds, reg);
        packets.add(visibleIds.length > 0
                ? access.buildMergedPacket(vehicleEntityId, visibleIds)
                : access.buildRestorePacket(vehicleEntityId));
        return packets;
    }

    @Nullable List<Packet<? super ClientGamePacketListener>> unmount(
            ExternalMountAccess access, int[] outUnmountedIndicesHolder
    ) {
        State prev = this.state;
        if (prev == null) return null;
        this.state = null;
        prev.registration.close();
        outUnmountedIndicesHolder[0] = prev.nodeIndices.length;
        return List.of(access.buildRestorePacket(prev.vehicleEntityId));
    }

    int[] currentNodeIndices() {
        State s = this.state;
        return s != null ? s.nodeIndices : EMPTY_INTS;
    }

    @Nullable ClientboundSetPassengersPacket updateVisibility(
            int index, int[] entityIds, IntPredicate isHidden, ExternalMountAccess access
    ) {
        State prev = this.state;
        if (prev == null || !prev.isMounted(index)) return null;
        int[] nextVisible = visibleIds(prev.nodeIndices, entityIds, isHidden);
        if (Arrays.equals(prev.visibleIds, nextVisible)) return null;
        this.state = new State(
                prev.vehicleEntityId, prev.nodeIndices, prev.allIds, nextVisible,
                prev.nodeMask, prev.extraNodes, prev.registration
        );
        return nextVisible.length > 0
                ? access.buildMergedPacket(prev.vehicleEntityId, nextVisible)
                : access.buildRestorePacket(prev.vehicleEntityId);
    }

    void close() {
        State prev = this.state;
        if (prev != null) {
            this.state = null;
            prev.registration.close();
        }
    }

    private ExternalMountAccess.Binding createBinding(Predicate<UUID> viewerActive) {
        return new ExternalMountAccess.Binding() {
            @Override
            public int[] allPassengerIds() {
                State cur = state;
                return cur != null ? cur.allIds : EMPTY_INTS;
            }

            @Override
            public int[] passengersFor(@Nullable UUID viewerId) {
                State cur = state;
                if (cur == null || cur.visibleIds.length == 0) return EMPTY_INTS;
                if (viewerId != null && !viewerActive.test(viewerId)) return EMPTY_INTS;
                return cur.visibleIds;
            }
        };
    }

    private State buildState(
            int vehicleId, int[] normalized, int[] allIds, int[] visibleIds, Registration reg
    ) {
        long mask = 0L;
        boolean[] extra = nodeCount > 64 ? new boolean[nodeCount] : null;
        for (int idx : normalized) {
            if (idx < 64) mask |= (1L << idx);
            else if (extra != null) extra[idx] = true;
        }
        return new State(vehicleId, normalized, allIds, visibleIds, mask, extra, reg);
    }

    private int[] normalizeNodes(int[] raw) {
        if (raw.length == 0) {
            throw new IllegalArgumentException("External mount requires at least one node index");
        }
        int[] dedup = new int[raw.length];
        int count = 0;
        for (int idx : raw) {
            if (idx < 0 || idx >= nodeCount) {
                throw new IndexOutOfBoundsException("Node index " + idx + " out of bounds for " + nodeCount);
            }
            if (!contains(dedup, count, idx)) dedup[count++] = idx;
        }
        return count == dedup.length ? dedup : Arrays.copyOf(dedup, count);
    }

    private static int[] mapIds(int[] indices, int[] entityIds) {
        int[] out = new int[indices.length];
        for (int i = 0; i < indices.length; i++) out[i] = entityIds[indices[i]];
        return out;
    }

    private static int[] visibleIds(int[] indices, int[] entityIds, IntPredicate isHidden) {
        int[] buf = new int[indices.length];
        int kept = 0;
        for (int idx : indices) {
            if (!isHidden.test(idx)) buf[kept++] = entityIds[idx];
        }
        if (kept == 0) return EMPTY_INTS;
        return kept == buf.length ? buf : Arrays.copyOf(buf, kept);
    }

    private static boolean contains(int[] arr, int len, int target) {
        for (int i = 0; i < len; i++) {
            if (arr[i] == target) return true;
        }
        return false;
    }
}
