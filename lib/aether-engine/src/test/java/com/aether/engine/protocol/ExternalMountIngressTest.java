package com.aether.engine.protocol;

import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.loop.TestShardScheduler;
import com.aether.engine.internal.ExternalMountAccess;
import com.aether.engine.session.SessionRegistry;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.SharedConstants;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link ExternalMountRegistry} and {@link ProtocolDuplexHandler} outbound
 * {@code SetPassengers} merging, {@code AddEntity} / {@code Bundle} mount replay,
 * viewer-scoped filtering, and clean unmount restoration.
 */
final class ExternalMountIngressTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void mergesOutboundSetPassengersReplaysAfterAddEntityAndBundleAndRestoresCleanly() {
        UUID worldId = UUID.randomUUID();
        UUID viewerA = UUID.randomUUID();
        UUID viewerB = UUID.randomUUID();
        int ownerEntityId = 101;
        int realBoatPax = 202;
        int virtualPetId = 0x2000_0500;

        SessionRegistry sessions = SessionRegistry.forStandalone();
        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 1, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline ingress = new ProtocolPipeline(loops, sessions)) {
            ExternalMountAccess access = sessions.requireCapability(ExternalMountAccess.class);
            ExternalMountRegistry mounts = ingress.externalMounts();
            assertFalse(mounts.hasBindings());

            // Virtual pet visible to viewerA only (viewerB cannot see it)
            ExternalMountAccess.Binding binding = new ExternalMountAccess.Binding() {
                @Override
                public int[] allPassengerIds() {
                    return new int[]{virtualPetId};
                }

                @Override
                public int[] passengersFor(@Nullable UUID viewerId) {
                    return (viewerId == null || viewerId.equals(viewerA)) ? new int[]{virtualPetId} : new int[0];
                }
            };
            Registration reg = access.register(ownerEntityId, binding);
            assertTrue(mounts.hasBindings());

            EmbeddedChannel chA = new EmbeddedChannel(ingress.createDuplexHandler(viewerA, null, worldId));
            EmbeddedChannel chB = new EmbeddedChannel(ingress.createDuplexHandler(viewerB, null, worldId));
            try {
                // 1. Vanilla SetPassengers(owner, [realBoatPax]) is merged for viewerA and untouched for viewerB
                ClientboundSetPassengersPacket vanillaPax =
                        ExternalMountRegistry.encodePassengersPacket(ownerEntityId, new int[]{realBoatPax});
                chA.writeOutbound(vanillaPax);
                chB.writeOutbound(vanillaPax);

                ClientboundSetPassengersPacket outA = assertInstanceOf(ClientboundSetPassengersPacket.class, chA.readOutbound());
                assertEquals(ownerEntityId, outA.getVehicle());
                assertArrayEquals(new int[]{realBoatPax, virtualPetId}, outA.getPassengers());

                ClientboundSetPassengersPacket outB = assertInstanceOf(ClientboundSetPassengersPacket.class, chB.readOutbound());
                assertArrayEquals(new int[]{realBoatPax}, outB.getPassengers());
                assertArrayEquals(new int[]{realBoatPax}, mounts.realPassengersOf(ownerEntityId));

                // 2. Standalone AddEntity(owner) triggers immediate SetPassengers replay for viewerA only
                ClientboundAddEntityPacket addOwner = new ClientboundAddEntityPacket(
                        ownerEntityId, UUID.randomUUID(), 8.0, 64.0, 8.0, 0.0F, 0.0F,
                        EntityTypes.PLAYER, 0, Vec3.ZERO, 0.0F
                );
                chA.writeOutbound(addOwner);
                chB.writeOutbound(addOwner);

                assertInstanceOf(ClientboundAddEntityPacket.class, chA.readOutbound());
                ClientboundSetPassengersPacket replayA = assertInstanceOf(ClientboundSetPassengersPacket.class, chA.readOutbound());
                assertEquals(ownerEntityId, replayA.getVehicle());
                assertArrayEquals(new int[]{realBoatPax, virtualPetId}, replayA.getPassengers());

                assertInstanceOf(ClientboundAddEntityPacket.class, chB.readOutbound());
                assertEquals(0, chB.outboundMessages().size());

                // 3a. Paper player-spawn Bundle(AddEntity + SetPassengers) rewrites inner SetPassengers with zero duplicate replay
                ClientboundSetPassengersPacket emptyVanilla =
                        ExternalMountRegistry.encodePassengersPacket(ownerEntityId, new int[0]);
                ClientboundBundlePacket spawnBundle = new ClientboundBundlePacket(List.of(addOwner, emptyVanilla));
                chA.writeOutbound(spawnBundle);

                ClientboundBundlePacket outBundle = assertInstanceOf(ClientboundBundlePacket.class, chA.readOutbound());
                List<Object> subList = new ArrayList<>();
                outBundle.subPackets().forEach(subList::add);
                assertEquals(2, subList.size());
                ClientboundSetPassengersPacket innerPax = assertInstanceOf(ClientboundSetPassengersPacket.class, subList.get(1));
                assertArrayEquals(new int[]{virtualPetId}, innerPax.getPassengers());
                assertEquals(0, chA.outboundMessages().size(), "Merged inner SetPassengers must not emit duplicate replay");

                // 3b. Bundle containing only AddEntity (no inner SetPassengers) emits 1 replay right after bundle
                ClientboundBundlePacket addOnlyBundle = new ClientboundBundlePacket(List.of(addOwner));
                chA.writeOutbound(addOnlyBundle);
                assertInstanceOf(ClientboundBundlePacket.class, chA.readOutbound());
                ClientboundSetPassengersPacket bundleReplay = assertInstanceOf(ClientboundSetPassengersPacket.class, chA.readOutbound());
                assertArrayEquals(new int[]{virtualPetId}, bundleReplay.getPassengers());

                // 4. Already-merged packet does not clobber cached realPassengers or duplicate virtual ID
                ClientboundSetPassengersPacket alreadyMerged =
                        ExternalMountRegistry.encodePassengersPacket(ownerEntityId, new int[]{realBoatPax, virtualPetId});
                chA.writeOutbound(alreadyMerged);
                ClientboundSetPassengersPacket passthrough = assertInstanceOf(ClientboundSetPassengersPacket.class, chA.readOutbound());
                assertArrayEquals(new int[]{realBoatPax, virtualPetId}, passthrough.getPassengers());
                assertEquals(0, mounts.realPassengersOf(ownerEntityId).length);

                // 5. Unregister cleans table and restores clean passthrough
                reg.close();
                assertFalse(mounts.hasBindings());
                ClientboundSetPassengersPacket restore = access.buildRestorePacket(ownerEntityId);
                assertEquals(0, restore.getPassengers().length);
            } finally {
                chA.finishAndReleaseAll();
                chB.finishAndReleaseAll();
            }
        }
    }
}
