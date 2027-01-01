package com.aether.sky.addon.oneblock.runtime;

import com.aether.sky.addon.oneblock.OneBlockExamples;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions;
import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.pack.OneBlockCatalog;
import com.aether.sky.addon.oneblock.rules.OneBlockEffects;
import com.aether.sky.addon.oneblock.rules.OneBlockPack;
import com.aether.sky.addon.oneblock.rules.OneBlockWeights;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig;
import com.aether.sky.addon.oneblock.stage.OneBlockConfigCodec;
import com.aether.sky.addon.oneblock.stage.OneBlockPhasePack;
import com.aether.sky.addon.oneblock.storage.OneBlockContainerVault.ContainerHandle;
import com.aether.sky.addon.oneblock.storage.OneBlockContainerVault.DrainResult;
import com.aether.sky.addon.oneblock.storage.OneBlockRun;
import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.ContentPacks;
import com.aether.core.config.YamlLoader;
import com.aether.core.config.YamlSection;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.engine.ui.inventory.SharedVirtualInventory;
import com.aether.engine.virtualblock.VirtualFurnace;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static com.aether.sky.addon.oneblock.game.OneBlockGame.Role.*;
import static org.junit.jupiter.api.Assertions.*;

final class OneBlockConcurrencyAndScopeTest {
    private static OneBlockRun run(OneBlockPack rules) {
        return new OneBlockRun(new OneBlockGame(UUID.randomUUID(), UUID.randomUUID(), rules, new OneBlockGame.Account()));
    }

    @Test
    void conditionalWeightsReadEveryEligibilityExactlyOnceAcrossBitBoundary() {
        for (int count : new int[]{2, 64, 65}) {
            String yaml = "title: test\nunlock-at: 0\nentries:\n"
                    + "  - {kind: block, block: DIRT, weight: 1}\n"
                    + "  - {kind: block, block: STONE, weight: 9, when: 'math({stage} > 1)'}\n".repeat(count - 1);
            var diag = new ConfigDiagnostics();
            var phase = OneBlockConfigCodec.decodePhaseFile("test", YamlLoader.parseString(yaml), diag);
            assertNotNull(phase, () -> diag.errors().toString());
            assertTrue(phase.hasConditions());
            var reads = new AtomicInteger();
            for (int eligible : new int[]{0, count - 1}) {
                reads.set(0);
                assertEquals(eligible, OneBlockWeights.Window.pickConditional(phase, null, null, 91L,
                        c -> reads.getAndIncrement() == eligible));
                assertEquals(count, reads.get());
            }
        }
    }

    @Test
    void grantStorageFollowsTheActivePlanAndDoesNotResizeOnFirstHit() {
        var run = run(OneBlockExamples.VANILLA);
        assertTrue(run.align(OneBlockExamples.FULL));
        var j = run.game;
        var slots = j.frame.staged;
        assertTrue(slots.length > 0);
        for (int n = 0; n < 4000; n++) run.anchor(OVERWORLD).advanceStage();
        assertSame(slots, j.frame.staged);
        assertSame(OneBlockEffects.TagSnapshot.EMPTY, j.tagSnapshot());
        assertTrue(run.align(OneBlockExamples.VANILLA));
        assertEquals(0, j.frame.staged.length);
    }

    @Test
    void realmBonusFollowsTheStageIdAfterReorderingThePool() {
        var docs = OneBlockExamples.files();
        String name = OneBlockExamples.gamePath("realms");
        String realms = OneBlockExamples.text("packs/default/" + name)
                .replace("default:nether_fortress", "placeholder").replaceFirst("default:end_city", "default:nether_fortress")
                .replace("placeholder", "default:end_city");
        docs.put(name, YamlLoader.parseString(realms));
        var j = run(OneBlockExamples.rules("full_challenge", docs)).game;
        j.set(OneBlockGame.Stat.RANK, 7);
        j.resetCycle();
        j.write(j.rules.symbols.slot("asset.default__0_nether_key"), 1);
        var entry = new OneBlockDecisions.Choice(OneBlockDecisions.Action.CHALLENGE, 0, 0, NETHER, "realms__fissure");
        assertTrue(OneBlockDecisions.apply(j, entry));
        j.frame.role = NETHER;
        j.set(OneBlockGame.Stat.STYLE, 0);
        j.rules.guarantees.clear(j);
        assertTrue(j.value("asset.default__0_portal_frame_bound") + j.value("asset.default__0_portal_frame_tradable") > 0);
    }

    @Test
    void burstPricingRestoresAllTemporaryFields() {
        var j = run(OneBlockExamples.FULL).game;
        j.frame.level = 71;
        j.frame.burst = false;
        j.rules.mechanics.modes.get("overclock__overclock").price(j, 1, true);
        assertFalse(j.frame.burst);
        assertEquals(71, j.frame.level);
    }

    @Test
    void concurrentViewSelectionReadsPublishedGateAndStageWhileOwnerMines() throws Exception {
        var docs = OneBlockExamples.files();
        String path = "presets/full_challenge.yml";
        docs.put(path, docs.get(path).withValue("mounts.portal.active-when", "cycle.progress >= 2")
                .withValue("mounts.progression.active-when", "cycle.rank < 10"));
        var run = run(OneBlockExamples.rules("full_challenge", docs));
        var live = run.anchor(OVERWORLD);
        assertFalse(run.anchor(END).gateActive());
        live.advanceStage();
        live.advanceStage();
        assertTrue(run.anchor(END).gateActive());
        var start = new CountDownLatch(1);
        try (var io = new BackgroundIoExecutor("oneblock-view-test", 1)) {
            var observer = io.run(() -> {
                start.countDown();
                for (int n = 0; n < 20000; n++) {
                    var snap = live.snapshot();
                    var entry = OneBlockProgress.selectPrimaryEntry(snap.sequence(), run.game.player,
                            snap.local(), snap.phase(), c -> true, live);
                    assertNotNull(entry);
                    assertTrue(run.anchor(END).gateActive());
                }
            });
            start.await();
            for (int n = 0; n < 20000; n++) live.advanceStage();
            observer.join();
        }
        assertEquals(20002, run.game.get(OneBlockGame.Stat.LIFETIME));
        assertEquals(OVERWORLD, run.game.frame.role);
    }

    @Test
    void cachedViewRejectsStaleSnapshotTagVersionAndSnapshotCapturesStorage() {
        var run = run(OneBlockExamples.FULL);
        var live = run.anchor(OVERWORLD);
        var beforeSnap = live.snapshot();
        var stubView = new OneBlockProgress.StageView(
                1, 0L, beforeSnap.stage(), beforeSnap.minedCount(), beforeSnap.phase(),
                beforeSnap.phase().entryAt(0), null, OneBlockConfig.BlockEntry.vanilla(org.bukkit.Material.DIRT),
                null, null, null, null, null, null, null, null, null
        );
        live.cacheView(beforeSnap, 0L, stubView);
        assertSame(stubView, live.cachedView(1, 0L, 0L));
        assertNull(live.cachedView(1, 0L, 1L));
        live.advanceStage();
        live.cacheView(beforeSnap, 0L, stubView);
        assertNull(live.cachedView(1, 0L, 0L));
        var dbSnap = run.snapshot(run.game);
        run.retired = true;
        assertEquals(OneBlockExamples.FULL.storage, dbSnap.storage());
        assertFalse(dbSnap.retired());
    }

    @Test
    void nettyMaskNeverEvaluatesConditionsAndUsesPublishedTickSnapshot() {
        Map<String, YamlSection> phaseDocs = new java.util.HashMap<>();
        for (String path : ContentPacks.index("packs/default/phases.index", n -> OneBlockExamples.class.getResourceAsStream("/" + n))) {
            String raw = OneBlockExamples.text("packs/default/phases/" + path);
            if ("vanilla/overworld/01_plains.yml".equals(path)) {
                raw = raw.replace(
                        "  - { kind: block, block: MELON, weight: 6 }",
                        "  - { kind: block, block: MELON, weight: 6 }\n  - { kind: block, block: DIAMOND_BLOCK, weight: 1000, when: 'perm(oneblock.vip)' }"
                );
            }
            phaseDocs.put(path, OneBlockCatalog.phase("default", path, YamlLoader.parseString(raw)));
        }
        var catalog = new OneBlockCatalog();
        catalog.add("default", "pack", YamlLoader.parseString(OneBlockExamples.text("packs/default/pack.yml")));
        OneBlockExamples.files().forEach((name, row) -> {
            if (name.startsWith("lang/")) catalog.language("default", name.substring(5), row);
            else catalog.add("default", name.substring(0, name.indexOf('/')), row);
        });
        var rules = new OneBlockPack("default:vanilla", OneBlockPhasePack.compileValidated(phaseDocs), catalog.assemble("default:vanilla"));
        var run = run(rules);
        var live = run.anchor(OVERWORLD);
        assertTrue(live.phase().hasConditions());
        Map<Material, BlockData> blocks = new ConcurrentHashMap<>();
        var cache = new OneBlockBlockCache(null, mat -> blocks.computeIfAbsent(mat, OneBlockConcurrencyAndScopeTest::stubBlockData));
        var host = new OneBlockActionHost(null, null, null, null);
        var resolver = new OneBlockViewResolver(cache, host, null);
        var permCalls = new AtomicInteger();
        var vipPlayer = (org.bukkit.entity.Player) Proxy.newProxyInstance(
                org.bukkit.entity.Player.class.getClassLoader(),
                new Class<?>[]{org.bukkit.entity.Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "hasPermission" -> { permCalls.incrementAndGet(); yield true; }
                    case "getName" -> "tester";
                    case "getUniqueId" -> run.game.player;
                    default -> throw new UnsupportedOperationException(method.getName());
                }
        );

        var cold = resolver.resolveNettyMask(1, 0L, run.game.island, run.game.player, null, 0, 64, 0, live);
        assertTrue(cold.needsWarmup());
        assertNotNull(cold.mask());
        assertEquals(0, permCalls.get(), "Netty mask lookup must never evaluate permissions or conditions");
        assertTrue(live.tryScheduleMaskWarmup());
        assertFalse(live.tryScheduleMaskWarmup());
        live.clearMaskWarmup();

        var tickView = resolver.resolveCachedView(1, 0L, run.game.island, run.game.player, vipPlayer, null, 0, 64, 0, live);
        assertTrue(permCalls.get() > 0);
        int callsAfterTick = permCalls.get();

        var warm = resolver.resolveNettyMask(1, 0L, run.game.island, run.game.player, null, 0, 64, 0, live);
        assertFalse(warm.needsWarmup());
        assertSame(tickView.blockData(), warm.mask());
        assertEquals(callsAfterTick, permCalls.get(), "Published Netty mask hit must not re-evaluate conditions");
    }

    @Test
    void offLockContainerSyncDoesNotBlockAdvanceStageAndDiscardsStaleBlobs() throws Exception {
        var run = run(OneBlockExamples.VANILLA);
        var live = run.anchor(OVERWORLD);
        var enteredSerialize = new CountDownLatch(1);
        var releaseSerialize = new CountDownLatch(1);
        var serializePayload = new byte[]{7, 8, 9};
        var slowHandle = new BlockingHandle(enteredSerialize, releaseSerialize, serializePayload);
        live.markContainerInitialized(live.stage(), true);
        live.attachContainer(slowHandle);

        try (var io = new BackgroundIoExecutor("oneblock-sync-test", 1)) {
            var dbSync = io.run(live::syncContainerBlobIfDirty);
            assertTrue(enteredSerialize.await(3, TimeUnit.SECONDS));

            // Tick thread advanceStage must not block while DB thread is serializing outside the lock.
            live.advanceStage();
            assertEquals(1, live.stage());
            releaseSerialize.countDown();
            dbSync.join();

            assertNull(live.containerBlob(), "Stale pre-break container blob must be discarded");
        }
    }

    private static BlockData stubBlockData(Material mat) {
        return (BlockData) Proxy.newProxyInstance(
                BlockData.class.getClassLoader(),
                new Class<?>[]{BlockData.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getMaterial" -> mat;
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "toString" -> "StubBlockData[" + mat + "]";
                    default -> null;
                }
        );
    }

    private static final class BlockingHandle implements ContainerHandle {
        private final CountDownLatch entered;
        private final CountDownLatch release;
        private final byte[] bytes;
        private final AtomicBoolean frozen = new AtomicBoolean();

        BlockingHandle(CountDownLatch entered, CountDownLatch release, byte[] bytes) {
            this.entered = entered;
            this.release = release;
            this.bytes = bytes;
        }

        @Override public int size() { return 27; }
        @Override public boolean isFrozen() { return frozen.get(); }
        @Override public boolean isLit() { return false; }
        @Override public @Nullable ItemStack getItem(int slot) { return null; }
        @Override public void setItem(int slot, @Nullable ItemStack item) {}
        @Override public int insertAmount(ItemStack template, int amount) { return amount; }
        @Override public @Nullable ItemStack[] snapshotAll() { return new ItemStack[27]; }
        @Override public byte[] serializeAsBytes() { return bytes; }
        @Override public byte[] serializeOrEmpty() {
            entered.countDown();
            try {
                if (!release.await(3, TimeUnit.SECONDS)) throw new AssertionError("Timed out");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return bytes;
        }
        @Override public void loadFromBytes(byte[] b) {}
        @Override public void invalidateAndFreeze() { frozen.set(true); }
        @Override public DrainResult drainAndFreeze(@Nullable World world, int x, int y, int z) {
            frozen.set(true);
            return DrainResult.EMPTY;
        }
        @Override public void onChange(@Nullable Consumer<ContainerHandle> listener) {}
        @Override public @Nullable SharedVirtualInventory nativeInventory() { return null; }
        @Override public @Nullable VirtualFurnace nativeFurnace() { return null; }
    }
}
