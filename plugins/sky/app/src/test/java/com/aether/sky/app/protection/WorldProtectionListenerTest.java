package com.aether.sky.app.protection;

import com.aether.sky.api.Island;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.event.block.BlockFromToEvent;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class WorldProtectionListenerTest {

    @Test void eggTeleportsHaveBoundaryChecksWithoutFluidRules() {
        assertNull(WorldProtectionListener.flowRule(org.bukkit.Material.DRAGON_EGG));
        assertEquals("WATER_FLOW", WorldProtectionListener.flowRule(org.bukkit.Material.WATER).name());
        assertEquals("LAVA_FLOW", WorldProtectionListener.flowRule(org.bukkit.Material.LAVA).name());
    }

    @Test
    void directionalFlowAvoidsBlockLookupAndExplicitTargetsUseRealCoordinates() {
        var area = new Island.Area(0, 0, 32, 3, 15, 80);
        int x = area.minX();
        var source = block(x);
        assertTrue(WorldProtectionListener.containsFlow(area, new BlockFromToEvent(source, BlockFace.DOWN), x, 0));
        assertTrue(WorldProtectionListener.containsFlow(area, new BlockFromToEvent(source, BlockFace.EAST), x, 0));
        assertFalse(WorldProtectionListener.containsFlow(area, new BlockFromToEvent(source, BlockFace.WEST), x, 0));
        assertFalse(WorldProtectionListener.containsFlow(area, new BlockFromToEvent(source, block(x - 1)), x, 0));
        assertTrue(WorldProtectionListener.containsFlow(area, new BlockFromToEvent(source, block(x + 1)), x, 0));
    }

    @Test
    void pistonWindowMatchesBothEndpointsForEveryFaceIncludingVerticalMotion() {
        for (var size : List.of(1, 2, 25)) {
            var area = new Island.Area(-1, 0, 32, size, 25, 80);
            int x = area.minX() + 7, z = area.maxZ() - 7;
            for (var face : List.of(BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST, BlockFace.UP, BlockFace.DOWN)) {
                int dx = face.getModX(), dz = face.getModZ();
                for (int bx : edges(area.minX(), area.maxX())) {
                    for (int bz : edges(area.minZ(), area.maxZ())) {
                        boolean inside = area.contains(bx, bz) && area.contains(bx + dx, bz + dz);
                        assertEquals(inside, WorldProtectionListener.containsPush(area, x, z,
                                List.of(block(x, z), block(bx, bz)), face));
                        if (area.contains(bx, bz)) {
                            assertEquals(inside, WorldProtectionListener.containsPush(area, bx, bz, List.of(), face));
                        }
                    }
                }
            }
        }
    }

    private static int[] edges(int min, int max) {
        return new int[]{min - 1, min, min + 1, max - 1, max, max + 1};
    }

    private static Block block(int x) { return block(x, 0); }

    private static Block block(int x, int z) {
        return (Block) Proxy.newProxyInstance(Block.class.getClassLoader(), new Class<?>[]{Block.class},
                (p, method, args) -> switch (method.getName()) {
                    case "getX" -> x;
                    case "getZ" -> z;
                    default -> throw new AssertionError(method);
                });
    }

    @Test void boundaryFastPathNeverReadsBlockDataAwayFromTheEdge() {
        var area = new Island.Area(-2, 4, 32, 3, 15, 80);
        assertTrue(BoundaryListener.contained(area, block(area.minX() + 1, area.maxZ() - 1)));
        assertTrue(WorldProtectionListener.frozenWater(org.bukkit.Material.FROSTED_ICE));
        assertTrue(WorldProtectionListener.frozenWater(org.bukkit.Material.POWDER_SNOW));
        assertFalse(WorldProtectionListener.frozenWater(org.bukkit.Material.WATER));
    }

    @Test void pairedChestsAndCraftersUseTheirActualOutputs() {
        var chest = org.bukkit.block.data.type.Chest.class;
        for (var type : org.bukkit.block.data.type.Chest.Type.values()) {
            var data = chest.cast(Proxy.newProxyInstance(chest.getClassLoader(), new Class<?>[]{chest},
                    (p, method, args) -> switch (method.getName()) {
                        case "getFacing" -> BlockFace.NORTH;
                        case "getType" -> type;
                        default -> throw new AssertionError(method);
                    }));
            assertEquals(switch (type) {
                case LEFT -> BlockFace.EAST;
                case RIGHT -> BlockFace.WEST;
                case SINGLE -> BlockFace.SELF;
            }, BoundaryListener.output(data));
        }
        var crafter = org.bukkit.block.data.type.Crafter.class;
        for (var orientation : org.bukkit.block.Orientation.values()) {
            var data = crafter.cast(Proxy.newProxyInstance(crafter.getClassLoader(), new Class<?>[]{crafter},
                    (p, method, args) -> orientation));
            var face = orientation.name().split("_")[0];
            assertEquals(face.equals("UP") || face.equals("DOWN") ? BlockFace.SELF : BlockFace.valueOf(face),
                    BoundaryListener.output(data));
        }
    }
}
