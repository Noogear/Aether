package com.aether.engine.scene;

import com.aether.engine.internal.ExternalMountAccess;
import com.aether.engine.protocol.VirtualInteraction;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Consumer;
import java.util.function.IntSupplier;

/**
 * Package-private two-tier virtual node reuse planner and atomic diff packet builder for
 * {@link SceneHandle#morphNodes}: exact kind/offset match, same entity kind match, then spawn/despawn.
 */
final class SceneNodeMorpher {

    record MorphOutcome(
            int[] entityIds,
            UUID[] entityUuids,
            AtomicReferenceArray<SceneSpec> nodes,
            SceneNodeLayout layout,
            List<Packet<? super ClientGamePacketListener>> packets,
            int[] unregisterIds,
            int[] registerIds,
            List<Consumer<VirtualInteraction>> registerHandlers
    ) {}

    private SceneNodeMorpher() {}

    static MorphOutcome buildMorphOutcome(
            SceneSpec[] prevSpecs,
            int[] prevIds,
            UUID[] prevUuids,
            SceneNodeLayout prevLayout,
            List<SceneSpec> nextList,
            double anchorX, double anchorY, double anchorZ,
            float yaw, float pitch, float headYaw,
            IntSupplier idAllocator,
            ExternalMountAccess externalMounts
    ) {
        SceneSpec[] nextSpecs = nextList.toArray(SceneSpec[]::new);
        for (SceneSpec spec : nextSpecs) {
            Objects.requireNonNull(spec, "nextSpec");
        }
        boolean[] usedOld = new boolean[prevSpecs.length];
        int[] nextIds = new int[nextSpecs.length];
        int[] reusedOld = new int[nextSpecs.length];
        Arrays.fill(reusedOld, -1);

        matchExactKindAndOffset(prevSpecs, prevIds, nextSpecs, usedOld, nextIds, reusedOld);
        matchSameKind(prevSpecs, prevIds, nextSpecs, usedOld, nextIds, reusedOld);
        for (int j = 0; j < reusedOld.length; j++) {
            if (reusedOld[j] < 0) nextIds[j] = idAllocator.getAsInt();
        }
        int[] despawned = collectUnusedIds(prevIds, usedOld);

        UUID[] nextUuids = new UUID[nextSpecs.length];
        List<Packet<? super ClientGamePacketListener>> packets = new ArrayList<>(Math.max(4, nextSpecs.length * 3));
        IntArrayList unreg = new IntArrayList();
        IntArrayList regIds = new IntArrayList();
        List<Consumer<VirtualInteraction>> regHandlers = new ArrayList<>();
        detachPreviousExternalMount(prevLayout, externalMounts, packets);
        collectDespawned(prevSpecs, prevIds, despawned, packets, unreg);
        buildPerNodeDiffs(
                prevSpecs, prevUuids, nextSpecs, nextIds, reusedOld, nextUuids,
                anchorX, anchorY, anchorZ, yaw, pitch, headYaw, packets, unreg, regIds, regHandlers
        );
        return new MorphOutcome(
                nextIds, nextUuids, new AtomicReferenceArray<>(nextSpecs), new SceneNodeLayout(nextSpecs),
                packets, unreg.toIntArray(), regIds.toIntArray(), regHandlers
        );
    }

    static boolean sameEntityKind(SceneSpec prev, SceneSpec next) {
        if (prev.getClass() != next.getClass()) return false;
        if (prev instanceof SceneSpec.MobNode pm && next instanceof SceneSpec.MobNode nm) {
            return pm.entityType() == nm.entityType();
        }
        return true;
    }

    private static void matchExactKindAndOffset(
            SceneSpec[] prevSpecs, int[] prevIds, SceneSpec[] nextSpecs,
            boolean[] usedOld, int[] nextIds, int[] reusedOld
    ) {
        for (int j = 0; j < nextSpecs.length; j++) {
            int hit = isOffsetMatch(prevSpecs, j, nextSpecs[j], usedOld) ? j : -1;
            if (hit < 0) {
                for (int i = 0; i < prevSpecs.length; i++) {
                    if (isOffsetMatch(prevSpecs, i, nextSpecs[j], usedOld)) {
                        hit = i;
                        break;
                    }
                }
            }
            if (hit >= 0) {
                usedOld[hit] = true;
                reusedOld[j] = hit;
                nextIds[j] = prevIds[hit];
            }
        }
    }

    private static boolean isOffsetMatch(SceneSpec[] prevSpecs, int index, SceneSpec target, boolean[] usedOld) {
        return index < prevSpecs.length && !usedOld[index]
                && sameEntityKind(prevSpecs[index], target)
                && prevSpecs[index].localOffset().equals(target.localOffset());
    }

    private static void matchSameKind(
            SceneSpec[] prevSpecs, int[] prevIds, SceneSpec[] nextSpecs,
            boolean[] usedOld, int[] nextIds, int[] reusedOld
    ) {
        for (int j = 0; j < nextSpecs.length; j++) {
            if (reusedOld[j] >= 0) continue;
            for (int i = 0; i < prevSpecs.length; i++) {
                if (!usedOld[i] && sameEntityKind(prevSpecs[i], nextSpecs[j])) {
                    usedOld[i] = true;
                    reusedOld[j] = i;
                    nextIds[j] = prevIds[i];
                    break;
                }
            }
        }
    }

    private static int[] collectUnusedIds(int[] prevIds, boolean[] usedOld) {
        IntArrayList unused = new IntArrayList();
        for (int i = 0; i < usedOld.length; i++) {
            if (!usedOld[i]) unused.add(prevIds[i]);
        }
        return unused.toIntArray();
    }

    private static void detachPreviousExternalMount(
            SceneNodeLayout prevLayout, ExternalMountAccess externalMounts,
            List<Packet<? super ClientGamePacketListener>> packets
    ) {
        int extVehicle = prevLayout.externalVehicleEntityId();
        prevLayout.closeExternalMount();
        if (extVehicle >= 0) packets.add(externalMounts.buildRestorePacket(extVehicle));
    }

    private static void collectDespawned(
            SceneSpec[] prevSpecs, int[] prevIds, int[] despawnedIds,
            List<Packet<? super ClientGamePacketListener>> packets, IntArrayList unreg
    ) {
        if (despawnedIds.length == 0) return;
        packets.add(new ClientboundRemoveEntitiesPacket(despawnedIds));
        for (int id : despawnedIds) {
            for (int i = 0; i < prevIds.length; i++) {
                if (prevIds[i] == id && prevSpecs[i].interactionHandler() != null) {
                    unreg.add(id);
                    break;
                }
            }
        }
    }

    private static void buildPerNodeDiffs(
            SceneSpec[] prevSpecs, UUID[] prevUuids, SceneSpec[] nextSpecs,
            int[] nextIds, int[] reused, UUID[] nextUuids,
            double ax, double ay, double az, float yaw, float pitch, float headYaw,
            List<Packet<? super ClientGamePacketListener>> packets,
            IntArrayList unreg, IntArrayList regIds, List<Consumer<VirtualInteraction>> regHandlers
    ) {
        for (int j = 0; j < nextSpecs.length; j++) {
            int id = nextIds[j];
            int oldIdx = reused[j];
            SceneSpec next = nextSpecs[j];
            if (oldIdx >= 0) {
                nextUuids[j] = prevUuids[oldIdx];
                SceneSpec prev = prevSpecs[oldIdx];
                var diff = SceneMetadataDiff.buildNodeDiffBatch(id, ax, ay, az, yaw, pitch, headYaw, prev, next);
                if (diff != null) packets.addAll(diff);
                syncRouteChange(id, prev.interactionHandler(), next.interactionHandler(), unreg, regIds, regHandlers);
            } else {
                UUID uuid = UUID.randomUUID();
                nextUuids[j] = uuid;
                SceneMetadataCodec.appendSpawnPackets(id, uuid, ax, ay, az, yaw, pitch, headYaw, next, packets);
                if (next.interactionHandler() != null) {
                    regIds.add(id);
                    regHandlers.add(next.interactionHandler());
                }
            }
        }
    }

    private static void syncRouteChange(
            int entityId, @Nullable Consumer<VirtualInteraction> prev, @Nullable Consumer<VirtualInteraction> next,
            IntArrayList unreg, IntArrayList regIds, List<Consumer<VirtualInteraction>> regHandlers
    ) {
        if (prev == next) return;
        if (next != null) {
            regIds.add(entityId);
            regHandlers.add(next);
        } else {
            unreg.add(entityId);
        }
    }
}
