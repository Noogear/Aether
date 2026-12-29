package com.aether.sky.addon.oneblock;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlLoader;
import com.aether.engine.item.BlockRegistry;
import com.aether.engine.item.CustomBlockProvider;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.virtualblock.VirtualFurnaceKind;
import com.aether.engine.virtualblock.VirtualWorkstationKind;
import com.aether.engine.world.ChunkTemplate;
import com.aether.sky.addon.oneblock.OneBlockConfig.BlockEntry;
import com.aether.sky.addon.oneblock.OneBlockConfig.PhaseCatalog;
import com.aether.sky.addon.oneblock.OneBlockConfig.PhaseConfig;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies per-phase {@code phases/*.yml} directory pack seeding, hot reload, atomic rollback,
 * solid-cube validation, starter templates, and deterministic stage selection.
 */
final class OneBlockConfigAndProgressTest {

    @Test
    void shippedPhaseDirectoryPackSeedsLoadsReloadsAndRollsBackAtomically(@TempDir Path dir) throws Exception {
        Path phasesDir = dir.resolve("phases");
        OneBlockPhasePack pack = OneBlockPhasePack.open(
                phasesDir,
                res -> OneBlockConfigAndProgressTest.class.getResourceAsStream("/" + res),
                null,
                null
        );
        for (String file : OneBlockPhasePack.DEFAULT_FILES) {
            assertTrue(Files.isRegularFile(phasesDir.resolve(file)), "Expected default phase file: " + file);
        }

        PhaseCatalog cfg = pack.get();
        assertEquals(6, cfg.phases().size());
        assertEquals("plains", cfg.phases().getFirst().id());
        assertEquals(0L, cfg.phases().getFirst().unlockAt());
        assertEquals(100.0D, cfg.phases().getFirst().totalWeight(), 1e-6);
        assertEquals(100.0D, cfg.phaseForMined(250L).totalWeight(), 1e-6);
        assertEquals(100.0D, cfg.phaseForMined(450L).totalWeight(), 1e-6);
        assertEquals(100.0D, cfg.phaseForMined(700L).totalWeight(), 1e-6);
        assertEquals(Material.BARREL, cfg.phases().getFirst().container().block());
        assertEquals(MenuKind.CHEST_3, cfg.phases().getFirst().container().menuKind());
        assertEquals(Material.FURNACE, cfg.phaseForMined(100L).container().block());
        assertEquals(MenuKind.FURNACE, cfg.phaseForMined(100L).container().menuKind());
        assertEquals(VirtualFurnaceKind.FURNACE, cfg.phaseForMined(100L).container().furnaceKind());
        assertEquals(Material.BLAST_FURNACE, cfg.phaseForMined(450L).container().block());
        assertEquals(MenuKind.BLAST_FURNACE, cfg.phaseForMined(450L).container().menuKind());
        assertEquals(VirtualFurnaceKind.BLAST_FURNACE, cfg.phaseForMined(450L).container().furnaceKind());
        assertEquals(Material.SHULKER_BOX, cfg.phaseForMined(5_000L).container().block());
        assertEquals(MenuKind.SHULKER_BOX, cfg.phaseForMined(5_000L).container().menuKind());
        assertNull(cfg.phaseForMined(5_000L).container().furnaceKind());
        PhaseConfig plains = cfg.phases().getFirst();
        assertEquals(Material.CRAFTING_TABLE, plains.blockAt(plains.blockCount() - 1));
        assertEquals(VirtualWorkstationKind.CRAFTING_TABLE, plains.workstationKindAt(plains.blockCount() - 1));
        assertNotNull(plains.containerTitleAt(plains.blockCount() - 1));
        assertEquals("end", cfg.phaseForMined(5_000L).id());
        assertNull(cfg.nextPhase(cfg.phases().getLast()));

        // Adding a custom phase file without explicit id derives id from filename and reloads cleanly.
        Path customFile = phasesDir.resolve("07_desert.yml");
        Files.writeString(customFile, """
                title: "<yellow>Desert"
                unlock-at: 2000
                blocks:
                  - "SANDSTONE:60"
                  - "TERRACOTTA:40"
                """, StandardCharsets.UTF_8);
        var preparedAdd = pack.prepareReload();
        preparedAdd.commit();
        preparedAdd.afterCommit();
        assertEquals(7, pack.get().phases().size());
        assertEquals("07_desert", pack.get().phaseForMined(2500L).id());

        // Setting enabled: false skips the file on reload without deleting it.
        Files.writeString(customFile, """
                enabled: false
                title: "<yellow>Desert"
                unlock-at: 2000
                blocks:
                  - "SANDSTONE:100"
                """, StandardCharsets.UTF_8);
        var preparedDisable = pack.prepareReload();
        preparedDisable.commit();
        assertEquals(6, pack.get().phases().size());

        // Duplicate phase id aborts commit atomically and preserves previous valid catalog.
        Files.writeString(customFile, """
                id: plains
                title: "<red>Duplicate"
                unlock-at: 2000
                blocks:
                  - "SANDSTONE:100"
                """, StandardCharsets.UTF_8);
        var preparedDup = pack.prepareReload();
        assertThrows(RuntimeException.class, preparedDup::commit);
        assertEquals(6, pack.get().phases().size());

        String rawConfig;
        try (InputStream in = Objects.requireNonNull(
                OneBlockConfigAndProgressTest.class.getResourceAsStream("/config.yml"), "config.yml")) {
            rawConfig = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        var cfgSection = YamlLoader.parseString(rawConfig);
        assertTrue(cfgSection.contains("private-drops"));
        assertTrue(cfgSection.contains("grid"));
        assertFalse(cfgSection.contains("phases"), "phases must live in phases/*.yml, not config.yml");
    }

    @Test
    void regularContainerBlocksPrecompileNativeMenuKindsAndRejectExcessRolls() {
        PhaseConfig phase = decodeSinglePhase("mixed", """
                title: "<gray>Mixed"
                unlock-at: 0
                blocks:
                  - "STONE:30"
                  - "FURNACE:10"
                  - "SMOKER:10"
                  - "DISPENSER:10"
                  - "RED_SHULKER_BOX:10"
                  - "CRAFTING_TABLE:10"
                  - "LOOM:10"
                  - "SMITHING_TABLE:5"
                  - "CARTOGRAPHY_TABLE:5"
                """);
        assertNull(phase.menuKindAt(0));
        assertNull(phase.workstationKindAt(0));
        assertEquals(MenuKind.FURNACE, phase.menuKindAt(1));
        assertEquals(VirtualFurnaceKind.FURNACE, VirtualFurnaceKind.fromMenuKind(phase.menuKindAt(1)));
        assertEquals(MenuKind.SMOKER, phase.menuKindAt(2));
        assertEquals(VirtualFurnaceKind.SMOKER, VirtualFurnaceKind.fromMenuKind(phase.menuKindAt(2)));
        assertEquals(MenuKind.GRID_3X3, phase.menuKindAt(3));
        assertEquals(MenuKind.SHULKER_BOX, phase.menuKindAt(4));
        assertEquals(VirtualWorkstationKind.CRAFTING_TABLE, phase.workstationKindAt(5));
        assertEquals(VirtualWorkstationKind.LOOM, phase.workstationKindAt(6));
        assertEquals(VirtualWorkstationKind.SMITHING_TABLE, phase.workstationKindAt(7));
        assertEquals(VirtualWorkstationKind.CARTOGRAPHY_TABLE, phase.workstationKindAt(8));

        ConfigDiagnostics badDiag = new ConfigDiagnostics();
        assertNull(OneBlockConfigCodec.decodePhaseFile("bad_furnace", YamlLoader.parseString("""
                title: "<red>Bad"
                unlock-at: 0
                blocks:
                  - "STONE:10"
                container:
                  interval: 10
                  block: FURNACE
                  rolls: 4
                  loot:
                    - weight: 1
                      item: { material: COAL, amount: 1 }
                """), badDiag));
        assertTrue(badDiag.hasErrors());
    }

    @Test
    void rejectsNonFullCubeBlocksAndMissingZeroPhase() {
        // Universal unbreakable/anchor exclusions work even in headless paper-api-only tests.
        ConfigDiagnostics diagBedrock = new ConfigDiagnostics();
        assertNull(OneBlockConfigCodec.decodePhaseFile("bedrock_pool", YamlLoader.parseString("""
                title: "<red>Bedrock"
                unlock-at: 0
                blocks:
                  - "BEDROCK:10"
                """), diagBedrock));
        assertTrue(diagBedrock.hasErrors());

        ConfigDiagnostics diagBarrier = new ConfigDiagnostics();
        assertNull(OneBlockConfigCodec.decodePhaseFile("barrier_pool", YamlLoader.parseString("""
                title: "<red>Barrier"
                unlock-at: 0
                blocks:
                  - "BARRIER:10"
                """), diagBarrier));
        assertTrue(diagBarrier.hasErrors());

        // Codec fail-fast validation rejects any block rejected by the engine geometry predicate.
        java.util.function.Predicate<Material> rejectNonCube =
                m -> m != Material.CHEST && m != Material.ENDER_CHEST && m != Material.OAK_SLAB;
        ConfigDiagnostics diag1 = new ConfigDiagnostics();
        assertNull(OneBlockConfigCodec.decodePhaseFile("broken", YamlLoader.parseString("""
                title: "<red>Broken"
                unlock-at: 0
                blocks:
                  - "CHEST:10"
                """), diag1, rejectNonCube));
        assertTrue(diag1.hasErrors());

        ConfigDiagnostics diag2 = new ConfigDiagnostics();
        assertNull(OneBlockConfigCodec.decodePhaseFile("broken_container", YamlLoader.parseString("""
                title: "<red>Broken"
                unlock-at: 0
                blocks:
                  - "STONE:10"
                container:
                  interval: 10
                  block: ENDER_CHEST
                  rolls: 1
                  loot:
                    - weight: 1
                      item: { material: APPLE, amount: 1 }
                """), diag2, rejectNonCube));
        assertTrue(diag2.hasErrors());

        PhaseConfig late = decodeSinglePhase("late", """
                title: "<gray>Late"
                unlock-at: 50
                blocks:
                  - "STONE:10"
                """);
        ConfigDiagnostics diag3 = new ConfigDiagnostics();
        assertNull(OneBlockPhasePack.compilePhaseCatalog(List.of(late), "phases/", diag3));
        assertTrue(diag3.hasErrors());
    }

    @Test
    void customBlockPoolEntriesAndEpochCacheSupportCraftEngineReloads() {
        PhaseConfig phase = decodeSinglePhase("custom_ores", """
                title: "<aqua>Custom Ores"
                unlock-at: 0
                blocks:
                  - "STONE:50"
                  - "ce:default:ruby_ore:30"
                  - id: "craftengine:default:magic_log"
                    weight: 20
                    properties:
                      axis: "y"
                """);
        assertEquals(3, phase.blockCount());
        assertFalse(phase.entryAt(0).isCustom());
        assertTrue(phase.entryAt(1).isCustom());
        assertEquals("ce:default:ruby_ore", phase.entryAt(1).customBlockId());
        assertEquals("y", phase.entryAt(2).customProperties().get("axis"));

        BlockData fakeVisual = (BlockData) java.lang.reflect.Proxy.newProxyInstance(
                BlockData.class.getClassLoader(), new Class<?>[]{BlockData.class}, (p, m, a) -> null
        );
        var fullCubeSpec = new CustomBlockProvider.VirtualBlockSpec(fakeVisual, fakeVisual, true, 3.0F, true, 0.5F, null);
        var nonCubeSpec = new CustomBlockProvider.VirtualBlockSpec(fakeVisual, fakeVisual, false, 1.0F, false, 1.0F, null);
        var unbreakableSpec = new CustomBlockProvider.VirtualBlockSpec(fakeVisual, fakeVisual, true, -1.0F, false, 1.0F, null);
        AtomicInteger resolveCalls = new AtomicInteger();

        try (BlockRegistry registry = new BlockRegistry()) {
            registry.registerProvider(new CustomBlockProvider() {
                @Override public String namespace() { return "craftengine"; }
                @Override public List<String> aliases() { return List.of("ce"); }
                @Override public @Nullable String identifyBlock(Block block) { return null; }
                @Override public VirtualBlockSpec resolveVirtualBlock(String localId, Map<String, String> props) {
                    resolveCalls.incrementAndGet();
                    if ("default:ruby_ore".equals(localId)) return fullCubeSpec;
                    if ("default:chair".equals(localId)) return nonCubeSpec;
                    if ("default:unbreakable".equals(localId)) return unbreakableSpec;
                    return null;
                }
                @Override public boolean place(Location loc, String localId, Map<String, String> props, PlaceOptions opt) {
                    return true;
                }
                @Override public boolean remove(Block block, @Nullable Player player, RemoveOptions opt) { return false; }
            }, "test");

            OneBlockBlockCache cache = new OneBlockBlockCache(registry, m -> fakeVisual);
            var resolved1 = cache.resolveCustom(phase.entryAt(1));
            var resolved2 = cache.resolveCustom(phase.entryAt(1));
            assertNotNull(resolved1);
            assertEquals(resolved1, resolved2);
            assertEquals(1, resolveCalls.get(), "Custom block lookup must be cached within same epoch");

            // Non-full-cube and unbreakable custom blocks must be rejected cleanly.
            assertNull(cache.resolveCustom(BlockEntry.custom("ce:default:chair", Map.of())));
            assertNull(cache.resolveCustom(BlockEntry.custom("ce:default:unbreakable", Map.of())));

            // CraftEngine reload bumps epoch -> cache transparently invalidates and re-resolves.
            registry.bumpEpoch();
            assertNotNull(cache.resolveCustom(phase.entryAt(1)));
            assertEquals(4, resolveCalls.get(), "Epoch bump must invalidate custom block cache");
        }
    }

    @Test
    void starterTemplatesProduceSingleBedrockOverworldAndSecondaryPlatforms() {
        ChunkTemplate overworld = OneBlockStarter.build(World.Environment.NORMAL);
        assertEquals(1, overworld.sizeX());
        assertEquals(1, overworld.sizeY());
        assertEquals(1, overworld.sizeZ());
        assertEquals("minecraft:bedrock", overworld.stateAt(0, 0, 0));

        ChunkTemplate nether = OneBlockStarter.build(World.Environment.NETHER);
        assertEquals(5, nether.sizeX());
        assertEquals("minecraft:bedrock", nether.stateAt(2, 0, 2));

        ChunkTemplate end = OneBlockStarter.build(World.Environment.THE_END);
        assertEquals("minecraft:bedrock", end.stateAt(2, 0, 2));
    }

    @Test
    void selectionIsDeterministicPerIslandAndPlayerWithAntiRepeatAndContainerStages() {
        PhaseConfig phase = decodeSinglePhase("plains", """
                title: "<green>Plains"
                unlock-at: 0
                blocks:
                  - "GRASS_BLOCK:40"
                  - "DIRT:30"
                  - "OAK_LOG:20"
                  - "CLAY:10"
                container:
                  interval: 10
                  block: BARREL
                  rolls: 2
                  loot:
                    - weight: 1
                      item: { material: BREAD, amount: 2 }
                """);

        UUID island1 = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID island2 = UUID.fromString("22222222-2222-2222-2222-222222222222");
        UUID playerA = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
        UUID playerB = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");

        for (int stage = 0; stage < 50; stage++) {
            Material first = OneBlockProgress.selectMaterial(island1, playerA, stage, phase);
            Material replay = OneBlockProgress.selectMaterial(island1, playerA, stage, phase);
            assertEquals(first, replay);
            if (stage > 0 && stage % 10 == 0) {
                assertEquals(Material.BARREL, first);
            } else if (stage > 0 && (stage - 1) % 10 != 0) {
                Material prev = OneBlockProgress.selectMaterial(island1, playerA, stage - 1, phase);
                assertNotEquals(prev, first, "Adjacent non-container stages must not repeat at stage " + stage);
            }
        }

        int diffPlayers = 0;
        int diffIslands = 0;
        for (int stage = 1; stage < 30; stage++) {
            if (stage % 10 == 0) continue;
            Material a1 = OneBlockProgress.selectMaterial(island1, playerA, stage, phase);
            Material b1 = OneBlockProgress.selectMaterial(island1, playerB, stage, phase);
            Material a2 = OneBlockProgress.selectMaterial(island2, playerA, stage, phase);
            if (a1 != b1) diffPlayers++;
            if (a1 != a2) diffIslands++;
        }
        assertTrue(diffPlayers > 5, "Different players on the same island must see distinct per-player sequences");
        assertTrue(diffIslands > 5, "Different islands for the same player must have independent sequences");
    }

    private static PhaseConfig decodeSinglePhase(String id, String yaml) {
        ConfigDiagnostics diag = new ConfigDiagnostics();
        PhaseConfig phase = Objects.requireNonNull(
                OneBlockConfigCodec.decodePhaseFile(id, YamlLoader.parseString(yaml), diag)
        );
        assertFalse(diag.hasErrors(), () -> diag.formatReport());
        return phase;
    }
}
