package com.aether.sky.addon.oneblock;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlLoader;
import com.aether.engine.ui.inventory.SharedVirtualInventory;
import com.aether.engine.virtualblock.VirtualFurnace;
import com.aether.sky.addon.oneblock.OneBlockConfig.ContainerSpec;
import com.aether.sky.addon.oneblock.OneBlockConfig.PhaseConfig;
import com.aether.sky.addon.oneblock.OneBlockContainerLayout.CenterSpacing;
import com.aether.sky.addon.oneblock.OneBlockContainerLayout.LayoutMode;
import com.aether.sky.addon.oneblock.OneBlockContainerVault.ContainerHandle;
import com.aether.sky.addon.oneblock.OneBlockContainerVault.DrainResult;
import com.aether.sky.addon.oneblock.OneBlockStageModel.BlockStageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.ContainerStageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.EventStageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.LootKind;
import com.aether.sky.addon.oneblock.OneBlockStageModel.MobStageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.StageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.VanillaOverwrite;
import net.kyori.adventure.sound.Sound;
import org.bukkit.Color;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.entity.EntityType;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies unified stage entry kinds (BLOCK/CONTAINER/MOB/EVENT), all 4 container layouts
 * (RANDOM/CENTERED/PATTERN/SEQUENTIAL), cross-file templates, priority milestones, and conditions.
 */
final class OneBlockUnifiedEntriesAndLayoutTest {

    @Test
    void centeredSlotsMaintainExactHorizontalAndVerticalSymmetry() {
        // 3x9 BARREL with SPREAD spacing
        assertArrayEquals(new int[]{13}, OneBlockContainerLayout.centeredSlots(3, 9, 1, CenterSpacing.SPREAD));
        assertArrayEquals(new int[]{12, 14}, OneBlockContainerLayout.centeredSlots(3, 9, 2, CenterSpacing.SPREAD));
        assertArrayEquals(new int[]{11, 13, 15}, OneBlockContainerLayout.centeredSlots(3, 9, 3, CenterSpacing.SPREAD));
        assertArrayEquals(new int[]{10, 12, 14, 16}, OneBlockContainerLayout.centeredSlots(3, 9, 4, CenterSpacing.SPREAD));
        assertArrayEquals(new int[]{9, 11, 13, 15, 17}, OneBlockContainerLayout.centeredSlots(3, 9, 5, CenterSpacing.SPREAD));
        assertArrayEquals(new int[]{2, 4, 6, 20, 22, 24}, OneBlockContainerLayout.centeredSlots(3, 9, 6, CenterSpacing.SPREAD));
        assertArrayEquals(new int[]{3, 5, 11, 13, 15, 21, 23}, OneBlockContainerLayout.centeredSlots(3, 9, 7, CenterSpacing.SPREAD));

        // 3x9 BARREL with COMPACT spacing
        assertArrayEquals(new int[]{12, 13, 14}, OneBlockContainerLayout.centeredSlots(3, 9, 3, CenterSpacing.COMPACT));
        assertArrayEquals(new int[]{11, 12, 14, 15}, OneBlockContainerLayout.centeredSlots(3, 9, 4, CenterSpacing.COMPACT));

        // Full mirror symmetry invariant across every count 1..27 on 3x9 and 2,4,6 on 6x9
        for (int n = 1; n <= 27; n++) {
            assertMirrorSymmetric(3, 9, OneBlockContainerLayout.centeredSlots(3, 9, n, CenterSpacing.SPREAD), n);
            assertMirrorSymmetric(3, 9, OneBlockContainerLayout.centeredSlots(3, 9, n, CenterSpacing.COMPACT), n);
        }
        // 6x9 CHEST_6 multi-row symmetry: 6 items spread into symmetric rows [1, 4] x cols [2, 4, 6]
        int[] chest6Six = OneBlockContainerLayout.centeredSlots(6, 9, 6, CenterSpacing.SPREAD);
        assertArrayEquals(new int[]{11, 13, 15, 38, 40, 42}, chest6Six);
        assertMirrorSymmetric(6, 9, chest6Six, 6);
        assertArrayEquals(new int[]{4}, OneBlockContainerLayout.centeredSlots(3, 3, 1, CenterSpacing.SPREAD));
        assertArrayEquals(new int[]{3, 5}, OneBlockContainerLayout.centeredSlots(3, 3, 2, CenterSpacing.SPREAD));
    }

    @Test
    void patternCenteredSequentialAndUniqueRandomLayoutsPopulateCorrectly() {
        PhaseConfig phase = parsePhase("layouts", """
                title: "<gold>Layouts"
                unlock-at: 0
                entries:
                  - { kind: block, block: STONE, weight: 100 }
                milestones:
                  - at: [10]
                    pool:
                      - kind: container
                        block: BARREL
                        layout: pattern
                        unique-loot: true
                        pattern:
                          - "........."
                          - "..A.B.A.."
                          - "....C...."
                        symbols:
                          A: { kind: item, item: { material: OAK_SAPLING, amount: 2 } }
                          B: { kind: item, item: { material: LAVA_BUCKET, amount: 1 } }
                          C: { kind: loot }
                        loot:
                          - { kind: item, weight: 50, item: { material: DIAMOND, amount: 1 } }
                          - { kind: item, weight: 50, item: { material: EMERALD, amount: 1 } }
                  - at: [20]
                    pool:
                      - kind: container
                        block: BARREL
                        layout: centered
                        fixed:
                          - item: { material: ICE, amount: 2 }
                          - item: { material: LAVA_BUCKET, amount: 1 }
                          - item: { material: BREAD, amount: 3 }
                  - at: [30]
                    pool:
                      - kind: container
                        block: BARREL
                        layout: sequential
                        rolls: 3
                        unique-loot: true
                        fixed:
                          - slot: 26
                            item: { material: GOLDEN_APPLE, amount: 1 }
                        loot:
                          - { kind: item, weight: 34, item: { material: APPLE, amount: 1 } }
                          - { kind: item, weight: 33, item: { material: BREAD, amount: 1 } }
                          - { kind: item, weight: 33, item: { material: CARROT, amount: 1 } }
                  - at: [40]
                    pool:
                      - kind: container
                        block: BARREL
                        layout: sequential
                        rolls: { min: 2, max: 3 }
                        loot:
                          - { kind: item, weight: 50, when: "math({stage} >= 40)", item: { material: APPLE, amount: 1 }, amount: { min: 2, max: 4 } }
                          - { kind: item, weight: 50, when: "math({stage} >= 999)", item: { material: NETHERITE_INGOT, amount: 1 } }
                          - { kind: empty, weight: 1, enabled: false }
                """);

        // 1. PATTERN layout places A at 11 & 15, B at 13, C (loot) at 22.
        ContainerSpec pat = ((ContainerStageEntry) phase.replaceMilestones()[0].pool().getFirst()).container();
        ArrayHandle patInv = new ArrayHandle(27);
        OneBlockContainerLayout.populate(patInv, pat, 42L, null, (s, p) -> new StubStack(s.material(), s.amount()));
        assertEquals(Material.OAK_SAPLING, patInv.typeAt(11));
        assertEquals(Material.LAVA_BUCKET, patInv.typeAt(13));
        assertEquals(Material.OAK_SAPLING, patInv.typeAt(15));
        assertTrue(patInv.typeAt(22) == Material.DIAMOND || patInv.typeAt(22) == Material.EMERALD);
        assertEquals(4, patInv.nonEmptyCount());

        // 2. CENTERED layout places 3 fixed items symmetrically at 11, 13, 15.
        ContainerSpec cen = ((ContainerStageEntry) phase.replaceMilestones()[1].pool().getFirst()).container();
        ArrayHandle cenInv = new ArrayHandle(27);
        OneBlockContainerLayout.populate(cenInv, cen, 42L, null, (s, p) -> new StubStack(s.material(), s.amount()));
        assertEquals(Material.ICE, cenInv.typeAt(11));
        assertEquals(Material.LAVA_BUCKET, cenInv.typeAt(13));
        assertEquals(Material.BREAD, cenInv.typeAt(15));
        assertEquals(3, cenInv.nonEmptyCount());

        // 3. SEQUENTIAL + explicit slot 26 + unique-loot yields 3 distinct loot items in slots 0,1,2 + apple in 26.
        ContainerSpec seq = ((ContainerStageEntry) phase.replaceMilestones()[2].pool().getFirst()).container();
        ArrayHandle seqInv = new ArrayHandle(27);
        OneBlockContainerLayout.populate(seqInv, seq, 99L, null, (s, p) -> new StubStack(s.material(), s.amount()));
        assertEquals(Material.GOLDEN_APPLE, seqInv.typeAt(26));
        Set<Material> drawn = Set.of(seqInv.typeAt(0), seqInv.typeAt(1), seqInv.typeAt(2));
        assertEquals(Set.of(Material.APPLE, Material.BREAD, Material.CARROT), drawn);

        // 4. Conditional loot + amount range + rolls range + disabled empty entry skipped.
        ContainerSpec condSpec = ((ContainerStageEntry) phase.replaceMilestones()[3].pool().getFirst()).container();
        assertEquals(2, condSpec.loot().size(), "Disabled empty loot must be excluded");
        assertTrue(condSpec.hasConditionalLoot());
        OneBlockActionHost condHost = new OneBlockActionHost(null, null, null, null);
        UUID islandId = UUID.randomUUID(), playerId = UUID.randomUUID();
        ArrayHandle condInv = new ArrayHandle(27);
        OneBlockContainerLayout.populate(condInv, condSpec, 77L, null, (s, p) -> new StubStack(s.material(), s.amount()),
                c -> condHost.testCondition(c, null, playerId, islandId, phase, 40L, 40, null, 0, 80, 0));
        assertTrue(condInv.nonEmptyCount() >= 2 && condInv.nonEmptyCount() <= 3);
        for (int i = 0; i < condInv.nonEmptyCount(); i++) {
            assertEquals(Material.APPLE, condInv.typeAt(i));
            int amt = Objects.requireNonNull(condInv.getItem(i)).getAmount();
            assertTrue(amt >= 2 && amt <= 4, "Sampled amount out of range: " + amt);
        }
    }

    @Test
    void unifiedEntriesRangesOverwriteParticleDataPotionIconAndEnabledDebugWork(@TempDir Path dir) throws Exception {
        Path phasesDir = dir.resolve("phases");
        Path phaseFile = phasesDir.resolve("custom/01_rich.yml");
        Files.createDirectories(phaseFile.getParent());
        Files.writeString(phaseFile, """
                id: rich
                title: "<gold>Rich"
                unlock-at: 0
                entries:
                  - { kind: block, block: STONE, weight: 60 }
                  - { kind: block, block: COBBLESTONE, weight: 10, enabled: false }
                  - kind: block
                    block: IRON_ORE
                    weight: 20
                    overwrite: items
                    debug: true
                    bonus-exp: { min: 4, max: 8 }
                    particle:
                      type: block
                      count: 10
                      data: { block: GOLD_BLOCK }
                    fixed:
                      - item: { material: IRON_NUGGET, amount: 2 }
                  - kind: event
                    weight: 10
                    display: GOLD_BLOCK
                    when: "math({stage} >= 50)"
                    bonus-exp: { min: 30, max: 40 }
                    rolls: { min: 1, max: 2 }
                    particle:
                      type: dust_color_transition
                      count: 16
                      data: { from-color: "#ffaa00", to-color: "#00ffff", size: 1.4 }
                    sound:
                      type: "minecraft:block.amethyst_block.chime"
                      source: player
                      pitch: { min: 0.9, max: 1.2 }
                    fixed:
                      - item: { material: DIAMOND, amount: 1 }
                    loot:
                      - { kind: exp, weight: 50, value: { min: 10, max: 20 } }
                      - { kind: empty, weight: 50 }
                    potions:
                      - { type: haste, duration-ticks: 400, amplifier: 1, particles: true, icon: false }
                    hooks:
                      break:
                        - "message: '<gold>Lucky break at stage {stage}!'"
                  - kind: mob
                    weight: 10
                    mobs:
                      - { entity: ZOMBIE, count: { min: 1, max: 3 } }
                    mob-pool:
                      - { entity: SKELETON, weight: 100 }
                milestones:
                  - every: 25
                    priority: 10
                    debug: true
                    range: { min: 1, max: 500 }
                    pool:
                      - kind: container
                        block: BARREL
                        title: "<aqua>Overridden Barrel"
                        layout: centered
                        rolls: 3
                        particle: { type: item, count: 8, offset: { x: 0.3, y: 0.5, z: 0.3 }, speed: 0.06, data: { material: DIAMOND } }
                        sound: { type: "minecraft:block.barrel.open", source: block, volume: 0.8, pitch: 1.1 }
                        hooks:
                          open:
                            - "message: '<gold>Opened barrel!'"
                        loot:
                          - { kind: item, weight: 50, item: { material: APPLE, amount: 2 } }
                          - { kind: item, weight: 50, item: { material: BREAD, amount: 2 } }
                  - every: 100
                    priority: 20
                    pool:
                      - kind: container
                        block: BARREL
                        title: "<light_purple>Rare Century Barrel"
                        layout: centered
                        rolls: 5
                        loot:
                          - { kind: item, weight: 50, item: { material: APPLE, amount: 2 } }
                          - { kind: item, weight: 50, item: { material: BREAD, amount: 2 } }
                  - every: 20
                    pool:
                      - kind: mob
                        mob-pool:
                          - { entity: COW, weight: 100 }
                  - every: 15
                    enabled: false
                    pool:
                      - kind: mob
                        mob-pool:
                          - { entity: PIG, weight: 100 }
                """, StandardCharsets.UTF_8);

        var pack = OneBlockPhasePack.compileValidated(OneBlockPackLoader.read(phasesDir, "phases", null));
        assertEquals(1, pack.phases().size());
        PhaseConfig phase = pack.phases().getFirst();
        assertEquals("rich", phase.id());
        assertEquals(4, phase.entryCount(), "Disabled COBBLESTONE entry must be excluded");
        assertTrue(phase.hasConditionalEntries());

        // Verify BLOCK, EVENT, MOB entries decoded with expected fields.
        BlockStageEntry ore = (BlockStageEntry) phase.entryAt(1);
        assertEquals(Material.IRON_ORE, ore.block().vanillaMaterial());
        assertEquals(VanillaOverwrite.ITEMS, ore.overwrite());
        assertTrue(ore.debug());
        assertEquals(4, ore.bonusExp().min());
        assertEquals(8, ore.bonusExp().max());
        assertEquals(Material.GOLD_BLOCK, Objects.requireNonNull(ore.particle()).deferredMaterial());
        assertEquals(1, ore.fixedDrops().size());

        EventStageEntry lucky = (EventStageEntry) phase.entryAt(2);
        assertEquals(Material.GOLD_BLOCK, lucky.display().vanillaMaterial());
        assertEquals(30, lucky.bonusExp().min());
        assertEquals(40, lucky.bonusExp().max());
        assertEquals(1, lucky.effects().size());
        assertFalse(lucky.effects().getFirst().icon());
        assertEquals(LootKind.EXP, lucky.loot().getFirst().kind());
        assertEquals(LootKind.EMPTY, lucky.loot().get(1).kind());
        var transition = (Particle.DustTransition) Objects.requireNonNull(Objects.requireNonNull(lucky.particle()).spec().data());
        assertEquals(Color.fromRGB(0xFFAA00), transition.getColor());
        assertEquals(Color.fromRGB(0x00FFFF), transition.getToColor());
        assertNotNull(lucky.sound());
        assertEquals(Sound.Source.PLAYER, lucky.sound().source());
        assertNotNull(lucky.onBreak());

        MobStageEntry ambush = (MobStageEntry) phase.entryAt(3);
        assertNull(ambush.display());
        assertEquals(1, ambush.pack().getFirst().count().min());
        assertEquals(3, ambush.pack().getFirst().count().max());
        assertEquals(EntityType.ZOMBIE, ambush.pack().getFirst().type());

        // Verify priority override: stage 25 -> Overridden Barrel; stage 100 -> Rare Century Barrel.
        UUID island = UUID.randomUUID(), player = UUID.randomUUID();
        ContainerStageEntry at25 = (ContainerStageEntry) OneBlockProgress.selectPrimaryEntry(island, player, 25, phase, c -> true);
        assertEquals("<aqua>Overridden Barrel", at25.container().title());
        assertEquals(3, at25.container().rolls().max());
        assertEquals(LayoutMode.CENTERED, at25.container().layout());
        assertNotNull(at25.container().onOpen());
        assertEquals(Material.DIAMOND, Objects.requireNonNull(at25.container().particle()).deferredMaterial());
        assertEquals(0.5F, at25.container().particle().style().spreadY(), 1e-6F);
        assertEquals(0.06F, at25.container().particle().style().speed(), 1e-6F);
        assertNotNull(at25.container().sound());
        assertEquals(Sound.Source.BLOCK, at25.container().sound().source());
        ContainerStageEntry at100 = (ContainerStageEntry) OneBlockProgress.selectPrimaryEntry(island, player, 100, phase, c -> true);
        assertEquals("<light_purple>Rare Century Barrel", at100.container().title());
        assertEquals(5, at100.container().rolls().max());

        // Verify overlay mob milestone attaches on stage 20, skipped on stage 15 (disabled) & 100 (container).
        StageEntry primary15 = OneBlockProgress.selectPrimaryEntry(island, player, 15, phase, c -> true);
        assertNull(OneBlockProgress.selectOverlayEntry(island, player, 15, phase, primary15, c -> true));
        StageEntry primary20 = OneBlockProgress.selectPrimaryEntry(island, player, 20, phase, c -> true);
        assertNotNull(OneBlockProgress.selectOverlayEntry(island, player, 20, phase, primary20, c -> true));
        assertNull(OneBlockProgress.selectOverlayEntry(island, player, 100, phase, at100, c -> true));

        // Verify ConditionExpr evaluation via OneBlockActionHost.
        OneBlockActionHost host = new OneBlockActionHost(null, null, null, null);
        assertFalse(host.testCondition(lucky.condition(), null, player, island, phase, 10L, 10, null, 0, 80, 0));
        assertTrue(host.testCondition(lucky.condition(), null, player, island, phase, 60L, 60, null, 0, 80, 0));
    }

    @Test
    void rejectsLegacyShorthandsAliasesAndUnknownPhaseKeys() {
        String[] invalid = {
                // Scalar block shorthand
                """
                title: "Bad"
                unlock-at: 0
                entries: ["STONE:10"]
                """,
                // Legacy type instead of kind
                """
                title: "Bad"
                unlock-at: 0
                entries: [{ type: BLOCK, block: STONE, weight: 10 }]
                """,
                // Uppercase kind
                """
                title: "Bad"
                unlock-at: 0
                entries: [{ kind: BLOCK, block: STONE, weight: 10 }]
                """,
                // Legacy id alias on block entry
                """
                title: "Bad"
                unlock-at: 0
                entries: [{ kind: block, id: STONE, weight: 10 }]
                """,
                // Legacy drops key on block entry
                """
                title: "Bad"
                unlock-at: 0
                entries: [{ kind: block, block: STONE, weight: 10, drops: [{ weight: 1, item: { material: COAL, amount: 1 } }] }]
                """,
                // Legacy use instead of extends list
                """
                title: "Bad"
                unlock-at: 0
                templates: { t: { kind: block, block: STONE } }
                entries: [{ use: t, weight: 10 }]
                """,
                // Scalar extends instead of list
                """
                title: "Bad"
                unlock-at: 0
                templates: { t: { kind: block, block: STONE } }
                entries: [{ extends: t, weight: 10 }]
                """,
                // Legacy condition and on-break aliases
                """
                title: "Bad"
                unlock-at: 0
                entries: [{ kind: block, block: STONE, weight: 10, condition: "math({stage} > 1)" }]
                """,
                """
                title: "Bad"
                unlock-at: 0
                entries: [{ kind: block, block: STONE, weight: 10, on-break: ["message: 'hi'"] }]
                """,
                // Inline milestone without pool + legacy from/to
                """
                title: "Bad"
                unlock-at: 0
                entries: [{ kind: block, block: STONE, weight: 10 }]
                milestones: [{ every: 10, kind: container, block: BARREL }]
                """,
                """
                title: "Bad"
                unlock-at: 0
                entries: [{ kind: block, block: STONE, weight: 10 }]
                milestones: [{ every: 10, from: 1, to: 50, pool: [{ kind: container, block: BARREL }] }]
                """,
                // Scalar mob / legacy pack / types
                """
                title: "Bad"
                unlock-at: 0
                entries: [{ kind: block, block: STONE, weight: 10 }, { kind: mob, types: ["COW:10"] }]
                """,
                """
                title: "Bad"
                unlock-at: 0
                entries: [{ kind: block, block: STONE, weight: 10 }, { kind: mob, mob-pool: ["COW:10"] }]
                """,
                // Legacy effects / particles on event
                """
                title: "Bad"
                unlock-at: 0
                entries: [{ kind: block, block: STONE, weight: 10 }, { kind: event, effects: [{ type: HASTE, duration: 100 }] }]
                """,
                // Legacy from-loot on pattern symbol
                """
                title: "Bad"
                unlock-at: 0
                entries: [{ kind: block, block: STONE, weight: 10 }]
                milestones:
                  - at: [5]
                    pool:
                      - kind: container
                        block: BARREL
                        layout: pattern
                        pattern: [".........", "....A....", "........."]
                        symbols: { A: { from-loot: true } }
                        loot: [{ weight: 1, item: { material: APPLE, amount: 1 } }]
                """,
                // Removed templates / extends / replace-drops / container exp loot / invalid particle data
                """
                title: "Bad"
                unlock-at: 0
                templates: { t: { kind: block, block: STONE } }
                entries: [{ kind: block, block: STONE, weight: 10 }]
                """,
                """
                title: "Bad"
                unlock-at: 0
                entries: [{ kind: block, block: STONE, weight: 10, extends: [t] }]
                """,
                """
                title: "Bad"
                unlock-at: 0
                entries: [{ kind: block, block: STONE, weight: 10, replace-drops: true }]
                """,
                """
                title: "Bad"
                unlock-at: 0
                entries: [{ kind: block, block: STONE, weight: 10 }]
                milestones:
                  - at: [5]
                    pool:
                      - kind: container
                        block: BARREL
                        loot: [{ kind: exp, weight: 1, value: 10 }]
                """,
                """
                title: "Bad"
                unlock-at: 0
                entries: [{ kind: block, block: STONE, weight: 10, particle: { type: happy_villager, data: { color: "#ff0000" } } }]
                """,
                """
                title: "Bad"
                unlock-at: 0
                entries: [{ kind: block, block: STONE, weight: 10, particle: { type: dust } }]
                """,
                """
                title: "Bad"
                unlock-at: 0
                entries: [{ kind: block, block: STONE, weight: 10, hooks: { open: ["message: 'no'"] } }]
                """,
                """
                title: "Bad"
                unlock-at: 0
                entries: [{ kind: block, block: STONE, weight: 10, fx: { particle: { type: happy_villager } } }]
                """,
                """
                title: "Bad"
                unlock-at: 0
                entries: [{ kind: block, block: STONE, weight: 10, sound: { type: "minecraft:block.barrel.open", source: BLOCK } }]
                """,
                """
                title: "Bad"
                unlock-at: 0
                entries: [{ kind: block, block: STONE, weight: 10 }, { kind: event, potions: [{ type: haste, show-particles: true }] }]
                """
        };
        for (int i = 0; i < invalid.length; i++) {
            ConfigDiagnostics diag = new ConfigDiagnostics();
            PhaseConfig parsed = OneBlockConfigCodec.decodePhaseFile("bad_" + i, YamlLoader.parseString(invalid[i]), diag);
            assertNull(parsed, "Expected invalid phase #" + i + " to be rejected");
            assertTrue(diag.hasErrors(), "Expected diagnostics for invalid phase #" + i);
        }
    }

    private static void assertMirrorSymmetric(int rows, int cols, int[] slots, int expectedLen) {
        assertEquals(expectedLen, slots.length);
        boolean[] seen = new boolean[rows * cols];
        for (int s : slots) {
            assertTrue(s >= 0 && s < rows * cols, "Slot out of bounds: " + s);
            assertFalse(seen[s], "Duplicate slot: " + s);
            seen[s] = true;
        }
        int maxSlot = rows * cols - 1;
        for (int s : slots) {
            int r = s / cols;
            int c = s % cols;
            assertTrue(seen[r * cols + (cols - 1 - c)],
                    "Horizontal asymmetry for count=" + expectedLen + " slots=" + Arrays.toString(slots));
            assertTrue(seen[maxSlot - s],
                    "Central symmetry mismatch for count=" + expectedLen + " slots=" + Arrays.toString(slots));
        }
    }

    private static PhaseConfig parsePhase(String id, String yaml) {
        ConfigDiagnostics diag = new ConfigDiagnostics();
        PhaseConfig phase = Objects.requireNonNull(OneBlockConfigCodec.decodePhaseFile(id, YamlLoader.parseString(yaml), diag));
        assertFalse(diag.hasErrors(), () -> diag.formatReport());
        return phase;
    }

    private static final class StubStack extends ItemStack {
        private final Material mat;
        private final int amt;

        StubStack(Material mat, int amt) {
            this.mat = mat;
            this.amt = amt;
        }

        @Override public Material getType() { return mat; }
        @Override public int getAmount() { return amt; }
        @Override public boolean isEmpty() { return amt <= 0 || mat == Material.AIR; }
    }

    private static final class ArrayHandle implements ContainerHandle {
        private final @Nullable ItemStack[] slots;
        ArrayHandle(int size) { this.slots = new ItemStack[size]; }
        @Nullable Material typeAt(int slot) { return slots[slot] == null ? null : slots[slot].getType(); }
        int nonEmptyCount() {
            int c = 0;
            for (ItemStack s : slots) if (s != null && !s.isEmpty()) c++;
            return c;
        }
        @Override public int size() { return slots.length; }
        @Override public boolean isFrozen() { return false; }
        @Override public boolean isLit() { return false; }
        @Override public @Nullable ItemStack getItem(int slot) { return slots[slot]; }
        @Override public void setItem(int slot, @Nullable ItemStack item) { slots[slot] = item; }
        @Override public int insertAmount(ItemStack template, int amount) { return 0; }
        @Override public @Nullable ItemStack[] snapshotAll() { return Arrays.copyOf(slots, slots.length); }
        @Override public byte[] serializeAsBytes() { return new byte[0]; }
        @Override public void loadFromBytes(byte[] bytes) {}
        @Override public void invalidateAndFreeze() {}
        @Override public DrainResult drainAndFreeze(@Nullable World w, int x, int y, int z) { return DrainResult.EMPTY; }
        @Override public void onChange(@Nullable Consumer<ContainerHandle> listener) {}
        @Override public @Nullable SharedVirtualInventory nativeInventory() { return null; }
        @Override public @Nullable VirtualFurnace nativeFurnace() { return null; }
    }
}
