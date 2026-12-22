package com.aether.engine.protocol;

import ca.spottedleaf.concurrentutil.map.concurrent.ints.ConcurrentChainedInt2ObjectHashTable;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.internal.ExternalMountAccess;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Package-private concurrent registry coordinating virtual passengers mounted onto external world
 * entities. Merges vanilla outbound {@link ClientboundSetPassengersPacket} frames and replays mounts
 * immediately after {@link ClientboundAddEntityPacket} without leaking or mutating real passengers.
 */
@ThreadSafe
final class ExternalMountRegistry implements ExternalMountAccess {

    private static final int[] EMPTY_INTS = new int[0];

    private static final class VehicleEntry {
        volatile Binding[] bindings;
        volatile int[] realPassengers = EMPTY_INTS;

        VehicleEntry(Binding first) {
            this.bindings = new Binding[]{first};
        }
    }

    private final ConcurrentChainedInt2ObjectHashTable<VehicleEntry> vehicles =
            new ConcurrentChainedInt2ObjectHashTable<>();
    private final Object mutationLock = new Object();

    @Override
    public Registration register(int externalVehicleEntityId, Binding binding) {
        Objects.requireNonNull(binding, "binding");
        synchronized (mutationLock) {
            VehicleEntry entry = vehicles.get(externalVehicleEntityId);
            if (entry == null) {
                vehicles.put(externalVehicleEntityId, new VehicleEntry(binding));
            } else {
                Binding[] prev = entry.bindings;
                Binding[] next = Arrays.copyOf(prev, prev.length + 1);
                next[prev.length] = binding;
                entry.bindings = next;
            }
        }
        return () -> unregister(externalVehicleEntityId, binding);
    }

    @Override
    public boolean hasBindings() {
        return !vehicles.isEmpty();
    }

    @Override
    public int[] realPassengersOf(int externalVehicleEntityId) {
        VehicleEntry entry = vehicles.get(externalVehicleEntityId);
        return entry != null ? entry.realPassengers : EMPTY_INTS;
    }

    @Override
    public ClientboundSetPassengersPacket buildMergedPacket(int externalVehicleEntityId, int[] virtualPassengers) {
        VehicleEntry entry = vehicles.get(externalVehicleEntityId);
        int[] real = entry != null ? entry.realPassengers : EMPTY_INTS;
        int[] merged = entry != null
                ? mergeDistinct(real, collectAllBindings(entry.bindings, virtualPassengers))
                : mergeDistinct(real, virtualPassengers);
        return encodePassengersPacket(externalVehicleEntityId, merged);
    }

    @Override
    public ClientboundSetPassengersPacket buildRestorePacket(int externalVehicleEntityId) {
        VehicleEntry entry = vehicles.get(externalVehicleEntityId);
        if (entry == null) return encodePassengersPacket(externalVehicleEntityId, EMPTY_INTS);
        int[] remaining = collectForViewer(entry.bindings, null);
        return encodePassengersPacket(externalVehicleEntityId, mergeDistinct(entry.realPassengers, remaining));
    }

    /** Rewrites a vanilla outbound SetPassengers packet to preserve virtual passengers for {@code viewerId}. */
    ClientboundSetPassengersPacket rewriteOutboundSetPassengers(
            @Nullable UUID viewerId, ClientboundSetPassengersPacket pkt
    ) {
        VehicleEntry entry = vehicles.get(pkt.getVehicle());
        if (entry == null) return pkt;
        Binding[] bindings = entry.bindings;
        int[] raw = pkt.getPassengers();
        if (containsManagedVirtualId(bindings, raw)) return pkt;
        entry.realPassengers = raw.length == 0 ? EMPTY_INTS : raw.clone();
        int[] virtualIds = collectForViewer(bindings, viewerId);
        if (virtualIds.length == 0) return pkt;
        return encodePassengersPacket(pkt.getVehicle(), mergeDistinct(raw, virtualIds));
    }

    /** Returns a replay SetPassengers packet if {@code entityId} has virtual passengers visible to {@code viewerId}. */
    @Nullable ClientboundSetPassengersPacket replayAfterAddEntity(@Nullable UUID viewerId, int entityId) {
        VehicleEntry entry = vehicles.get(entityId);
        if (entry == null) return null;
        int[] virtualIds = collectForViewer(entry.bindings, viewerId);
        if (virtualIds.length == 0) return null;
        return encodePassengersPacket(entityId, mergeDistinct(entry.realPassengers, virtualIds));
    }

    /** Rewrites matching SetPassengers subpackets inside an outbound bundle and queues missing AddEntity replays. */
    ClientboundBundlePacket rewriteOutboundBundle(
            @Nullable UUID viewerId, ClientboundBundlePacket bundle, List<ClientboundSetPassengersPacket> afterOut
    ) {
        List<Packet<? super ClientGamePacketListener>> rewritten = null;
        int[] addedIds = null;
        int addedCount = 0;
        int[] mergedVehicles = null;
        int mergedCount = 0;
        int index = 0;
        for (Packet<? super ClientGamePacketListener> sub : bundle.subPackets()) {
            Packet<? super ClientGamePacketListener> nextSub = sub;
            if (sub instanceof ClientboundSetPassengersPacket pax) {
                ClientboundSetPassengersPacket merged = rewriteOutboundSetPassengers(viewerId, pax);
                if (merged != pax) {
                    nextSub = merged;
                    mergedVehicles = appendInt(mergedVehicles, mergedCount++, pax.getVehicle());
                }
            } else if (sub instanceof ClientboundAddEntityPacket add && vehicles.get(add.getId()) != null) {
                addedIds = appendInt(addedIds, addedCount++, add.getId());
            }
            if (rewritten != null) rewritten.add(nextSub);
            else if (nextSub != sub) rewritten = copyBundlePrefix(bundle, index, nextSub);
            index++;
        }
        appendBundleReplays(viewerId, addedIds, addedCount, mergedVehicles, mergedCount, afterOut);
        return rewritten != null ? new ClientboundBundlePacket(rewritten) : bundle;
    }

    private void appendBundleReplays(
            @Nullable UUID viewerId, int @Nullable [] addedIds, int addedCount,
            int @Nullable [] mergedVehicles, int mergedCount, List<ClientboundSetPassengersPacket> afterOut
    ) {
        if (addedIds == null) return;
        for (int i = 0; i < addedCount; i++) {
            int entityId = addedIds[i];
            if (mergedVehicles != null && containsInt(mergedVehicles, mergedCount, entityId)) continue;
            ClientboundSetPassengersPacket replay = replayAfterAddEntity(viewerId, entityId);
            if (replay != null) afterOut.add(replay);
        }
    }

    private static int[] appendInt(int @Nullable [] arr, int count, int value) {
        int[] target = arr == null ? new int[2] : (count == arr.length ? Arrays.copyOf(arr, count * 2) : arr);
        target[count] = value;
        return target;
    }

    void clear() {
        synchronized (mutationLock) {
            vehicles.clear();
        }
    }

    private void unregister(int vehicleId, Binding target) {
        synchronized (mutationLock) {
            VehicleEntry entry = vehicles.get(vehicleId);
            if (entry == null) return;
            Binding[] prev = entry.bindings;
            int idx = indexOf(prev, target);
            if (idx < 0) return;
            if (prev.length == 1) {
                vehicles.remove(vehicleId);
                return;
            }
            Binding[] next = new Binding[prev.length - 1];
            System.arraycopy(prev, 0, next, 0, idx);
            System.arraycopy(prev, idx + 1, next, idx, prev.length - idx - 1);
            entry.bindings = next;
        }
    }

    private static List<Packet<? super ClientGamePacketListener>> copyBundlePrefix(
            ClientboundBundlePacket bundle, int replacedIndex, Packet<? super ClientGamePacketListener> replacement
    ) {
        List<Packet<? super ClientGamePacketListener>> out = new ArrayList<>(replacedIndex + 4);
        int i = 0;
        for (Packet<? super ClientGamePacketListener> sub : bundle.subPackets()) {
            if (i == replacedIndex) {
                out.add(replacement);
                break;
            }
            out.add(sub);
            i++;
        }
        return out;
    }

    private static boolean containsManagedVirtualId(Binding[] bindings, int[] packetIds) {
        if (packetIds.length == 0) return false;
        for (Binding b : bindings) {
            int[] all = b.allPassengerIds();
            for (int id : all) {
                if (containsInt(packetIds, packetIds.length, id)) return true;
            }
        }
        return false;
    }

    private static int[] collectForViewer(Binding[] bindings, @Nullable UUID viewerId) {
        if (bindings.length == 1) return bindings[0].passengersFor(viewerId);
        int total = 0;
        for (Binding b : bindings) total += b.passengersFor(viewerId).length;
        if (total == 0) return EMPTY_INTS;
        int[] out = new int[total];
        int pos = 0;
        for (Binding b : bindings) {
            for (int id : b.passengersFor(viewerId)) {
                if (!containsInt(out, pos, id)) out[pos++] = id;
            }
        }
        return pos == out.length ? out : Arrays.copyOf(out, pos);
    }

    private static int[] collectAllBindings(Binding[] bindings, int[] extraIds) {
        int[] base = collectForViewer(bindings, null);
        return mergeDistinct(base, extraIds);
    }

    private static int[] mergeDistinct(int[] first, int[] second) {
        if (first.length == 0) return second.length == 0 ? EMPTY_INTS : second.clone();
        if (second.length == 0) return first.clone();
        int[] out = Arrays.copyOf(first, first.length + second.length);
        int count = first.length;
        for (int id : second) {
            if (!containsInt(out, count, id)) out[count++] = id;
        }
        return count == out.length ? out : Arrays.copyOf(out, count);
    }

    private static boolean containsInt(int[] arr, int len, int target) {
        for (int i = 0; i < len; i++) {
            if (arr[i] == target) return true;
        }
        return false;
    }

    private static int indexOf(Binding[] arr, Binding target) {
        for (int i = 0; i < arr.length; i++) {
            if (arr[i] == target) return i;
        }
        return -1;
    }

    static ClientboundSetPassengersPacket encodePassengersPacket(int vehicleId, int[] passengers) {
        ByteBuf raw = PooledByteBufAllocator.DEFAULT.buffer(8 + passengers.length * 4);
        try {
            FriendlyByteBuf buf = new FriendlyByteBuf(raw);
            buf.writeVarInt(vehicleId);
            buf.writeVarIntArray(passengers);
            return ClientboundSetPassengersPacket.STREAM_CODEC.decode(buf);
        } finally {
            raw.release();
        }
    }
}
