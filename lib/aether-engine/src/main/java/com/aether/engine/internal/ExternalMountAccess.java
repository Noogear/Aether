package com.aether.engine.internal;

import com.aether.core.kernel.ResourceScope.Registration;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * Engine-internal bridge registering virtual scene passengers mounted onto external world entities
 * (such as real players) so {@code ProtocolPipeline} merges outbound {@code SetPassengers} packets
 * and replays mounts when external vehicles spawn or re-enter viewer tracking range.
 */
public interface ExternalMountAccess {

    /** Per-scene binding supplying visible virtual passenger entity IDs for a viewer or broadcast. */
    interface Binding {
        int[] allPassengerIds();

        int[] passengersFor(@Nullable UUID viewerId);
    }

    Registration register(int externalVehicleEntityId, Binding binding);

    boolean hasBindings();

    int[] realPassengersOf(int externalVehicleEntityId);

    ClientboundSetPassengersPacket buildMergedPacket(int externalVehicleEntityId, int[] virtualPassengers);

    ClientboundSetPassengersPacket buildRestorePacket(int externalVehicleEntityId);
}
