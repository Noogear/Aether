package com.aether.sky.addon.oneblock.runtime;

import com.aether.sky.addon.oneblock.OneBlockExamples;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions;
import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.rules.OneBlockEffects;
import com.aether.sky.addon.oneblock.rules.OneBlockPack;
import com.aether.sky.addon.oneblock.rules.OneBlockWeights;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig;
import com.aether.sky.addon.oneblock.stage.OneBlockConfigCodec;
import com.aether.sky.addon.oneblock.storage.OneBlockRun;
import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlLoader;
import com.aether.core.exec.BackgroundIoExecutor;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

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
}
