package com.aether.sky.addon.oneblock.storage;

import com.aether.sky.addon.oneblock.OneBlockExamples;
import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.stage.OneBlockConfigCodec;
import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlLoader;
import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.ui.inventory.SharedVirtualInventory;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.virtualblock.VirtualFurnace;
import com.aether.engine.virtualblock.VirtualFurnaceKind;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.BlockEntry;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.ContainerSpec;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.PhaseConfig;
import com.aether.sky.addon.oneblock.storage.OneBlockContainerVault.ContainerHandle;
import com.aether.sky.addon.oneblock.storage.OneBlockContainerVault.DrainResult;
import com.aether.sky.addon.oneblock.runtime.OneBlockProgress.StageView;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.ContainerStageEntry;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies keyed DB write coalescing + dialect batch UPSERTs, empty-container retention across
 * relogs, generic Furnace/Barrel container handling, lazy serialization, and anti-dupe break draining.
 */
final class OneBlockPersistenceAndVaultTest {

    static OneBlockLiveProgress anchor(UUID island, UUID player) {
        return new OneBlockRun(new OneBlockGame(island, player, OneBlockExamples.FULL,
                new OneBlockGame.Account())).anchor(OneBlockGame.Role.OVERWORLD);
    }

    @Test
    void coalescesBurstBreaksIntoSingleSqlBatchRowAndIsolatesIslandResets(@TempDir Path dir) throws Exception {
        UUID island1 = UUID.randomUUID();
        UUID island2 = UUID.randomUUID();
        UUID playerA = UUID.randomUUID();
        UUID playerB = UUID.randomUUID();
        UUID worldId = UUID.randomUUID();
        byte[] sampleBlob = "partial-furnace-state".getBytes(StandardCharsets.UTF_8);

        try (var io = new BackgroundIoExecutor("oneblock-test-io", 2);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("oneblock.db"), "oneblock"), io);
             var sessions1 = SessionRegistry.forStandalone()) {

            pool.writeTransactionVoid(sql -> {
                sql.execute("CREATE TABLE sky_islands (id VARCHAR(36) PRIMARY KEY)");
                sql.update("INSERT INTO sky_islands(id) VALUES(?)", q -> q.setString(1, island1.toString()));
                sql.update("INSERT INTO sky_islands(id) VALUES(?)", q -> q.setString(1, island2.toString()));
            });

            sessions1.attachSynthetic(playerA, worldId);
            sessions1.attachSynthetic(playerB, worldId);

            long sqlRows;
            long sqlBatches;
            try (var store = new OneBlockProgressStore(pool, name -> name, () -> OneBlockExamples.FULL, io, sessions1, ignored -> {})) {
                store.preloadSessionAsync(sessions1.find(playerA)).get(5, TimeUnit.SECONDS);
                store.preloadSessionAsync(sessions1.find(playerB)).get(5, TimeUnit.SECONDS);
                OneBlockLiveProgress a1 = store.acquire(island1, playerA).anchor(OneBlockGame.Role.OVERWORLD);
                OneBlockLiveProgress b1 = store.acquire(island1, playerB).anchor(OneBlockGame.Role.OVERWORLD);
                OneBlockLiveProgress a2 = store.acquire(island2, playerA).anchor(OneBlockGame.Role.OVERWORLD);

                // 50 rapid breaks for playerA on island1 must coalesce into 1 single dirty queue entry.
                for (int i = 0; i < 50; i++) {
                    a1.advanceStage();
                    store.markDirty(a1);
                }
                a1.updateContainerState(50, sampleBlob);
                store.markDirty(a1);

                b1.advanceStage();
                store.markDirty(b1);
                a2.setProgress(42L, 42);
                store.markDirty(a2);

                // Closing drains everything in one JDBC batch of only the 3 unique dirty keys.
                store.close();
                sqlRows = store.totalSqlRows();
                sqlBatches = store.totalSqlBatches();
            }
            assertEquals(1L, sqlBatches, "52 mutations across 3 keys must flush in 1 batch");
            assertEquals(3L, sqlRows, "52 mutations across 3 keys must coalesce to exactly 3 SQL rows");

            try (var sessions2 = SessionRegistry.forStandalone();
                 var reloaded = new OneBlockProgressStore(pool, name -> name, () -> OneBlockExamples.FULL, io, sessions2, ignored -> {})) {
                var sA = sessions2.attachSynthetic(playerA, worldId);
                var sB = sessions2.attachSynthetic(playerB, worldId);
                reloaded.preloadSessionAsync(sA).get(5, TimeUnit.SECONDS);
                reloaded.preloadSessionAsync(sB).get(5, TimeUnit.SECONDS);

                OneBlockLiveProgress a1 = reloaded.acquire(island1, playerA).anchor(OneBlockGame.Role.OVERWORLD);
                OneBlockLiveProgress b1 = reloaded.acquire(island1, playerB).anchor(OneBlockGame.Role.OVERWORLD);
                OneBlockLiveProgress a2 = reloaded.acquire(island2, playerA).anchor(OneBlockGame.Role.OVERWORLD);
                assertEquals(50L, a1.minedCount());
                assertEquals(50, a1.stage());
                assertEquals(50, a1.containerStage());
                assertArrayEquals(sampleBlob, a1.containerBlob());
                assertEquals(1L, b1.minedCount());
                assertEquals(42L, a2.minedCount());

                pool.writeTransactionVoid(sql -> reloaded.resetIslandInTransaction(sql, island1));
                reloaded.evictIslandFromSessions(island1);
                assertEquals(0L, reloaded.acquire(island1, playerA).anchor(OneBlockGame.Role.OVERWORLD).minedCount());
                assertEquals(42L, reloaded.acquire(island2, playerA).anchor(OneBlockGame.Role.OVERWORLD).minedCount());
            }
        }
    }

    @Test
    void emptiedContainerRemainsEmptyWithoutAdvancingAndNeverRerollsOnReopen() {
        PhaseConfig phase = parseSinglePhase("plains", """
                title: "<green>Plains"
                unlock-at: 0
                entries:
                  - { kind: block, block: GRASS_BLOCK, weight: 10 }
                  - { kind: block, block: DIRT, weight: 10 }
                milestones:
                  - every: 5
                    pool:
                      - kind: container
                        block: BARREL
                        rolls: 3
                        bonus-exp: 10
                        loot:
                          - kind: item
                            weight: 50
                            item: { material: APPLE, amount: 2 }
                          - kind: item
                            weight: 50
                            item: { material: BREAD, amount: 3 }
                """);
        AtomicInteger serializeCalls = new AtomicInteger();
        var vault = new OneBlockContainerVault(
                (spec, viewer) -> new StubItemStack(spec.material(), spec.amount()),
                size -> new FakeContainerHandle(size, serializeCalls)
        );
        StageView barrelView = milestoneView(phase, 5, 5L);

        OneBlockLiveProgress live = anchor(UUID.randomUUID(), UUID.randomUUID());
        live.setProgress(5L, 5);
        ContainerHandle handle = vault.getOrMaterialize(live, barrelView, null, null);
        assertEquals(27, handle.size());
        assertEquals(3, countNonEmpty(handle.snapshotAll()));
        assertEquals(0, serializeCalls.get(), "Opening a container must not eagerly serialize");

        // Player takes every item out via GUI -> zero serialization during clicks.
        for (int i = 0; i < handle.size(); i++) {
            if (handle.getItem(i) != null) handle.setItem(i, null);
        }
        assertEquals(0, serializeCalls.get(), "Container clicks must defer serialization until close");

        // Closing the emptied container must NOT advance the stage; stores EMPTY_BLOB without serializing.
        vault.handleClose(live, handle, null);
        assertEquals(0, serializeCalls.get(), "Empty containers must persist EMPTY_BLOB without NBT serialization");
        assertEquals(5, live.stage());
        assertEquals(5L, live.minedCount());
        assertEquals(5, live.containerStage());
        assertArrayEquals(OneBlockLiveProgress.EMPTY_BLOB, live.containerBlob());
        assertFalse(handle.isFrozen());

        // Simulate disconnect/relog: fresh LiveProgress loaded with containerStage=5 and EMPTY_BLOB stays empty.
        OneBlockLiveProgress relogged = anchor(live.islandId(), live.playerId());
        relogged.applyLoadedIfUntouched(live.snapshotDirect());
        ContainerHandle reopened = vault.getOrMaterialize(relogged, barrelView, null, null);
        assertEquals(0, countNonEmpty(reopened.snapshotAll()), "Emptied container must stay empty after relog");

        // Only breaking the empty container advances to stage 6 and drops 0 items.
        DrainResult drained = vault.drainOnBreak(null, null, 0, 80, 0, relogged, barrelView, null);
        assertTrue(drained.items().isEmpty());
        assertEquals(0, drained.experience());
        assertTrue(reopened.isFrozen());
        assertEquals(6, relogged.stage());
        assertEquals(6L, relogged.minedCount());
        assertEquals(-1, relogged.containerStage());
    }

    @Test
    void genericFurnaceMilestoneAndRegularFurnaceSupportLazySerializationAndBreakDrops() {
        PhaseConfig phase = parseSinglePhase("underground", """
                title: "<gray>Underground"
                unlock-at: 0
                entries:
                  - { kind: block, block: STONE, weight: 50 }
                  - { kind: block, block: FURNACE, weight: 50 }
                milestones:
                  - every: 10
                    pool:
                      - kind: container
                        block: FURNACE
                        rolls: 3
                        bonus-exp: 15
                        loot:
                          - kind: item
                            weight: 40
                            item: { material: COAL, amount: 4 }
                          - kind: item
                            weight: 30
                            item: { material: IRON_INGOT, amount: 2 }
                          - kind: item
                            weight: 30
                            item: { material: RAW_IRON, amount: 3 }
                """);
        AtomicInteger createdHandles = new AtomicInteger();
        AtomicInteger serializeCalls = new AtomicInteger();
        var vault = new OneBlockContainerVault(
                (spec, viewer) -> new StubItemStack(spec.material(), spec.amount()),
                size -> {
                    createdHandles.incrementAndGet();
                    return new FakeContainerHandle(size, serializeCalls);
                }
        );

        // 1. Furnace milestone (3 slots): partial take -> close serializes once -> break drops remaining 2 + smelting XP.
        StageView furnaceMilestone = milestoneView(phase, 10, 10L);
        OneBlockLiveProgress live1 = anchor(UUID.randomUUID(), UUID.randomUUID());
        live1.setProgress(10L, 10);
        FakeContainerHandle furnace = (FakeContainerHandle) vault.getOrMaterialize(live1, furnaceMilestone, null, null);
        assertEquals(3, furnace.size());
        assertEquals(3, countNonEmpty(furnace.snapshotAll()));
        furnace.setItem(0, null);
        furnace.lit = true;
        furnace.storedExp = 11;
        live1.setFurnaceLit(true);
        assertTrue(live1.isFurnaceLit());
        assertEquals(0, serializeCalls.get());
        vault.handleClose(live1, furnace, null);
        assertEquals(1, serializeCalls.get(), "Partial container serializes once on close");
        assertEquals(10, live1.stage());

        DrainResult furnaceDrain = vault.drainOnBreak(null, null, 8, 80, 8, live1, furnaceMilestone, null);
        assertEquals(2, furnaceDrain.items().size());
        assertEquals(11, furnaceDrain.experience());
        assertTrue(furnace.isFrozen());
        assertFalse(live1.isFurnaceLit());
        assertEquals(11, live1.stage());

        // 2. Untouched regular FURNACE from entries pool: breaking allocates ZERO containers.
        StageView regularFurnace = new StageView(1, 0L, 3, 3L, phase, phase.entryAt(1), null,
                BlockEntry.vanilla(Material.FURNACE), null, null, null,
                MenuKind.FURNACE, VirtualFurnaceKind.FURNACE, null, null, null, Component.text("Furnace"));
        OneBlockLiveProgress live2 = anchor(UUID.randomUUID(), UUID.randomUUID());
        live2.setProgress(3L, 3);
        int beforeHandles = createdHandles.get();
        DrainResult untouchedDrain = vault.drainOnBreak(null, null, 8, 80, 8, live2, regularFurnace, null);
        assertTrue(untouchedDrain.items().isEmpty());
        assertEquals(0, untouchedDrain.experience());
        assertEquals(beforeHandles, createdHandles.get(), "Breaking untouched regular container must allocate 0 handles");
        assertEquals(4, live2.stage());

        // 3. Regular FURNACE where player stored fuel and it stays lit even when slots empty: persists non-empty blob.
        OneBlockLiveProgress live3 = anchor(UUID.randomUUID(), UUID.randomUUID());
        live3.setProgress(3L, 3);
        FakeContainerHandle regularHandle = (FakeContainerHandle) vault.getOrMaterialize(live3, regularFurnace, null, null);
        assertEquals(3, regularHandle.size());
        assertEquals(0, countNonEmpty(regularHandle.snapshotAll()));
        regularHandle.setItem(1, new StubItemStack(Material.COAL, 16));
        regularHandle.lit = true;
        vault.handleClose(live3, regularHandle, null);
        assertEquals(3, live3.stage());
        regularHandle.setItem(1, null);
        int beforeLitClose = serializeCalls.get();
        vault.handleClose(live3, regularHandle, null);
        assertEquals(beforeLitClose + 1, serializeCalls.get(), "Lit furnace must persist burn timer even with empty slots");
        regularHandle.setItem(1, new StubItemStack(Material.COAL, 16));
        DrainResult storedDrain = vault.drainOnBreak(null, null, 8, 80, 8, live3, regularFurnace, null);
        assertEquals(1, storedDrain.items().size());
        assertEquals(Material.COAL, storedDrain.items().getFirst().getType());
        assertEquals(16, storedDrain.items().getFirst().getAmount());
        assertEquals(4, live3.stage());
    }

    private static PhaseConfig parseSinglePhase(String id, String yaml) {
        ConfigDiagnostics diag = new ConfigDiagnostics();
        PhaseConfig phase = Objects.requireNonNull(
                OneBlockConfigCodec.decodePhaseFile(id, YamlLoader.parseString(yaml), diag)
        );
        assertFalse(diag.hasErrors(), () -> diag.formatReport());
        return phase;
    }

    private static StageView milestoneView(PhaseConfig phase, int stage, long mined) {
        ContainerStageEntry entry = (ContainerStageEntry) phase.replaceMilestones()[0].pool().getFirst();
        ContainerSpec spec = entry.container();
        BlockData stubData = null;
        return new StageView(1, 0L, stage, mined, phase, entry, null, BlockEntry.vanilla(spec.block()), null, stubData,
                null, spec.menuKind(), spec.furnaceKind(), null, null, spec, spec.titleComponent());
    }

    private static int countNonEmpty(@Nullable ItemStack[] items) {
        int count = 0;
        for (ItemStack item : items) {
            if (item != null && !item.isEmpty()) count++;
        }
        return count;
    }

    private static final class StubItemStack extends ItemStack {
        private final Material material;
        private final int amount;

        StubItemStack(Material material, int amount) {
            this.material = material;
            this.amount = amount;
        }

        @Override public Material getType() { return material; }
        @Override public int getAmount() { return amount; }
        @Override public boolean isEmpty() { return amount <= 0 || material == Material.AIR; }
    }

    private static final class FakeContainerHandle implements ContainerHandle {
        private final @Nullable ItemStack[] slots;
        private final AtomicInteger serializeCalls;
        private boolean frozen;
        boolean lit;
        int storedExp;
        private @Nullable Consumer<ContainerHandle> listener;

        FakeContainerHandle(int size, AtomicInteger serializeCalls) {
            this.slots = new ItemStack[size];
            this.serializeCalls = serializeCalls;
        }

        @Override public int size() { return slots.length; }
        @Override public boolean isFrozen() { return frozen; }
        @Override public boolean isLit() { return lit; }
        @Override public @Nullable ItemStack getItem(int slot) { return slots[slot]; }
        @Override public void setItem(int slot, @Nullable ItemStack item) {
            if (frozen) return;
            slots[slot] = item;
            if (listener != null) listener.accept(this);
        }
        @Override public int insertAmount(ItemStack template, int amount) {
            if (frozen) return amount;
            for (int i = 0; i < slots.length; i++) {
                if (slots[i] == null) {
                    slots[i] = template;
                    if (listener != null) listener.accept(this);
                    return 0;
                }
            }
            return amount;
        }
        @Override public @Nullable ItemStack[] snapshotAll() { return Arrays.copyOf(slots, slots.length); }
        @Override public byte[] serializeAsBytes() {
            serializeCalls.incrementAndGet();
            return new byte[]{1};
        }
        @Override public void loadFromBytes(byte[] bytes) {}
        @Override public void invalidateAndFreeze() {
            frozen = true;
            lit = false;
        }
        @Override public DrainResult drainAndFreeze(@Nullable World world, int x, int y, int z) {
            frozen = true;
            lit = false;
            int exp = storedExp;
            storedExp = 0;
            return new DrainResult(OneBlockContainerVault.collectNonEmpty(snapshotAll()), exp);
        }
        @Override public void onChange(@Nullable Consumer<ContainerHandle> listener) { this.listener = listener; }
        @Override public @Nullable SharedVirtualInventory nativeInventory() { return null; }
        @Override public @Nullable VirtualFurnace nativeFurnace() { return null; }
    }
}
