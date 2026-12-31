package com.aether.sky.addon.oneblock.stage;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.ContentPacks;
import com.aether.core.config.YamlLoader;
import com.aether.engine.item.BlockRegistry;
import com.aether.engine.item.CustomBlockProvider;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.virtualblock.VirtualFurnaceKind;
import com.aether.engine.virtualblock.VirtualWorkstationKind;
import com.aether.engine.world.ChunkTemplate;
import com.aether.sky.addon.oneblock.OneBlockStarter;
import com.aether.sky.addon.oneblock.pack.OneBlockPackLoader;
import com.aether.sky.addon.oneblock.runtime.OneBlockBlockCache;
import com.aether.sky.addon.oneblock.runtime.OneBlockProgress;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.BlockEntry;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.ContainerSpec;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.PhaseCatalog;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.PhaseConfig;
import com.aether.sky.addon.oneblock.stage.OneBlockContainerLayout.LayoutMode;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.BlockStageEntry;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.ContainerStageEntry;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.MilestoneSpec;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.MobStageEntry;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.StageEntry;
import com.aether.sky.api.GameModeProfileCodecs;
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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies per-phase recursive {@code phases/**&#47;*.yml} directory pack seeding, multi-folder
 * hierarchy hot reload, atomic rollback, solid-cube validation, starter templates, and
 * deterministic stage selection.
 */
final class OneBlockConfigAndProgressTest {

    @Test
    void shippedPhaseDirectoryPackSeedsLoadsReloadsAndRollsBackAtomically(@TempDir Path dir) throws Exception {
        Path phasesDir = dir.resolve("packs/default/phases");
        var pack = new OneBlockPackLoader(dir, n -> getClass().getResourceAsStream("/" + n), null,
                () -> "default:full_challenge", () -> {});
        assertTrue(Files.isRegularFile(dir.resolve("packs/default/pack.yml")));
        assertTrue(Files.isRegularFile(dir.resolve("packs/default/spread.yml")));
        assertEquals(7, pack.get().spread.ruleCount());
        for (String file : ContentPacks.index("packs/default/phases.index", n -> getClass().getResourceAsStream("/" + n))) {
            assertTrue(Files.isRegularFile(phasesDir.resolve(file)), "Expected default phase file: " + file);
        }

        PhaseCatalog cfg = pack.get().phases;
        assertEquals(16, cfg.phases().size());
        assertEquals("default:plains", cfg.phases().getFirst().id());
        assertEquals(0L, cfg.phases().getFirst().unlockAt());
        assertEquals("default:end_city", cfg.phases().getLast().id());
        assertEquals(4900L, cfg.phases().getLast().unlockAt());
        assertEquals("default:end_city", cfg.phaseForMined(5_000L).id());
        assertNull(cfg.nextPhase(cfg.phases().getLast()));

        long prevUnlock = -1L;
        for (PhaseConfig phase : cfg.phases()) {
            assertTrue(phase.unlockAt() > prevUnlock, "Phases must be strictly ordered by unlock-at: " + phase.id());
            prevUnlock = phase.unlockAt();
            assertEquals(100.0D, phase.totalWeight(), 1e-6, "Entry weights must sum to 100 in " + phase.id());
            assertTrue(phase.replaceMilestones().length >= 1, "Baseline phase needs container milestone: " + phase.id());
            assertTrue(phase.overlayMilestones().length >= 1, "Baseline phase needs mob milestone: " + phase.id());
            for (MilestoneSpec ms : phase.replaceMilestones()) {
                for (StageEntry entry : ms.pool()) {
                    assertTrue(entry instanceof ContainerStageEntry, "Replace milestone must be container in " + phase.id());
                    ContainerSpec cs = ((ContainerStageEntry) entry).container();
                    assertEquals(Material.BARREL, cs.block(), "Baseline phases must use BARREL only: " + phase.id());
                    assertEquals(MenuKind.CHEST_3, cs.menuKind());
                    assertNull(cs.furnaceKind());
                    if (!cs.loot().isEmpty()) {
                        assertEquals(100.0D, cs.totalWeight(), 1e-6, "Loot weights must sum to 100 in " + phase.id());
                    }
                }
            }
            for (MilestoneSpec ms : phase.overlayMilestones()) {
                for (StageEntry entry : ms.pool()) {
                    assertTrue(entry instanceof MobStageEntry, "Overlay milestone must be mob in " + phase.id());
                    assertEquals(100.0D, ((MobStageEntry) entry).randomPool().totalWeight(), 1e-6);
                }
            }
            for (int i = 0; i < phase.entryCount(); i++) {
                assertTrue(phase.entryAt(i) instanceof BlockStageEntry, "Baseline pool must be blocks in " + phase.id());
                BlockStageEntry b = (BlockStageEntry) phase.entryAt(i);
                assertNull(b.menuKind(), "Baseline pool must not spawn container blocks in " + phase.id());
                assertNull(b.workstationKind(), "Baseline pool must not spawn workstations in " + phase.id());
            }
        }
        // Plains stage 25 hits high-priority CENTERED starter barrel; stage 50 hits periodic RANDOM supply barrel.
        PhaseConfig plains = cfg.phases().getFirst();
        StageEntry stage25 = OneBlockProgress.selectPrimaryEntry(UUID.randomUUID(), UUID.randomUUID(), 25, plains, c -> true);
        assertTrue(stage25 instanceof ContainerStageEntry);
        ContainerSpec starterSpec = ((ContainerStageEntry) stage25).container();
        assertEquals(LayoutMode.CENTERED, starterSpec.layout());
        assertEquals(4, starterSpec.fixed().size());
        StageEntry stage50 = OneBlockProgress.selectPrimaryEntry(UUID.randomUUID(), UUID.randomUUID(), 50, plains, c -> true);
        assertTrue(stage50 instanceof ContainerStageEntry);
        assertEquals(LayoutMode.RANDOM, ((ContainerStageEntry) stage50).container().layout());

        // Adding deeply nested .yml / .yaml phases with stable identifiers independent of paths.
        Path nestedYml = phasesDir.resolve("custom/events/winter/17_frost_spire.yml");
        Files.createDirectories(nestedYml.getParent());
        Files.writeString(nestedYml, """
                id: frost
                title: "<aqua>Frost Spire"
                unlock-at: 6000
                entries:
                  - { kind: block, block: SNOW_BLOCK, weight: 60 }
                  - { kind: block, block: PACKED_ICE, weight: 40 }
                """, StandardCharsets.UTF_8);
        Path nestedYaml = phasesDir.resolve("custom/astral/18_void_edge.yaml");
        Files.createDirectories(nestedYaml.getParent());
        Files.writeString(nestedYaml, """
                id: void_edge
                title: "<light_purple>Void Edge"
                unlock-at: 7500
                entries:
                  - { kind: block, block: END_STONE, weight: 100 }
                """, StandardCharsets.UTF_8);
        // Hidden directories at any depth must be skipped.
        Path hiddenFile = phasesDir.resolve("custom/.drafts/ignored.yml");
        Files.createDirectories(hiddenFile.getParent());
        Files.writeString(hiddenFile, """
                id: should_not_load
                title: "<red>Ignored"
                unlock-at: 8000
                entries:
                  - { kind: block, block: STONE, weight: 100 }
                """, StandardCharsets.UTF_8);

        var preparedAdd = pack.prepareReload();
        preparedAdd.commit();
        preparedAdd.afterCommit();
        assertEquals(18, pack.get().phases.phases().size());
        assertEquals("default:frost", pack.get().phases.phaseForMined(6500L).id());
        assertEquals("default:void_edge", pack.get().phases.phaseForMined(9000L).id());

        // Setting enabled: false skips nested files on reload without deleting them.
        Files.writeString(nestedYml, """
                enabled: false
                id: frost
                title: "<aqua>Frost Spire"
                unlock-at: 6000
                entries:
                  - { kind: block, block: SNOW_BLOCK, weight: 100 }
                """, StandardCharsets.UTF_8);
        Files.delete(nestedYaml);
        var preparedDisable = pack.prepareReload();
        preparedDisable.commit();
        preparedDisable.afterCommit();
        assertEquals(16, pack.get().phases.phases().size());

        // Cross-folder duplicate phase id aborts prepare atomically with path diagnostics.
        Files.writeString(nestedYml, """
                id: plains
                title: "<red>Duplicate"
                unlock-at: 6000
                entries:
                  - { kind: block, block: SANDSTONE, weight: 100 }
                """, StandardCharsets.UTF_8);
        RuntimeException dupEx = assertThrows(RuntimeException.class, pack::prepareReload);
        assertTrue(dupEx.getMessage().contains("vanilla/overworld/01_plains"), dupEx.getMessage());
        assertTrue(dupEx.getMessage().contains("custom/events/winter/17_frost_spire"), dupEx.getMessage());
        assertEquals(16, pack.get().phases.phases().size());

        // Pre-existing YAML inside a nested folder suppresses default pack re-seeding under CREATE_ONLY.
        Path customOnlyDir = dir.resolve("custom-only-phases");
        Path customStart = customOnlyDir.resolve("rpg/tier1/01_start.yml");
        Files.createDirectories(customStart.getParent());
        Files.writeString(customStart, """
                id: rpg_start
                title: "<gold>RPG Start"
                unlock-at: 0
                entries:
                  - { kind: block, block: STONE, weight: 100 }
                """, StandardCharsets.UTF_8);
        var customOnlyPack = OneBlockPhasePack.compileValidated(
                ContentPacks.read(customOnlyDir, "phases", null));
        assertEquals(1, customOnlyPack.phases().size());
        assertEquals("rpg_start", customOnlyPack.phases().getFirst().id());
        assertFalse(Files.exists(customOnlyDir.resolve("vanilla")), "Nested custom pack must not re-seed defaults");

        // Multi-pack drop-in & disable via packs/<id>/pack.yml
        Files.deleteIfExists(nestedYml);
        Path addonDir = dir.resolve("packs/winter_addon");
        Files.createDirectories(addonDir.resolve("phases"));
        Files.writeString(addonDir.resolve("pack.yml"), """
                enabled: true
                namespace: winter_addon
                name: "Winter Expansion"
                version: "1.0.0"
                priority: 10
                """, StandardCharsets.UTF_8);
        Files.writeString(addonDir.resolve("phases/frost.yml"), """
                id: winter_frost
                title: "<aqua>Winter Frost"
                unlock-at: 9000
                entries:
                  - { kind: block, block: SNOW_BLOCK, weight: 100 }
                """, StandardCharsets.UTF_8);
        Files.writeString(addonDir.resolve("spread.yml"), """
                rules:
                  SNOW_BLOCK:
                    chance: 0.25
                    radius: 2
                    vertical-radius: 1
                    max-blocks: 2
                    targets: [DIRT]
                    result: SNOW_BLOCK
                    particle: { type: snowflake }
                """, StandardCharsets.UTF_8);
        var addonReload = pack.prepareReload();
        addonReload.commit();
        addonReload.afterCommit();
        assertEquals(16, pack.get().phases.phases().size());
        assertEquals(7, pack.get().spread.ruleCount());
        var mainManifest = dir.resolve("packs/default/pack.yml");
        String manifest = Files.readString(mainManifest);
        Files.writeString(mainManifest, manifest.replace("requires: []", "requires: [winter_addon]"));
        var depend = pack.prepareReload();
        depend.commit();
        depend.afterCommit();
        assertEquals(17, pack.get().phases.phases().size());
        assertEquals(8, pack.get().spread.ruleCount());
        assertNotNull(pack.get().spread.ruleFor(Material.SNOW_BLOCK));

        // Disabling pack.yml cleanly removes its phases & spread rules on reload.
        Files.writeString(addonDir.resolve("pack.yml"), """
                enabled: false
                namespace: winter_addon
                """, StandardCharsets.UTF_8);
        assertThrows(RuntimeException.class, pack::prepareReload);
        Files.writeString(mainManifest, manifest);
        var disableAddon = pack.prepareReload();
        disableAddon.commit();
        disableAddon.afterCommit();
        assertEquals(16, pack.get().phases.phases().size());
        assertEquals(7, pack.get().spread.ruleCount());

        // Unknown key in pack.yml aborts reload atomically.
        Files.writeString(addonDir.resolve("pack.yml"), """
                enabled: true
                bogus: 1
                """, StandardCharsets.UTF_8);
        assertThrows(RuntimeException.class, pack::prepareReload);
        assertEquals(16, pack.get().phases.phases().size());

        String rawConfig;
        try (InputStream in = Objects.requireNonNull(
                OneBlockConfigAndProgressTest.class.getResourceAsStream("/config.yml"), "config.yml")) {
            rawConfig = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        var cfgSection = YamlLoader.parseString(rawConfig);
        assertTrue(cfgSection.contains("private-drops"));
        assertTrue(cfgSection.contains("grid"));
        assertFalse(cfgSection.contains("phases"), "phases must live in phases/**/*.yml, not config.yml");
        ConfigDiagnostics validCfgDiag = new ConfigDiagnostics();
        var fields = OneBlockConfigCodec.settingsFields(GameModeProfileCodecs.DIMENSION_FIELDS);
        assertNotNull(fields.decode(cfgSection, validCfgDiag));
        assertFalse(validCfgDiag.hasErrors(), () -> "Shipped config.yml has unknown keys: " + validCfgDiag.formatReport());
        ConfigDiagnostics badCfgDiag = new ConfigDiagnostics();
        assertNull(OneBlockConfigCodec.SETTINGS_CODEC.decode(YamlLoader.parseString("""
                preset: full_challenge
                unknown-root-key: true
                """), badCfgDiag));
        assertTrue(badCfgDiag.hasErrors(), "config.yml must reject unknown root keys");
        ConfigDiagnostics badGridDiag = new ConfigDiagnostics();
        assertNull(OneBlockConfigCodec.SETTINGS_CODEC.decode(YamlLoader.parseString("""
                preset: full_challenge
                grid:
                  spacing: 32
                  bogus: 1
                """), badGridDiag));
        assertTrue(badGridDiag.hasErrors(), "config.yml must reject unknown nested grid keys");
    }

    @Test
    void regularContainerBlocksPrecompileNativeMenuKindsAndRejectExcessRolls() {
        PhaseConfig phase = decodeSinglePhase("mixed", """
                title: "<gray>Mixed"
                unlock-at: 0
                entries:
                  - { kind: block, block: STONE, weight: 30 }
                  - { kind: block, block: FURNACE, weight: 10 }
                  - { kind: block, block: SMOKER, weight: 10 }
                  - { kind: block, block: DISPENSER, weight: 10 }
                  - { kind: block, block: RED_SHULKER_BOX, weight: 10 }
                  - { kind: block, block: CRAFTING_TABLE, weight: 10 }
                  - { kind: block, block: LOOM, weight: 10 }
                  - { kind: block, block: SMITHING_TABLE, weight: 5 }
                  - { kind: block, block: CARTOGRAPHY_TABLE, weight: 5 }
                """);
        assertNull(((BlockStageEntry) phase.entryAt(0)).menuKind());
        assertNull(((BlockStageEntry) phase.entryAt(0)).workstationKind());
        assertEquals(MenuKind.FURNACE, ((BlockStageEntry) phase.entryAt(1)).menuKind());
        assertEquals(VirtualFurnaceKind.FURNACE, VirtualFurnaceKind.fromMenuKind(((BlockStageEntry) phase.entryAt(1)).menuKind()));
        assertEquals(MenuKind.SMOKER, ((BlockStageEntry) phase.entryAt(2)).menuKind());
        assertEquals(VirtualFurnaceKind.SMOKER, VirtualFurnaceKind.fromMenuKind(((BlockStageEntry) phase.entryAt(2)).menuKind()));
        assertEquals(MenuKind.GRID_3X3, ((BlockStageEntry) phase.entryAt(3)).menuKind());
        assertEquals(MenuKind.SHULKER_BOX, ((BlockStageEntry) phase.entryAt(4)).menuKind());
        assertEquals(VirtualWorkstationKind.CRAFTING_TABLE, ((BlockStageEntry) phase.entryAt(5)).workstationKind());
        assertEquals(VirtualWorkstationKind.LOOM, ((BlockStageEntry) phase.entryAt(6)).workstationKind());
        assertEquals(VirtualWorkstationKind.SMITHING_TABLE, ((BlockStageEntry) phase.entryAt(7)).workstationKind());
        assertEquals(VirtualWorkstationKind.CARTOGRAPHY_TABLE, ((BlockStageEntry) phase.entryAt(8)).workstationKind());

        ConfigDiagnostics badDiag = new ConfigDiagnostics();
        assertNull(OneBlockConfigCodec.decodePhaseFile("bad_furnace", YamlLoader.parseString("""
                title: "<red>Bad"
                unlock-at: 0
                entries:
                  - { kind: block, block: STONE, weight: 10 }
                milestones:
                  - every: 10
                    pool:
                      - kind: container
                        block: FURNACE
                        rolls: 4
                        loot:
                          - kind: item
                            weight: 1
                            item: { material: COAL, amount: 1 }
                """), badDiag));
        assertTrue(badDiag.hasErrors());
    }

    @Test
    void rejectsNonFullCubeBlocksAndMissingZeroPhase() {
        ConfigDiagnostics diagBedrock = new ConfigDiagnostics();
        assertNull(OneBlockConfigCodec.decodePhaseFile("bedrock_pool", YamlLoader.parseString("""
                title: "<red>Bedrock"
                unlock-at: 0
                entries:
                  - { kind: block, block: BEDROCK, weight: 10 }
                """), diagBedrock));
        assertTrue(diagBedrock.hasErrors());

        ConfigDiagnostics diagBarrier = new ConfigDiagnostics();
        assertNull(OneBlockConfigCodec.decodePhaseFile("barrier_pool", YamlLoader.parseString("""
                title: "<red>Barrier"
                unlock-at: 0
                entries:
                  - { kind: block, block: BARRIER, weight: 10 }
                """), diagBarrier));
        assertTrue(diagBarrier.hasErrors());

        java.util.function.Predicate<Material> rejectNonCube =
                m -> m != Material.CHEST && m != Material.ENDER_CHEST && m != Material.OAK_SLAB;
        ConfigDiagnostics diag1 = new ConfigDiagnostics();
        assertNull(OneBlockConfigCodec.decodePhaseFile("broken", YamlLoader.parseString("""
                title: "<red>Broken"
                unlock-at: 0
                entries:
                  - { kind: block, block: CHEST, weight: 10 }
                """), diag1, rejectNonCube));
        assertTrue(diag1.hasErrors());

        ConfigDiagnostics diag2 = new ConfigDiagnostics();
        assertNull(OneBlockConfigCodec.decodePhaseFile("broken_container", YamlLoader.parseString("""
                title: "<red>Broken"
                unlock-at: 0
                entries:
                  - { kind: block, block: STONE, weight: 10 }
                milestones:
                  - every: 10
                    pool:
                      - kind: container
                        block: ENDER_CHEST
                        rolls: 1
                        loot:
                          - kind: item
                            weight: 1
                            item: { material: APPLE, amount: 1 }
                """), diag2, rejectNonCube));
        assertTrue(diag2.hasErrors());

        PhaseConfig late = decodeSinglePhase("late", """
                title: "<gray>Late"
                unlock-at: 50
                entries:
                  - { kind: block, block: STONE, weight: 10 }
                """);
        ConfigDiagnostics diag3 = new ConfigDiagnostics();
        assertNull(OneBlockPhasePack.compilePhaseCatalog(Map.of("late", late), "phases/", diag3));
        assertTrue(diag3.hasErrors());
    }

    @Test
    void customBlockPoolEntriesAndEpochCacheSupportCraftEngineReloads() {
        PhaseConfig phase = decodeSinglePhase("custom_ores", """
                title: "<aqua>Custom Ores"
                unlock-at: 0
                entries:
                  - { kind: block, block: STONE, weight: 50 }
                  - { kind: block, block: "ce:default:ruby_ore", weight: 30 }
                  - kind: block
                    block: "craftengine:default:magic_log"
                    weight: 20
                    properties:
                      axis: "y"
                """);
        assertEquals(3, phase.entryCount());
        BlockEntry e0 = ((BlockStageEntry) phase.entryAt(0)).block();
        BlockEntry e1 = ((BlockStageEntry) phase.entryAt(1)).block();
        BlockEntry e2 = ((BlockStageEntry) phase.entryAt(2)).block();
        assertFalse(e0.isCustom());
        assertTrue(e1.isCustom());
        assertEquals("ce:default:ruby_ore", e1.customBlockId());
        assertEquals("y", e2.customProperties().get("axis"));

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
            var resolved1 = cache.resolveCustom(e1);
            var resolved2 = cache.resolveCustom(e1);
            assertNotNull(resolved1);
            assertEquals(resolved1, resolved2);
            assertEquals(1, resolveCalls.get(), "Custom block lookup must be cached within same epoch");

            assertNull(cache.resolveCustom(BlockEntry.custom("ce:default:chair", Map.of())));
            assertNull(cache.resolveCustom(BlockEntry.custom("ce:default:unbreakable", Map.of())));

            registry.bumpEpoch();
            assertNotNull(cache.resolveCustom(e1));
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
                entries:
                  - { kind: block, block: GRASS_BLOCK, weight: 40 }
                  - { kind: block, block: DIRT, weight: 30 }
                  - { kind: block, block: OAK_LOG, weight: 20 }
                  - { kind: block, block: CLAY, weight: 10 }
                milestones:
                  - every: 10
                    pool:
                      - kind: container
                        block: BARREL
                        rolls: 2
                        loot:
                          - kind: item
                            weight: 1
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

    @Test
    void milestoneChildrenAreFilteredBeforeReplacementAndOverlaySelection() {
        var phase = decodeSinglePhase("conditional", """
                title: Conditional
                unlock-at: 0
                entries: [{kind: block, block: STONE, weight: 1}]
                milestones:
                  - every: 2
                    pool:
                      - kind: container
                        block: BARREL
                        when: "math({stage} > 50)"
                        rolls: 1
                        loot: [{kind: item, weight: 1, item: {material: BREAD, amount: 1}}]
                  - every: 2
                    pool:
                      - kind: mob
                        when: "math({stage} > 50)"
                        mob-pool: [{entity: COW, weight: 1}]
                """);
        var id = UUID.randomUUID();
        assertTrue(phase.hasConditions());
        var base = OneBlockProgress.selectPrimaryEntry(id, id, 2, phase, condition -> condition == null);
        assertInstanceOf(BlockStageEntry.class, base);
        assertNull(OneBlockProgress.selectOverlayEntry(id, id, 2, phase, base, condition -> condition == null));
        assertInstanceOf(ContainerStageEntry.class, OneBlockProgress.selectPrimaryEntry(id, id, 2, phase, ignored -> true));
        assertInstanceOf(MobStageEntry.class, OneBlockProgress.selectOverlayEntry(id, id, 2, phase, base, ignored -> true));
    }
}
