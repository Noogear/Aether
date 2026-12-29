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
import com.aether.sky.addon.oneblock.OneBlockStageModel.MobStageEntry;
import com.aether.sky.addon.oneblock.OneBlockStageModel.StageEntry;
import org.bukkit.Material;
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
                  - "STONE:100"
                milestones:
                  - at: [10]
                    type: CONTAINER
                    block: BARREL
                    layout: PATTERN
                    unique-loot: true
                    pattern:
                      - "........."
                      - "..A.B.A.."
                      - "....C...."
                    symbols:
                      A: { item: { material: OAK_SAPLING, amount: 2 } }
                      B: { item: { material: LAVA_BUCKET, amount: 1 } }
                      C: { from-loot: true }
                    loot:
                      - { weight: 50, item: { material: DIAMOND, amount: 1 } }
                      - { weight: 50, item: { material: EMERALD, amount: 1 } }
                  - at: [20]
                    type: CONTAINER
                    block: BARREL
                    layout: CENTERED
                    fixed:
                      - item: { material: ICE, amount: 2 }
                      - item: { material: LAVA_BUCKET, amount: 1 }
                      - item: { material: BREAD, amount: 3 }
                  - at: [30]
                    type: CONTAINER
                    block: BARREL
                    layout: SEQUENTIAL
                    rolls: 3
                    unique-loot: true
                    fixed:
                      - slot: 26
                        item: { material: GOLDEN_APPLE, amount: 1 }
                    loot:
                      - { weight: 34, item: { material: APPLE, amount: 1 } }
                      - { weight: 33, item: { material: BREAD, amount: 1 } }
                      - { weight: 33, item: { material: CARROT, amount: 1 } }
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
    }

    @Test
    void unifiedEntriesCrossFileTemplatesPriorityMilestonesAndConditionsWork(@TempDir Path dir) throws Exception {
        Path phasesDir = dir.resolve("phases");
        Path tplFile = phasesDir.resolve("templates/shared_rewards.yml");
        Files.createDirectories(tplFile.getParent());
        Files.writeString(tplFile, """
                templates:
                  common_barrel:
                    type: CONTAINER
                    block: BARREL
                    title: "<gold>Common Barrel"
                    layout: CENTERED
                    rolls: 2
                    loot:
                      - { weight: 50, item: { material: APPLE, amount: 2 } }
                      - { weight: 50, item: { material: BREAD, amount: 2 } }
                  lucky_event:
                    type: EVENT
                    display: GOLD_BLOCK
                    bonus-exp: 35
                    particle: HAPPY_VILLAGER
                    sound: "minecraft:block.amethyst_block.chime"
                    drops:
                      - { material: DIAMOND, amount: 1 }
                    effects:
                      - { type: HASTE, duration: 400, amplifier: 1 }
                    on-break:
                      - "message: '<gold>Lucky break at stage {stage}!'"
                """, StandardCharsets.UTF_8);

        Path phaseFile = phasesDir.resolve("custom/01_rich.yml");
        Files.createDirectories(phaseFile.getParent());
        Files.writeString(phaseFile, """
                id: rich
                title: "<gold>Rich"
                unlock-at: 0
                entries:
                  - "STONE:60"
                  - type: BLOCK
                    block: IRON_ORE
                    weight: 20
                    bonus-exp: 5
                    drops:
                      - { weight: 1, item: { material: IRON_NUGGET, amount: 2 } }
                  - use: "lucky_event"
                    weight: 10
                    when: "math({stage} >= 50)"
                  - type: MOB
                    weight: 10
                    pack:
                      - { type: ZOMBIE, count: 2 }
                    types:
                      - "SKELETON:100"
                milestones:
                  - every: 25
                    priority: 10
                    use: "common_barrel"
                    title: "<aqua>Overridden Barrel"
                    rolls: 3
                  - every: 100
                    priority: 20
                    use: "common_barrel"
                    title: "<light_purple>Rare Century Barrel"
                    rolls: 5
                  - every: 20
                    type: MOB
                    types: ["COW:100"]
                """, StandardCharsets.UTF_8);

        OneBlockPhasePack pack = OneBlockPhasePack.open(phasesDir, res -> null, null, null);
        assertEquals(1, pack.get().phases().size(), "Template-only file must not produce a phase");
        PhaseConfig phase = pack.get().phases().getFirst();
        assertEquals("rich", phase.id());
        assertEquals(4, phase.entryCount());
        assertTrue(phase.hasConditionalEntries());

        // Verify BLOCK, EVENT, MOB entries decoded with expected fields.
        BlockStageEntry ore = (BlockStageEntry) phase.entryAt(1);
        assertEquals(Material.IRON_ORE, ore.block().vanillaMaterial());
        assertEquals(1, ore.extraDrops().size());
        EventStageEntry lucky = (EventStageEntry) phase.entryAt(2);
        assertEquals(Material.GOLD_BLOCK, lucky.display().vanillaMaterial());
        assertEquals(35, lucky.bonusExp());
        assertEquals(1, lucky.effects().size());
        assertNotNull(lucky.onBreak());
        MobStageEntry ambush = (MobStageEntry) phase.entryAt(3);
        assertNull(ambush.display());
        assertEquals(2, ambush.pack().getFirst().count());
        assertEquals(EntityType.ZOMBIE, ambush.pack().getFirst().type());

        // Verify priority override: stage 25 -> Overridden Barrel; stage 100 -> Rare Century Barrel.
        UUID island = UUID.randomUUID(), player = UUID.randomUUID();
        ContainerStageEntry at25 = (ContainerStageEntry) OneBlockProgress.selectPrimaryEntry(island, player, 25, phase, c -> true);
        assertEquals("<aqua>Overridden Barrel", at25.container().title());
        assertEquals(3, at25.container().rolls());
        assertEquals(LayoutMode.CENTERED, at25.container().layout());
        ContainerStageEntry at100 = (ContainerStageEntry) OneBlockProgress.selectPrimaryEntry(island, player, 100, phase, c -> true);
        assertEquals("<light_purple>Rare Century Barrel", at100.container().title());
        assertEquals(5, at100.container().rolls());

        // Verify overlay mob milestone attaches on non-container stage 20, skipped on container stage 100.
        StageEntry primary20 = OneBlockProgress.selectPrimaryEntry(island, player, 20, phase, c -> true);
        assertNotNull(OneBlockProgress.selectOverlayEntry(island, player, 20, phase, primary20, c -> true));
        assertNull(OneBlockProgress.selectOverlayEntry(island, player, 100, phase, at100, c -> true));

        // Verify ConditionExpr evaluation via OneBlockActionHost.
        OneBlockActionHost host = new OneBlockActionHost(null, null, null, null);
        assertFalse(host.testCondition(lucky.condition(), null, player, island, phase, 10L, 10, null, 0, 80, 0));
        assertTrue(host.testCondition(lucky.condition(), null, player, island, phase, 60L, 60, null, 0, 80, 0));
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
