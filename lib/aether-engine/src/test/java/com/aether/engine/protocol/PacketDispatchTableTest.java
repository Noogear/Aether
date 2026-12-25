package com.aether.engine.protocol;

import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.session.SessionRegistry;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundSetTitlesAnimationPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link PacketDispatchTable} subclass lookup, priority ordering, dynamic invalidation,
 * lazy {@link ClientboundBundlePacket} rewriting, and pipeline order diagnostics.
 */
final class PacketDispatchTableTest {

    @Test
    void supportsEmptySlotSuperclassMatchingPriorityOrderingAndUnregister() {
        PacketDispatchTable table = new PacketDispatchTable();
        PacketSlot empty = table.slotFor(String.class);
        assertNull(empty.inbound());
        assertFalse(empty.hasOutbound());
        assertFalse(empty.isBundle());

        List<String> order = new ArrayList<>();
        PacketHook late = new PacketHook() {
            @Override public Phase phase() { return Phase.INBOUND; }
            @Override public int priority() { return 20; }
            @Override public void handle(PacketContext ctx) { order.add("late"); }
        };
        PacketHook early = new PacketHook() {
            @Override public Phase phase() { return Phase.INBOUND; }
            @Override public int priority() { return -5; }
            @Override public void handle(PacketContext ctx) { order.add("early"); }
        };

        table.register(ServerboundMovePlayerPacket.class, late);
        table.register(ServerboundMovePlayerPacket.class, early);

        PacketSlot posSlot = table.slotFor(ServerboundMovePlayerPacket.Pos.class);
        PacketSlot rotSlot = table.slotFor(ServerboundMovePlayerPacket.Rot.class);
        assertEquals(2, posSlot.inbound().length);
        assertEquals(2, rotSlot.inbound().length);

        for (PacketHook hook : posSlot.inbound()) {
            hook.handle(null);
        }
        assertEquals(List.of("early", "late"), order);

        table.unregister(early);
        order.clear();
        PacketSlot afterUnregister = table.slotFor(ServerboundMovePlayerPacket.Pos.class);
        assertEquals(1, afterUnregister.inbound().length);
        afterUnregister.inbound()[0].handle(null);
        assertEquals(List.of("late"), order);

        table.unregister(late);
        assertNull(table.slotFor(ServerboundMovePlayerPacket.Pos.class).inbound());
    }

    @Test
    void bundleHandlingReusesUntouchedAndRebuildsLazilyOnReplaceOrCancel() {
        UUID playerId = UUID.randomUUID();
        SessionRegistry sessions = SessionRegistry.forStandalone();
        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup("bundle-test", 1, null, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline pipeline = new ProtocolPipeline(loops, sessions)) {
            assertTrue(pipeline.hasInboundHooksFor(ServerboundMovePlayerPacket.Pos.class));
            assertFalse(pipeline.hasInboundHooksFor(String.class));
            assertFalse(pipeline.hasOutboundHooksFor(ClientboundSetTitlesAnimationPacket.class));

            EmbeddedChannel channel = new EmbeddedChannel(pipeline.createDuplexHandler(playerId, null, UUID.randomUUID()));
            try {
                var p1 = new ClientboundSetTitlesAnimationPacket(1, 10, 1);
                var p2 = new ClientboundSetTitlesAnimationPacket(2, 20, 2);
                var p3 = new ClientboundSetTitlesAnimationPacket(3, 30, 3);
                var untouched = new ClientboundBundlePacket(List.of(p1, p2));

                channel.writeOutbound(untouched);
                assertSame(untouched, channel.readOutbound());

                var replacement = new ClientboundSetTitlesAnimationPacket(99, 99, 99);
                PacketHook mutator = new PacketHook() {
                    @Override public Phase phase() { return Phase.OUTBOUND_TRANSFORM; }
                    @Override public void handle(PacketContext ctx) {
                        ClientboundSetTitlesAnimationPacket cur = (ClientboundSetTitlesAnimationPacket) ctx.packet();
                        if (cur.getFadeIn() == 2) {
                            ctx.replacePacket(replacement);
                        } else if (cur.getFadeIn() == 3) {
                            ctx.cancel();
                        }
                    }
                };
                pipeline.dispatchTable().register(ClientboundSetTitlesAnimationPacket.class, mutator);
                assertTrue(pipeline.hasOutboundHooksFor(ClientboundSetTitlesAnimationPacket.class));

                var mixed = new ClientboundBundlePacket(List.of(p1, p2, p3));
                channel.writeOutbound(mixed);
                ClientboundBundlePacket out = assertInstanceOf(ClientboundBundlePacket.class, channel.readOutbound());
                assertNotSame(mixed, out);

                List<Packet<? super ClientGamePacketListener>> subs = new ArrayList<>();
                out.subPackets().forEach(subs::add);
                assertEquals(2, subs.size());
                assertSame(p1, subs.get(0));
                assertSame(replacement, subs.get(1));

                pipeline.dispatchTable().unregister(mutator);
                assertFalse(pipeline.hasOutboundHooksFor(ClientboundSetTitlesAnimationPacket.class));
            } finally {
                channel.finishAndReleaseAll();
            }
        }
    }

    @Test
    void detectsExternalHandlerPlacedBeforeAetherPipeline() {
        SessionRegistry sessions = SessionRegistry.forStandalone();
        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup("order-test", 1, null, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline pipeline = new ProtocolPipeline(loops, sessions)) {
            assertFalse(pipeline.hasPipelineOrderWarning());
            EmbeddedChannel channel = new EmbeddedChannel();
            try {
                channel.pipeline().addLast("packetevents", new ChannelDuplexHandler());
                channel.pipeline().addLast(ProtocolPipeline.HANDLER_NAME,
                        pipeline.createDuplexHandler(UUID.randomUUID(), null, UUID.randomUUID()));
                assertTrue(pipeline.hasPipelineOrderWarning());
            } finally {
                channel.finishAndReleaseAll();
            }
        }
    }
}
