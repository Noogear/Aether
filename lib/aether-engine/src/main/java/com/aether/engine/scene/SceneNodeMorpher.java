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
 * Three-tier virtual node reuse planner and atomic diff packet builder for {@link SceneHandle#morphNodes}.
 * Matching order: exact type and key/offset match, same entity type match, then spawn/despawn.
 */
public final class SceneNodeMorpher {

    /** Scene node specification paired with an optional semantic key for deterministic morph reuse. */
    public record KeyedSpec(@Nullable String key, SceneSpec spec) {
        public KeyedSpec {
            Objects.requireNonNull(spec, "spec");
        }

        public static KeyedSpec of(String key, SceneSpec spec) {
            return new KeyedSpec(Objects.requireNonNull(key, "key"), spec);
        }

        public static KeyedSpec unkeyed(SceneSpec spec) {
            return new KeyedSpec(null, spec);
        }
    }

    /** Immutable summary of virtual entity ID assignments produced by a three-tier morph pass. */
    public record MorphPlan(
            int[] nextEntityIds,
            int[] reusedOldIndices,
            int[] despawnedEntityIds,
            int exactMatchCount,
            int sameTypeMatchCount,
            int spawnedCount
    ) {}

    record MorphOutcome(
            int[] entityIds,
            UUID[] entityUuids,
            @Nullable String[] nodeKeys,
            AtomicReferenceArray<SceneSpec> nodes,
            SceneNodeLayout layout,
            List<Packet<? super ClientGamePacketListener>> packets,
            int[] unregisterIds,
            int[] registerIds,
            List<Consumer<VirtualInteraction>> registerHandlers
    ) {}

    private SceneNodeMorpher() {}

    /** Computes a three-tier morph reuse plan between previous and incoming node arrays. */
    public static MorphPlan plan(
            SceneSpec[] prevSpecs,
            @Nullable String[] prevKeys,
            int[] prevIds,
            SceneSpec[] nextSpecs,
            @Nullable String[] nextKeys,
            IntSupplier idAllocator
    ) {
        int prevLen = prevSpecs.length;
        int nextLen = nextSpecs.length;
        boolean[] usedOld = new boolean[prevLen];
        int[] nextEntityIds = new int[nextLen];
        int[] reusedOld = new int[nextLen];
        Arrays.fill(reusedOld, -1);

        int exactMatches = matchTierOneExact(prevSpecs, prevKeys, prevIds, nextSpecs, nextKeys, usedOld, nextEntityIds, reusedOld);
        int typeMatches = matchTierTwoSameType(prevSpecs, prevIds, nextSpecs, usedOld, nextEntityIds, reusedOld);
        int spawned = assignNewIds(nextEntityIds, reusedOld, idAllocator);
        int[] despawned = collectUnusedIds(prevIds, usedOld);
        return new MorphPlan(nextEntityIds, reusedOld, despawned, exactMatches, typeMatches, spawned);
    }

    static List<KeyedSpec> toKeyedList(List<SceneSpec> specs) {
        List<KeyedSpec> keyed = new ArrayList<>(specs.size());
        for (int i = 0, n = specs.size(); i < n; i++) {
            keyed.add(KeyedSpec.unkeyed(specs.get(i)));
        }
        return keyed;
    }

    static MorphOutcome buildMorphOutcome(
            SceneSpec[] prevSpecs,
            @Nullable String[] prevKeys,
            int[] prevIds,
            UUID[] prevUuids,
            SceneNodeLayout prevLayout,
            List<KeyedSpec> nextList,
            double anchorX,
            double anchorY,
            double anchorZ,
            float yaw,
            float pitch,
            float headYaw,
            IntSupplier idAllocator,
            ExternalMountAccess externalMounts
    ) {
        SceneSpec[] nextSpecs = new SceneSpec[nextList.size()];
        @Nullable String[] nextKeys = new String[nextList.size()];
        unpackSpecs(nextList, nextSpecs, nextKeys);
        MorphPlan plan = plan(prevSpecs, prevKeys, prevIds, nextSpecs, nextKeys, idAllocator);
        UUID[] nextUuids = new UUID[nextSpecs.length];
        List<Packet<? super ClientGamePacketListener>> packets = new ArrayList<>(Math.max(4, nextSpecs.length * 3));
        IntArrayList unreg = new IntArrayList();
        IntArrayList regIds = new IntArrayList();
        List<Consumer<VirtualInteraction>> regHandlers = new ArrayList<>();
        detachPreviousExternalMount(prevLayout, externalMounts, packets);
        collectDespawned(prevSpecs, prevIds, plan.despawnedEntityIds(), packets, unreg);
        buildPerNodeDiffs(
                prevSpecs, prevUuids, nextSpecs, plan, nextUuids,
                anchorX, anchorY, anchorZ, yaw, pitch, headYaw, packets, unreg, regIds, regHandlers
        );
        return new MorphOutcome(
                plan.nextEntityIds(), nextUuids, nextKeys, new AtomicReferenceArray<>(nextSpecs),
                new SceneNodeLayout(nextSpecs), packets, unreg.toIntArray(), regIds.toIntArray(), regHandlers
        );
    }

    private static void unpackSpecs(List<KeyedSpec> nextList, SceneSpec[] nextSpecs, @Nullable String[] nextKeys) {
        for (int i = 0; i < nextSpecs.length; i++) {
            KeyedSpec ks = Objects.requireNonNull(nextList.get(i), "nextSpec");
            nextSpecs[i] = ks.spec();
            nextKeys[i] = ks.key();
        }
    }

    static boolean sameEntityKind(SceneSpec prev, SceneSpec next) {
        if (prev.getClass() != next.getClass()) {
            return false;
        }
        if (prev instanceof SceneSpec.MobNode pm && next instanceof SceneSpec.MobNode nm) {
            return pm.entityType() == nm.entityType();
        }
        return true;
    }

    private static int matchTierOneExact(
            SceneSpec[] prevSpecs,
            @Nullable String[] prevKeys,
            int[] prevIds,
            SceneSpec[] nextSpecs,
            @Nullable String[] nextKeys,
            boolean[] usedOld,
            int[] nextEntityIds,
            int[] reusedOld
    ) {
        int matched = 0;
        for (int j = 0; j < nextSpecs.length; j++) {
            int hit = findExactMatch(prevSpecs, prevKeys, nextSpecs[j], nextKeys[j], j, usedOld);
            if (hit >= 0) {
                usedOld[hit] = true;
                reusedOld[j] = hit;
                nextEntityIds[j] = prevIds[hit];
                matched++;
            }
        }
        return matched;
    }

    private static int findExactMatch(
            SceneSpec[] prevSpecs,
            @Nullable String[] prevKeys,
            SceneSpec targetSpec,
            @Nullable String targetKey,
            int preferredIndex,
            boolean[] usedOld
    ) {
        if (targetKey != null) {
            return findKeyedMatch(prevSpecs, prevKeys, targetSpec, targetKey, usedOld);
        }
        return findUnkeyedMatch(prevSpecs, prevKeys, targetSpec, preferredIndex, usedOld);
    }

    private static int findKeyedMatch(
            SceneSpec[] prevSpecs, @Nullable String[] prevKeys,
            SceneSpec targetSpec, String targetKey, boolean[] usedOld
    ) {
        for (int i = 0; i < prevSpecs.length; i++) {
            if (!usedOld[i] && targetKey.equals(prevKeys[i]) && sameEntityKind(prevSpecs[i], targetSpec)) {
                return i;
            }
        }
        return -1;
    }

    private static int findUnkeyedMatch(
            SceneSpec[] prevSpecs, @Nullable String[] prevKeys,
            SceneSpec targetSpec, int preferredIndex, boolean[] usedOld
    ) {
        if (isUnkeyedOffsetMatch(prevSpecs, prevKeys, preferredIndex, targetSpec, usedOld)) {
            return preferredIndex;
        }
        for (int i = 0; i < prevSpecs.length; i++) {
            if (isUnkeyedOffsetMatch(prevSpecs, prevKeys, i, targetSpec, usedOld)) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isUnkeyedOffsetMatch(
            SceneSpec[] prevSpecs, @Nullable String[] prevKeys, int index, SceneSpec targetSpec, boolean[] usedOld
    ) {
        return index < prevSpecs.length && !usedOld[index] && prevKeys[index] == null
                && sameEntityKind(prevSpecs[index], targetSpec)
                && prevSpecs[index].localOffset().equals(targetSpec.localOffset());
    }

    private static int matchTierTwoSameType(
            SceneSpec[] prevSpecs,
            int[] prevIds,
            SceneSpec[] nextSpecs,
            boolean[] usedOld,
            int[] nextEntityIds,
            int[] reusedOld
    ) {
        int matched = 0;
        for (int j = 0; j < nextSpecs.length; j++) {
            if (reusedOld[j] >= 0) {
                continue;
            }
            for (int i = 0; i < prevSpecs.length; i++) {
                if (!usedOld[i] && sameEntityKind(prevSpecs[i], nextSpecs[j])) {
                    usedOld[i] = true;
                    reusedOld[j] = i;
                    nextEntityIds[j] = prevIds[i];
                    matched++;
                    break;
                }
            }
        }
        return matched;
    }

    private static int assignNewIds(int[] nextEntityIds, int[] reusedOld, IntSupplier idAllocator) {
        int spawned = 0;
        for (int j = 0; j < reusedOld.length; j++) {
            if (reusedOld[j] < 0) {
                nextEntityIds[j] = idAllocator.getAsInt();
                spawned++;
            }
        }
        return spawned;
    }

    private static int[] collectUnusedIds(int[] prevIds, boolean[] usedOld) {
        int count = 0;
        for (boolean used : usedOld) {
            if (!used) {
                count++;
            }
        }
        if (count == 0) {
            return new int[0];
        }
        int[] out = new int[count];
        int idx = 0;
        for (int i = 0; i < usedOld.length; i++) {
            if (!usedOld[i]) {
                out[idx++] = prevIds[i];
            }
        }
        return out;
    }

    private static void detachPreviousExternalMount(
            SceneNodeLayout prevLayout,
            ExternalMountAccess externalMounts,
            List<Packet<? super ClientGamePacketListener>> packets
    ) {
        int extVehicle = prevLayout.externalVehicleEntityId();
        prevLayout.closeExternalMount();
        if (extVehicle >= 0) {
            packets.add(externalMounts.buildRestorePacket(extVehicle));
        }
    }

    private static void collectDespawned(
            SceneSpec[] prevSpecs,
            int[] prevIds,
            int[] despawnedIds,
            List<Packet<? super ClientGamePacketListener>> packets,
            IntArrayList unreg
    ) {
        if (despawnedIds.length == 0) {
            return;
        }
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
            SceneSpec[] prevSpecs,
            UUID[] prevUuids,
            SceneSpec[] nextSpecs,
            MorphPlan plan,
            UUID[] nextUuids,
            double ax,
            double ay,
            double az,
            float yaw,
            float pitch,
            float headYaw,
            List<Packet<? super ClientGamePacketListener>> packets,
            IntArrayList unreg,
            IntArrayList regIds,
            List<Consumer<VirtualInteraction>> regHandlers
    ) {
        int[] nextIds = plan.nextEntityIds();
        int[] reused = plan.reusedOldIndices();
        for (int j = 0; j < nextSpecs.length; j++) {
            int id = nextIds[j];
            int oldIdx = reused[j];
            SceneSpec next = nextSpecs[j];
            if (oldIdx >= 0) {
                nextUuids[j] = prevUuids[oldIdx];
                SceneSpec prev = prevSpecs[oldIdx];
                var diff = SceneMetadataDiff.buildNodeDiffBatch(id, ax, ay, az, yaw, pitch, headYaw, prev, next);
                if (diff != null) {
                    packets.addAll(diff);
                }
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
            int entityId,
            @Nullable Consumer<VirtualInteraction> prev,
            @Nullable Consumer<VirtualInteraction> next,
            IntArrayList unreg,
            IntArrayList regIds,
            List<Consumer<VirtualInteraction>> regHandlers
    ) {
        if (prev == next) {
            return;
        }
        if (next != null) {
            regIds.add(entityId);
            regHandlers.add(next);
        } else {
            unreg.add(entityId);
        }
    }
}
