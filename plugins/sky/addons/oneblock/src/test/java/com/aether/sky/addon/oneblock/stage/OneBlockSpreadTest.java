package com.aether.sky.addon.oneblock.stage;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlLoader;
import com.aether.core.spatial.PackedPos;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.BlockEntry;
import com.aether.sky.addon.oneblock.stage.OneBlockSpreadConfig.SpreadConfig;
import com.aether.sky.addon.oneblock.stage.OneBlockSpreadConfig.SpreadRule;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.kyori.adventure.sound.Sound;
import org.bukkit.Color;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@code spread.yml} decoding, validation constraints, same-chunk boundary safety,
 * bedrock anchor protection, air-above filtering, and surface decoration placement.
 */
final class OneBlockSpreadTest {

    @Test
    void shippedSpreadConfigDecodesAllSevenSpreadingBlockRules() throws Exception {
        String raw;
        try (InputStream in = Objects.requireNonNull(
                OneBlockSpreadTest.class.getResourceAsStream("/packs/default/spread.yml"), "spread.yml")) {
            raw = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        ConfigDiagnostics diag = new ConfigDiagnostics();
        SpreadConfig cfg = OneBlockSpreadConfig.CODEC.decode(YamlLoader.parseString(raw), diag);
        assertFalse(diag.hasErrors(), () -> "Unexpected spread.yml errors: " + diag.formatReport());
        assertNotNull(cfg);
        assertTrue(cfg.enabled());
        assertTrue(cfg.allowBonemeal());
        assertEquals(7, cfg.ruleCount());

        SpreadRule grass = Objects.requireNonNull(cfg.ruleFor(Material.GRASS_BLOCK));
        assertEquals(Material.GRASS_BLOCK, grass.result().vanillaMaterial());
        assertTrue(grass.requireAirAbove());
        assertTrue(grass.targets().contains(Material.DIRT));
        assertEquals(Particle.HAPPY_VILLAGER, grass.particleSpec().particle());
        assertNotNull(grass.sound());

        SpreadRule mycelium = Objects.requireNonNull(cfg.ruleFor(Material.MYCELIUM));
        assertEquals(Material.MYCELIUM, mycelium.result().vanillaMaterial());
        assertTrue(mycelium.targets().contains(Material.GRASS_BLOCK));

        SpreadRule sculk = Objects.requireNonNull(cfg.ruleFor(Material.SCULK_CATALYST));
        assertEquals(Material.SCULK, sculk.result().vanillaMaterial());
        assertFalse(sculk.requireAirAbove());
        assertNull(cfg.ruleFor(Material.STONE));
    }

    @Test
    void spreadCodecRejectsOutOfChunkRadiusAndDataBearingParticles() {
        String badRadius = """
                rules:
                  GRASS_BLOCK:
                    radius: 5
                    targets: [DIRT]
                    result: GRASS_BLOCK
                """;
        ConfigDiagnostics diag1 = new ConfigDiagnostics();
        assertNull(OneBlockSpreadConfig.CODEC.decode(YamlLoader.parseString(badRadius), diag1));
        assertTrue(diag1.hasErrors());

        String badParticle = """
                rules:
                  GRASS_BLOCK:
                    radius: 2
                    targets: [DIRT]
                    result: GRASS_BLOCK
                    particle: { type: dust }
                """;
        ConfigDiagnostics diag2 = new ConfigDiagnostics();
        assertNull(OneBlockSpreadConfig.CODEC.decode(YamlLoader.parseString(badParticle), diag2));
        assertTrue(diag2.hasErrors(), "dust particle without data must be rejected");

        String dustWithData = """
                rules:
                  GRASS_BLOCK:
                    radius: 2
                    targets: [DIRT]
                    result: GRASS_BLOCK
                    particle:
                      type: dust
                      data: { color: "#ffaa00", size: 1.5 }
                    sound:
                      type: "minecraft:item.bone_meal.use"
                      volume: { min: 0.6, max: 0.9 }
                      pitch: { min: 0.9, max: 1.2 }
                """;
        ConfigDiagnostics diagDust = new ConfigDiagnostics();
        SpreadConfig dustCfg = Objects.requireNonNull(OneBlockSpreadConfig.CODEC.decode(YamlLoader.parseString(dustWithData), diagDust));
        assertFalse(diagDust.hasErrors(), () -> diagDust.formatReport());
        SpreadRule dustRule = Objects.requireNonNull(dustCfg.ruleFor(Material.GRASS_BLOCK));
        var dustOpts = (Particle.DustOptions) Objects.requireNonNull(dustRule.particle().spec().data());
        assertEquals(Color.fromRGB(0xFFAA00), dustOpts.getColor());
        assertEquals(1.5F, dustOpts.getSize(), 1e-6F);
        assertNull(Objects.requireNonNull(dustRule.sound()).cached());
        Sound sampledSound = dustRule.sound().resolve(42L);
        assertTrue(sampledSound.volume() >= 0.6F && sampledSound.volume() <= 0.9F);
        assertTrue(sampledSound.pitch() >= 0.9F && sampledSound.pitch() <= 1.2F);

        ConfigDiagnostics mergeDiag = new ConfigDiagnostics();
        OneBlockSpreadConfig.merge(java.util.List.of(dustCfg, dustCfg), mergeDiag);
        assertTrue(mergeDiag.hasErrors(), "Merging duplicate spread rules across packs must fail");

        String legacyScalarAndFx = """
                rules:
                  GRASS_BLOCK:
                    radius: 2
                    targets: [DIRT]
                    result: GRASS_BLOCK
                    particle: HAPPY_VILLAGER
                """;
        ConfigDiagnostics diag3 = new ConfigDiagnostics();
        assertNull(OneBlockSpreadConfig.CODEC.decode(YamlLoader.parseString(legacyScalarAndFx), diag3));
        assertTrue(diag3.hasErrors(), "spread.yml must reject scalar particle shorthand");

        String oldFxWrapper = """
                rules:
                  GRASS_BLOCK:
                    radius: 2
                    targets: [DIRT]
                    result: GRASS_BLOCK
                    fx:
                      particle: { type: happy_villager }
                """;
        ConfigDiagnostics diagFx = new ConfigDiagnostics();
        assertNull(OneBlockSpreadConfig.CODEC.decode(YamlLoader.parseString(oldFxWrapper), diagFx));
        assertTrue(diagFx.hasErrors(), "spread.yml must reject removed fx wrapper");

        String unknownRoot = """
                enabled: true
                bogus: 1
                """;
        ConfigDiagnostics diag4 = new ConfigDiagnostics();
        assertNull(OneBlockSpreadConfig.CODEC.decode(YamlLoader.parseString(unknownRoot), diag4));
        assertTrue(diag4.hasErrors(), "spread.yml must reject unknown root keys");
    }

    @Test
    void spreaderProtectsAnchorEnforcesSameChunkAndAppliesAirFilterAndDecor() {
        String yaml = """
                rules:
                  GRASS_BLOCK:
                    chance: 1.0
                    radius: 2
                    vertical-radius: 1
                    max-blocks: 2
                    require-air-above: true
                    targets: [DIRT]
                    result: GRASS_BLOCK
                    decor-chance: 1.0
                    decor-blocks: [SHORT_GRASS]
                    particle:
                      type: happy_villager
                      count: 10
                      offset: { x: 0.5, y: 0.6, z: 0.5 }
                      speed: 0.08
                    sound:
                      type: "minecraft:item.bone_meal.use"
                      source: player
                      volume: 0.75
                      pitch: 1.2
                """;
        ConfigDiagnostics diag = new ConfigDiagnostics();
        SpreadConfig cfg = Objects.requireNonNull(OneBlockSpreadConfig.CODEC.decode(YamlLoader.parseString(yaml), diag));
        SpreadRule rule = Objects.requireNonNull(cfg.ruleFor(Material.GRASS_BLOCK));
        assertNotNull(rule.particle());
        assertEquals(10, rule.particle().style().count());
        assertEquals(0.5F, rule.particle().style().spreadX(), 1e-6F);
        assertEquals(0.6F, rule.particle().style().spreadY(), 1e-6F);
        assertEquals(0.08F, rule.particle().style().speed(), 1e-6F);
        assertNotNull(rule.sound());
        assertEquals(Sound.Source.PLAYER, rule.sound().source());

        MapGrid grid = new MapGrid();
        // Anchor at chunk center (8, 80, 8) is bedrock and must never be overwritten.
        grid.setType(8, 80, 8, Material.BEDROCK);
        // Eligible exposed dirt blocks.
        grid.setType(9, 80, 8, Material.DIRT);
        grid.setType(7, 80, 8, Material.DIRT);
        grid.setType(8, 80, 9, Material.DIRT);
        // Covered dirt (stone above) must be skipped because requireAirAbove = true.
        grid.setType(8, 80, 7, Material.DIRT);
        grid.setType(8, 81, 7, Material.STONE);
        // Player build block (oak planks) must never be modified.
        grid.setType(9, 80, 9, Material.OAK_PLANKS);

        OneBlockSpreader spreader = new OneBlockSpreader(null, null);
        int[] outX = new int[4];
        int[] outY = new int[4];
        int[] outZ = new int[4];
        int count = spreader.spreadOnGrid(grid, -64, 320, 8, 80, 8, rule, new Random(42L), outX, outY, outZ);

        assertEquals(2, count, "maxBlocks=2 must cap converted count");
        assertEquals(Material.BEDROCK, grid.typeAt(8, 80, 8), "Bedrock anchor must stay intact");
        assertEquals(Material.DIRT, grid.typeAt(8, 80, 7), "Covered dirt must not convert when requireAirAbove=true");
        assertEquals(Material.OAK_PLANKS, grid.typeAt(9, 80, 9), "Non-target player builds must never convert");
        for (int i = 0; i < count; i++) {
            assertEquals(Material.GRASS_BLOCK, grid.typeAt(outX[i], outY[i], outZ[i]));
            assertEquals(Material.SHORT_GRASS, grid.typeAt(outX[i], outY[i] + 1, outZ[i]));
        }

        // Same-chunk safety: even if anchor sits at chunk edge (15, 80, 15), (16, 80, 15) in next chunk is untouched.
        MapGrid edgeGrid = new MapGrid();
        edgeGrid.setType(15, 80, 15, Material.BEDROCK);
        edgeGrid.setType(16, 80, 15, Material.DIRT);
        edgeGrid.setType(15, 80, 16, Material.DIRT);
        int crossCount = spreader.spreadOnGrid(edgeGrid, -64, 320, 15, 80, 15, rule, new Random(7L), outX, outY, outZ);
        assertEquals(0, crossCount, "Spreading must never cross into adjacent chunks");
        assertEquals(Material.DIRT, edgeGrid.typeAt(16, 80, 15));
    }

    @Test
    void spreadSupportsCustomBlockSourceAndCustomBlockResultPlacement() {
        String yaml = """
                rules:
                  "ce:default:magic_grass":
                    chance: 1.0
                    radius: 2
                    vertical-radius: 0
                    max-blocks: 1
                    require-air-above: true
                    targets: [DIRT]
                    result: "ce:default:magic_grass"
                    particle: { type: happy_villager }
                """;
        ConfigDiagnostics diag = new ConfigDiagnostics();
        SpreadConfig cfg = Objects.requireNonNull(OneBlockSpreadConfig.CODEC.decode(YamlLoader.parseString(yaml), diag));
        assertFalse(diag.hasErrors(), () -> diag.formatReport());
        BlockEntry source = BlockEntry.custom("ce:default:magic_grass", Map.of());
        SpreadRule rule = Objects.requireNonNull(cfg.ruleFor(source));
        assertTrue(rule.result().isCustom());
        assertEquals("ce:default:magic_grass", rule.result().customBlockId());

        MapGrid grid = new MapGrid();
        grid.setType(8, 80, 8, Material.BEDROCK);
        grid.setType(9, 80, 8, Material.DIRT);
        OneBlockSpreader spreader = new OneBlockSpreader(null, null);
        int[] outX = new int[1], outY = new int[1], outZ = new int[1];
        assertEquals(1, spreader.spreadOnGrid(grid, -64, 320, 8, 80, 8, rule, new Random(1L), outX, outY, outZ));
        assertEquals("ce:default:magic_grass", grid.placedCustomId);
    }

    private static final class MapGrid implements OneBlockSpreader.BlockGrid {
        private final Long2ObjectOpenHashMap<Material> blocks = new Long2ObjectOpenHashMap<>();
        String placedCustomId;

        @Override
        public Material typeAt(int x, int y, int z) {
            Material m = blocks.get(PackedPos.packBlock(x, y, z));
            return m != null ? m : Material.AIR;
        }

        @Override
        public void setType(int x, int y, int z, Material material) {
            blocks.put(PackedPos.packBlock(x, y, z), material);
        }

        @Override
        public void setEntry(int x, int y, int z, BlockEntry entry) {
            if (entry.isCustom()) placedCustomId = entry.customBlockId();
            else setType(x, y, z, entry.vanillaMaterial());
        }
    }
}
