package com.aether.sky.app.protection;

import com.aether.sky.api.Island;
import com.aether.sky.app.config.IslandWorlds;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.permission.ActionTargetClassifier.Key;
import com.aether.sky.app.permission.IslandAccessSnapshot;
import com.aether.sky.app.permission.IslandGridDirectory;
import com.aether.sky.app.permission.PermissionFixture;
import com.aether.sky.domain.IslandStatus;
import com.aether.sky.domain.TriStateBitSet;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.event.block.BlockFromToEvent;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class WorldProtectionListenerTest {

    @Test void spawnAlwaysProtectsItsInteriorAndOutsideUsesOnlyConfiguredFlags() {
        var spawn = new IslandWorlds.Spawn(true, "main", -16, -16, 15, 15);
        var actions = Set.of(Key.FISH, Key.FALL_DAMAGE, Key.HUNGER_LOSS, Key.PLACE, Key.PVP, Key.ELYTRA_GLIDE);
        var policy = new IslandWorlds(org.bukkit.Difficulty.NORMAL, Map.of(), false, true, id -> false, spawn,
                new IslandWorlds.Outside(true, false, true, actions));
        for (var action : actions) {
            assertFalse(IslandProtection.outside(policy, "main", -16, 15, action));
            assertTrue(IslandProtection.outside(policy, "main", -17, 15, action));
            assertTrue(IslandProtection.outside(policy, "other", -16, 15, action));
        }
        assertFalse(IslandProtection.outside(policy, "main", 0, 0, Key.INTERACT));
        assertTrue(IslandProtection.outside(policy, "main", 16, 0, Key.INTERACT));
        assertFalse(IslandProtection.outside(policy, "main", 16, 0, Key.BREAK));
        assertEquals(Key.EGG, Key.forFlag("egg"));
        assertNull(Key.forFlag("unknown"));
    }

    @Test void blastsRequireALocalSourceAndTheActorsBlockPermissions(@TempDir Path folder) {
        var flags = PermissionFixture.loaded(folder);
        var world = world();
        var area = new Island.Area(0, 0, 32, 3, 15, 80);
        var island = new Island(UUID.randomUUID(), UUID.randomUUID(), "test", area, "classic", 1);
        var data = new IslandData(island, IslandStatus.ACTIVE, 0, "test", 0);
        flags.initialize(data, List.of("sky_islands"));
        var member = UUID.randomUUID();
        data.members().put(member, new IslandData.Member("member", TriStateBitSet.EMPTY));
        var access = new IslandAccessSnapshot(data, flags.requireLive());
        var entry = new IslandGridDirectory.Entry(island, null, IslandGridDirectory.Phase.ACTIVE, access);
        assertTrue(IslandProtection.sameIslandOrigin(entry, world, new Location(world, area.minX(), 80, 0)));
        assertFalse(IslandProtection.sameIslandOrigin(entry, world, new Location(world, area.minX() - 0.01, 80, 0)));
        assertFalse(IslandProtection.sameIslandOrigin(entry, world, new Location(world(), 0, 80, 0)));
        assertFalse(IslandProtection.sameIslandOrigin(entry, world, null));
        var plain = explosiveBlock(world, 0, Material.STONE);
        var restricted = explosiveBlock(world, 1, Material.SPAWNER);
        var targets = List.of(plain, restricted, explosiveBlock(world, area.maxX() + 1, Material.STONE));
        try (var registry = new com.aether.engine.item.BlockRegistry()) {
            var visitor = new ArrayList<>(targets);
            WorldProtectionListener.islandExplosion(world, 0, entry, visitor, UUID.randomUUID(), false, registry);
            assertTrue(visitor.isEmpty());
            var own = new ArrayList<>(targets);
            WorldProtectionListener.islandExplosion(world, 0, entry, own, member, false, registry);
            assertEquals(List.of(plain), own);
            var admin = new ArrayList<>(targets);
            WorldProtectionListener.islandExplosion(world, 0, entry, admin, member, true, registry);
            assertEquals(List.of(plain, restricted), admin);
        }
    }

    private static World world() {
        return (World) Proxy.newProxyInstance(World.class.getClassLoader(), new Class<?>[]{World.class},
                (p, method, args) -> { throw new AssertionError(method); });
    }

    private static Block explosiveBlock(World world, int x, Material material) {
        return (Block) Proxy.newProxyInstance(Block.class.getClassLoader(), new Class<?>[]{Block.class},
                (p, method, args) -> switch (method.getName()) {
                    case "getX" -> x;
                    case "getZ" -> 0;
                    case "getWorld" -> world;
                    case "getType" -> material;
                    case "equals" -> p == args[0];
                    default -> throw new AssertionError(method);
                });
    }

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
