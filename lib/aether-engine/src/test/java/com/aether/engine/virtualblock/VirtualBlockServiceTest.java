package com.aether.engine.virtualblock;

import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.loop.TestShardScheduler;
import com.aether.engine.item.BlockRegistry;
import com.aether.engine.item.CustomBlockProvider;
import com.aether.engine.item.Materials;
import com.aether.engine.protocol.ProtocolPipeline;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.ui.menu.MenuKind;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import it.unimi.dsi.fastutil.shorts.Short2ObjectMap;
import it.unimi.dsi.fastutil.shorts.Short2ObjectOpenHashMap;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.network.HandlerNames;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockChangedAckPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundLevelEventPacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import net.minecraft.network.protocol.game.ServerGamePacketListener;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.craftbukkit.block.data.CraftBlockData;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link VirtualBlockService} anchor indexing, per-viewer outbound packet masking,
 * and inbound break/use native-queue packet wrapping without server-thread switches.
 */
final class VirtualBlockServiceTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void perViewerOutboundMaskingCoversBlockSectionBundleAndChunkOverlays() {
        UUID worldId = UUID.randomUUID();
        UUID viewerA = UUID.randomUUID();
        UUID viewerB = UUID.randomUUID();
        BlockPos anchor = new BlockPos(8, 80, 8);
        BlockPos neighbor = new BlockPos(9, 80, 8);
        BlockData maskA = CraftBlockData.createData(Blocks.STONE.defaultBlockState());
        BlockData maskB = CraftBlockData.createData(Blocks.DIAMOND_ORE.defaultBlockState());

        try (var loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 1, ex -> { throw new AssertionError(ex); });
             var sessions = SessionRegistry.forStandalone();
             var pipeline = new ProtocolPipeline(loops, sessions);
             var service = new VirtualBlockService(null, pipeline, sessions, true)) {

            assertFalse(service.access().hasAnchors());
            ClientboundBlockUpdatePacket passthrough = new ClientboundBlockUpdatePacket(anchor, Blocks.BEDROCK.defaultBlockState());
            assertSame(passthrough, service.access().rewriteBlockUpdate(worldId, viewerA, null, passthrough));

            VirtualBlockProvider provider = new VirtualBlockProvider() {
                @Override
                public @Nullable BlockData resolveMask(UUID w, int x, int y, int z, UUID viewerId, @Nullable Player viewer) {
                    return viewerId.equals(viewerA) ? maskA : maskB;
                }

                @Override
                public BreakOutcome onBreak(BreakContext context) {
                    return BreakOutcome.vanilla(maskA, true);
                }
            };
            Registration reg = service.register(worldId, anchor.getX(), anchor.getY(), anchor.getZ(), provider);
            assertEquals(1, service.anchorCount());
            assertTrue(service.access().hasAnchors());

            ClientboundBlockUpdatePacket rewrittenA = service.access().rewriteBlockUpdate(worldId, viewerA, null, passthrough);
            ClientboundBlockUpdatePacket rewrittenB = service.access().rewriteBlockUpdate(worldId, viewerB, null, passthrough);
            assertEquals(Blocks.STONE.defaultBlockState(), rewrittenA.getBlockState());
            assertEquals(Blocks.DIAMOND_ORE.defaultBlockState(), rewrittenB.getBlockState());

            ClientboundBlockUpdatePacket nonBedrock = new ClientboundBlockUpdatePacket(anchor, Blocks.OAK_LOG.defaultBlockState());
            assertSame(nonBedrock, service.access().rewriteBlockUpdate(worldId, viewerA, null, nonBedrock));

            Short2ObjectMap<BlockState> secUpdates = new Short2ObjectOpenHashMap<>();
            secUpdates.put(SectionPos.sectionRelativePos(anchor), Blocks.BEDROCK.defaultBlockState());
            secUpdates.put(SectionPos.sectionRelativePos(neighbor), Blocks.DIRT.defaultBlockState());
            ClientboundSectionBlocksUpdatePacket secPacket =
                    new ClientboundSectionBlocksUpdatePacket(SectionPos.of(anchor), secUpdates);
            ClientboundSectionBlocksUpdatePacket rewrittenSec =
                    service.access().rewriteSectionUpdate(worldId, viewerB, null, secPacket);
            assertNotSame(secPacket, rewrittenSec);

            Short2ObjectMap<BlockState> otherSecUpdates = new Short2ObjectOpenHashMap<>();
            BlockPos farPos = new BlockPos(96, 80, 96);
            otherSecUpdates.put(SectionPos.sectionRelativePos(farPos), Blocks.BEDROCK.defaultBlockState());
            ClientboundSectionBlocksUpdatePacket farSecPacket =
                    new ClientboundSectionBlocksUpdatePacket(SectionPos.of(farPos), otherSecUpdates);
            assertSame(farSecPacket, service.access().rewriteSectionUpdate(worldId, viewerB, null, farSecPacket));
            List<BlockState> seen = new ArrayList<>();
            rewrittenSec.runUpdates((p, state) -> {
                if (p.equals(anchor)) assertEquals(Blocks.DIAMOND_ORE.defaultBlockState(), state);
                if (p.equals(neighbor)) assertEquals(Blocks.DIRT.defaultBlockState(), state);
                seen.add(state);
            });
            assertEquals(2, seen.size());

            ClientboundBundlePacket bundle = new ClientboundBundlePacket(List.of(passthrough, nonBedrock));
            ClientboundBundlePacket rewrittenBundle = service.access().rewriteBundle(worldId, viewerA, null, bundle);
            assertNotSame(bundle, rewrittenBundle);
            var subIt = rewrittenBundle.subPackets().iterator();
            assertEquals(Blocks.STONE.defaultBlockState(),
                    assertInstanceOf(ClientboundBlockUpdatePacket.class, subIt.next()).getBlockState());
            assertSame(nonBedrock, subIt.next());

            List<ClientboundBlockUpdatePacket> overlays = new ArrayList<>();
            service.access().collectChunkOverlays(worldId, viewerB, null, anchor.getX() >> 4, anchor.getZ() >> 4, overlays);
            assertEquals(1, overlays.size());
            assertEquals(anchor, overlays.getFirst().getPos());
            assertEquals(Blocks.DIAMOND_ORE.defaultBlockState(), overlays.getFirst().getBlockState());

            overlays.clear();
            service.access().collectChunkOverlays(worldId, viewerB, null, 5, 5, overlays);
            assertTrue(overlays.isEmpty());

            reg.close();
            assertEquals(0, service.anchorCount());
            assertFalse(service.access().hasAnchors());
        }
    }

    @Test
    void inboundActionAndUsePacketsWrapOnlyRegisteredAnchorsAndPreservePacketType() {
        UUID worldId = UUID.randomUUID();
        UUID playerId = UUID.randomUUID();
        BlockPos anchor = new BlockPos(8, 80, 8);
        BlockPos other = new BlockPos(12, 80, 12);
        BlockData mask = CraftBlockData.createData(Blocks.BARREL.defaultBlockState());

        try (var loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 1, ex -> { throw new AssertionError(ex); });
             var sessions = SessionRegistry.forStandalone();
             var pipeline = new ProtocolPipeline(loops, sessions);
             var service = new VirtualBlockService(null, pipeline, sessions, true)) {

            service.register(worldId, anchor.getX(), anchor.getY(), anchor.getZ(), new VirtualBlockProvider() {
                @Override
                public @Nullable BlockData resolveMask(UUID w, int x, int y, int z, UUID viewerId, @Nullable Player viewer) {
                    return mask;
                }

                @Override
                public BreakOutcome onBreak(BreakContext context) {
                    return BreakOutcome.vanilla(mask, true);
                }
            });

            var startAnchor = new ServerboundPlayerActionPacket(
                    ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK, anchor, Direction.UP, 7
            );
            Packet<ServerGamePacketListener> wrappedAction =
                    service.access().interceptPlayerAction(worldId, playerId, startAnchor);
            assertNotSame(startAnchor, wrappedAction);
            assertEquals(startAnchor.type(), wrappedAction.type());

            var swapAction = new ServerboundPlayerActionPacket(
                    ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND, anchor, Direction.UP, 8
            );
            assertNull(service.access().interceptPlayerAction(worldId, playerId, swapAction));

            var startOther = new ServerboundPlayerActionPacket(
                    ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK, other, Direction.UP, 9
            );
            assertNull(service.access().interceptPlayerAction(worldId, playerId, startOther));

            var useAnchor = new ServerboundUseItemOnPacket(
                    InteractionHand.MAIN_HAND,
                    new BlockHitResult(Vec3.atCenterOf(anchor), Direction.UP, anchor, false),
                    11
            );
            Packet<ServerGamePacketListener> wrappedUse =
                    service.access().interceptUseItemOn(worldId, playerId, useAnchor);
            assertNotSame(useAnchor, wrappedUse);
            assertEquals(useAnchor.type(), wrappedUse.type());

            var useOther = new ServerboundUseItemOnPacket(
                    InteractionHand.MAIN_HAND,
                    new BlockHitResult(Vec3.atCenterOf(other), Direction.UP, other, false),
                    12
            );
            assertNull(service.access().interceptUseItemOn(worldId, playerId, useOther));
        }
    }

    @Test
    void pipelineInboundHookDeliversWrappedPacketToPacketHandler() {
        UUID worldId = UUID.randomUUID();
        UUID playerId = UUID.randomUUID();
        BlockPos anchor = new BlockPos(8, 80, 8);
        BlockData mask = CraftBlockData.createData(Blocks.COBBLESTONE.defaultBlockState());
        List<Object> received = new ArrayList<>();

        try (var loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 1, ex -> { throw new AssertionError(ex); });
             var sessions = SessionRegistry.forStandalone();
             var pipeline = new ProtocolPipeline(loops, sessions);
             var service = new VirtualBlockService(null, pipeline, sessions, true)) {

            assertTrue(pipeline.hasInboundHooksFor(ServerboundPlayerActionPacket.class));
            assertTrue(pipeline.hasInboundHooksFor(ServerboundUseItemOnPacket.class));
            assertTrue(pipeline.hasOutboundHooksFor(ClientboundBlockUpdatePacket.class));
            assertTrue(pipeline.hasOutboundHooksFor(ClientboundSectionBlocksUpdatePacket.class));

            service.register(worldId, anchor.getX(), anchor.getY(), anchor.getZ(), new VirtualBlockProvider() {
                @Override
                public @Nullable BlockData resolveMask(UUID w, int x, int y, int z, UUID viewerId, @Nullable Player viewer) {
                    return mask;
                }

                @Override
                public BreakOutcome onBreak(BreakContext context) {
                    return BreakOutcome.vanilla(mask, true);
                }
            });

            EmbeddedChannel channel = new EmbeddedChannel();
            channel.pipeline().addLast(HandlerNames.PACKET_HANDLER, new ChannelInboundHandlerAdapter() {
                @Override
                public void channelRead(ChannelHandlerContext ctx, Object msg) {
                    received.add(msg);
                }
            });
            try {
                // Verify through PacketTags + duplex integration via outbound BlockUpdate rewrite as well.
                var stopAnchor = new ServerboundPlayerActionPacket(
                        ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK, anchor, Direction.UP, 3
                );
                Packet<ServerGamePacketListener> wrapped =
                        service.access().interceptPlayerAction(worldId, playerId, stopAnchor);
                channel.writeInbound(wrapped);
                assertEquals(1, received.size());
                assertSame(wrapped, received.getFirst());
            } finally {
                channel.finishAndReleaseAll();
            }
        }
    }

    @Test
    void extendedContainerMenuKindsExposeExactVanillaSlotCounts() {
        assertEquals(27, MenuKind.SHULKER_BOX.size());
        assertEquals(3, MenuKind.FURNACE.size());
        assertEquals(3, MenuKind.BLAST_FURNACE.size());
        assertEquals(3, MenuKind.SMOKER.size());
        assertEquals(5, MenuKind.BREWING_STAND.size());
    }

    @Test
    void miningSpeedScaleRatioAndBlockRegistryVirtualBlockSpiWorkCleanly() {
        assertTrue(Double.isNaN(VirtualBlockMiningSpeed.computeScaleRatio(0.05F, 0.05F)));
        assertTrue(Double.isNaN(VirtualBlockMiningSpeed.computeScaleRatio(0.0F, 0.05F)));
        assertEquals(0.25D, VirtualBlockMiningSpeed.computeScaleRatio(0.04F, 0.01F), 1e-6);
        assertEquals(0.001D, VirtualBlockMiningSpeed.computeScaleRatio(1.0F, 0.0F), 1e-6);

        BlockData visual = CraftBlockData.createData(Blocks.NOTE_BLOCK.defaultBlockState());
        BlockData server = CraftBlockData.createData(Blocks.IRON_ORE.defaultBlockState());
        var expectedSpec = new CustomBlockProvider.VirtualBlockSpec(visual, server, true, 3.0F, true, 0.5F, null);

        try (BlockRegistry blocks = new BlockRegistry()) {
            blocks.registerProvider(new CustomBlockProvider() {
                @Override public String namespace() { return "craftengine"; }
                @Override public List<String> aliases() { return List.of("ce"); }
                @Override public @Nullable String identifyBlock(Block block) { return null; }
                @Override public VirtualBlockSpec resolveVirtualBlock(String localId, Map<String, String> props) {
                    return "default:ruby_ore".equals(localId) ? expectedSpec : null;
                }
                @Override public boolean isCorrectTool(String localId, Map<String, String> props, ItemStack tool) {
                    return "default:ruby_ore".equals(localId);
                }
                @Override public boolean place(Location loc, String localId, Map<String, String> props, PlaceOptions opt) {
                    return true;
                }
                @Override public boolean remove(Block block, @Nullable Player player, RemoveOptions opt) {
                    return false;
                }
            }, "test");

            long beforeEpoch = blocks.epoch();
            assertSame(expectedSpec, blocks.resolveVirtualBlock("ce:default:ruby_ore", Map.of()));
            assertSame(expectedSpec, blocks.resolveVirtualBlock("craftengine:default:ruby_ore", Map.of()));
            assertNull(blocks.resolveVirtualBlock("ce:default:unknown", Map.of()));
            assertTrue(blocks.bumpEpoch() > beforeEpoch);
        }
    }

    @Test
    void virtualBlockTypesUsesExactNmsCollisionShapesAndClassifiesContainersWithoutHardcodedLists() {
        // Full 1x1x1 mineable cubes (including transparent full cubes, workstations, and shulker boxes)
        for (Material m : List.of(
                Material.STONE, Material.GRASS_BLOCK, Material.BARREL, Material.SHULKER_BOX,
                Material.RED_SHULKER_BOX, Material.BLUE_SHULKER_BOX, Material.CRAFTING_TABLE,
                Material.LOOM, Material.SMITHING_TABLE, Material.CARTOGRAPHY_TABLE,
                Material.FURNACE, Material.BLAST_FURNACE, Material.SMOKER,
                Material.DISPENSER, Material.DROPPER, Material.CRAFTER,
                Material.GLASS, Material.ICE, Material.OBSIDIAN, Material.OAK_LEAVES
        )) {
            assertTrue(VirtualBlockTypes.isFullCubeSolid(m), "Expected full-cube solid: " + m);
            assertTrue(VirtualBlockTypes.isMineableFullCube(m), "Expected mineable full cube: " + m);
        }

        // Unbreakable full cubes: full-cube geometry (except bedrock), but NOT survival-mineable
        assertFalse(VirtualBlockTypes.isFullCubeSolid(Material.BEDROCK));
        assertFalse(VirtualBlockTypes.isMineableFullCube(Material.BEDROCK));
        assertTrue(VirtualBlockTypes.isFullCubeSolid(Material.BARRIER));
        assertFalse(VirtualBlockTypes.isMineableFullCube(Material.BARRIER));
        assertFalse(VirtualBlockTypes.isMineableFullCube(Material.COMMAND_BLOCK));
        assertFalse(VirtualBlockTypes.isMineableFullCube(Material.STRUCTURE_BLOCK));

        // Non-full-cube blocks, fluids, air, and non-block items automatically rejected via NMS VoxelShape
        for (Material m : List.of(
                Material.AIR, Material.CAVE_AIR, Material.VOID_AIR,
                Material.WATER, Material.LAVA,
                Material.CHEST, Material.TRAPPED_CHEST, Material.ENDER_CHEST,
                Material.OAK_SLAB, Material.OAK_STAIRS, Material.OAK_FENCE,
                Material.COBBLESTONE_WALL, Material.OAK_TRAPDOOR, Material.OAK_DOOR,
                Material.WHITE_CARPET, Material.GLASS_PANE,
                Material.ANVIL, Material.ENCHANTING_TABLE, Material.HOPPER,
                Material.CAULDRON, Material.BREWING_STAND, Material.CAMPFIRE,
                Material.LANTERN, Material.BELL, Material.FARMLAND, Material.DIRT_PATH,
                Material.SOUL_SAND, Material.HONEY_BLOCK, Material.MUD,
                Material.SNOW, Material.CACTUS, Material.POWDER_SNOW, Material.SCAFFOLDING,
                Material.DIAMOND
        )) {
            assertFalse(VirtualBlockTypes.isFullCubeSolid(m), "Expected non-full-cube: " + m);
            assertFalse(VirtualBlockTypes.isMineableFullCube(m), "Expected non-mineable full cube: " + m);
        }

        // BlockData overload verifies real NMS BlockState collision shapes (e.g. CraftEngine custom glass vs slab)
        assertTrue(VirtualBlockTypes.isFullCubeSolid(CraftBlockData.createData(Blocks.GLASS.defaultBlockState())));
        assertFalse(VirtualBlockTypes.isFullCubeSolid(CraftBlockData.createData(Blocks.OAK_SLAB.defaultBlockState())));
        assertFalse(VirtualBlockTypes.isFullCubeSolid(CraftBlockData.createData(Blocks.BEDROCK.defaultBlockState())));

        // Container, workstation, and furnace protocol classification covers all 17 shulker boxes dynamically
        int shulkerCount = 0;
        for (Material m : Material.values()) {
            if (!m.isLegacy() && (m == Material.SHULKER_BOX || m.name().endsWith("_SHULKER_BOX"))) {
                assertEquals(MenuKind.SHULKER_BOX, VirtualBlockTypes.containerMenuKind(m));
                shulkerCount++;
            }
        }
        assertEquals(17, shulkerCount);
        assertEquals(MenuKind.CHEST_3, VirtualBlockTypes.containerMenuKind(Material.BARREL));
        assertEquals(MenuKind.GRID_3X3, VirtualBlockTypes.containerMenuKind(Material.DISPENSER));
        assertEquals(MenuKind.GRID_3X3, VirtualBlockTypes.containerMenuKind(Material.DROPPER));
        assertEquals(MenuKind.GRID_3X3, VirtualBlockTypes.containerMenuKind(Material.CRAFTER));
        assertEquals(MenuKind.FURNACE, VirtualBlockTypes.containerMenuKind(Material.FURNACE));
        assertEquals(MenuKind.BLAST_FURNACE, VirtualBlockTypes.containerMenuKind(Material.BLAST_FURNACE));
        assertEquals(MenuKind.SMOKER, VirtualBlockTypes.containerMenuKind(Material.SMOKER));
        assertNull(VirtualBlockTypes.containerMenuKind(Material.STONE));
        assertEquals(VirtualFurnaceKind.BLAST_FURNACE, VirtualBlockTypes.furnaceKind(Material.BLAST_FURNACE));
        assertEquals(VirtualFurnaceKind.SMOKER, VirtualBlockTypes.furnaceKind(MenuKind.SMOKER));
        assertEquals(VirtualWorkstationKind.CRAFTING_TABLE, VirtualBlockTypes.workstationKind(Material.CRAFTING_TABLE));
        assertEquals(VirtualWorkstationKind.CARTOGRAPHY_TABLE, VirtualBlockTypes.workstationKind(Material.CARTOGRAPHY_TABLE));

        // Shared Materials air + token matching helpers
        assertTrue(Materials.isAir(null));
        assertTrue(Materials.isAir(Material.AIR));
        assertTrue(Materials.isAir(Material.CAVE_AIR));
        assertTrue(Materials.isAir(Material.VOID_AIR));
        assertFalse(Materials.isAir(Material.STONE));
        assertEquals(Material.GRASS_BLOCK, Materials.match("minecraft:grass_block"));
        assertEquals(Material.GRASS_BLOCK, Materials.match("grass-block"));
        assertEquals(Material.GRASS_BLOCK, Materials.matchNormalized("grassblock"));
        assertNull(Materials.match("ce:default:ruby_ore"));
    }

    @Test
    void breakBundleCombinesOverrideUpdateAckAndEffectIntoSinglePacket() {
        BlockPos pos = new BlockPos(4, 70, -6);
        BlockState broken = Blocks.COBBLESTONE.defaultBlockState();
        BlockData nextMask = CraftBlockData.createData(Blocks.IRON_ORE.defaultBlockState());
        Packet<ClientGamePacketListener> clearOverride = new ClientboundUpdateAttributesPacket(1, List.of());

        ClientboundBundlePacket full = VirtualBlockHandler.buildBreakBundle(
                pos, 42, broken, VirtualBlockProvider.BreakOutcome.vanilla(nextMask, true), clearOverride
        );
        List<Packet<? super ClientGamePacketListener>> subs = new ArrayList<>();
        full.subPackets().forEach(subs::add);
        assertEquals(4, subs.size());
        assertSame(clearOverride, subs.get(0));
        assertEquals(Blocks.IRON_ORE.defaultBlockState(),
                assertInstanceOf(ClientboundBlockUpdatePacket.class, subs.get(1)).getBlockState());
        assertEquals(42, assertInstanceOf(ClientboundBlockChangedAckPacket.class, subs.get(2)).sequence());
        assertInstanceOf(ClientboundLevelEventPacket.class, subs.get(3));

        ClientboundBundlePacket minimal = VirtualBlockHandler.buildBreakBundle(
                pos, 43, broken,
                new VirtualBlockProvider.BreakOutcome(null, List.of(), false, 0, false, false, true),
                null
        );
        subs.clear();
        minimal.subPackets().forEach(subs::add);
        assertEquals(2, subs.size());
        assertEquals(Blocks.BEDROCK.defaultBlockState(),
                assertInstanceOf(ClientboundBlockUpdatePacket.class, subs.get(0)).getBlockState());
        assertEquals(43, assertInstanceOf(ClientboundBlockChangedAckPacket.class, subs.get(1)).sequence());
    }
}
