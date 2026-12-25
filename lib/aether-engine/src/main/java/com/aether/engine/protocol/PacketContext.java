package com.aether.engine.protocol;

import com.aether.core.contract.ThreadContracts.NettyThreadSafe;
import com.aether.engine.internal.ContainerClickRing;
import net.minecraft.network.Connection;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * Netty-thread-confined reusable context passed to {@link PacketHook}s during packet dispatch.
 */
@NettyThreadSafe
final class PacketContext {

    private final ProtocolDuplexHandler handler;
    private final IngressPoseState pose = new IngressPoseState();
    private Object packet = Boolean.FALSE;
    private boolean cancelled;
    private boolean replaced;
    private boolean inBundle;
    private @Nullable ArrayList<Object> followUps;
    private int @Nullable [] bundleAddedIds;
    private int bundleAddedCount;
    private int @Nullable [] bundleMergedVehicles;
    private int bundleMergedCount;

    PacketContext(ProtocolDuplexHandler handler) {
        this.handler = handler;
    }

    void reset(Object nextPacket, boolean insideBundle) {
        this.packet = nextPacket;
        this.cancelled = false;
        this.replaced = false;
        this.inBundle = insideBundle;
    }

    void beginBundle() {
        this.bundleAddedCount = 0;
        this.bundleMergedCount = 0;
    }

    Object packet() {
        return packet;
    }

    void replacePacket(Object replacement) {
        this.packet = replacement;
        this.replaced = true;
    }

    boolean isReplaced() {
        return replaced;
    }

    void cancel() {
        this.cancelled = true;
    }

    boolean isCancelled() {
        return cancelled;
    }

    boolean inBundle() {
        return inBundle;
    }

    void addFollowUp(Object packetToSend) {
        ArrayList<Object> buf = followUps;
        if (buf == null) {
            followUps = buf = new ArrayList<>(2);
        }
        buf.add(packetToSend);
    }

    @Nullable List<Object> followUps() {
        return (followUps == null || followUps.isEmpty()) ? null : followUps;
    }

    void clearFollowUps() {
        if (followUps != null) {
            followUps.clear();
        }
    }

    void recordBundleAddedEntity(int entityId) {
        bundleAddedIds = appendInt(bundleAddedIds, bundleAddedCount++, entityId);
    }

    void recordBundleMergedVehicle(int vehicleId) {
        bundleMergedVehicles = appendInt(bundleMergedVehicles, bundleMergedCount++, vehicleId);
    }

    int @Nullable [] bundleAddedIds() {
        return bundleAddedIds;
    }

    int bundleAddedCount() {
        return bundleAddedCount;
    }

    boolean wasVehicleMergedInBundle(int vehicleId) {
        int[] merged = bundleMergedVehicles;
        if (merged == null) {
            return false;
        }
        for (int i = 0; i < bundleMergedCount; i++) {
            if (merged[i] == vehicleId) {
                return true;
            }
        }
        return false;
    }

    IngressPoseState pose() {
        return pose;
    }

    @Nullable UUID playerId() {
        return handler.resolvePlayerId();
    }

    @Nullable Player bukkitPlayer() {
        return handler.resolveBukkitPlayer();
    }

    @Nullable Connection connection() {
        return handler.connection();
    }

    @Nullable UUID worldId() {
        return handler.resolveWorldId();
    }

    void setWorldId(@Nullable UUID worldId) {
        handler.setLastWorldId(worldId);
    }

    ContainerClickRing clickRing() {
        return handler.resolveClickRing();
    }

    private static int[] appendInt(int @Nullable [] arr, int count, int value) {
        int[] target = arr == null ? new int[2] : (count == arr.length ? Arrays.copyOf(arr, count * 2) : arr);
        target[count] = value;
        return target;
    }
}
