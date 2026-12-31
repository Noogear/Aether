package com.aether.sky.addon.oneblock.storage;

import com.aether.sky.addon.oneblock.OneBlockExamples;
import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.pack.OneBlockPackLoader;
import com.aether.sky.addon.oneblock.runtime.OneBlockCommands;
import com.aether.core.config.YamlLoader;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions.Action;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions.Choice;
import com.aether.sky.addon.oneblock.game.OneBlockGame.Role;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.UUID;

import static com.aether.sky.addon.oneblock.game.OneBlockGame.Role.*;
import static com.aether.sky.addon.oneblock.game.OneBlockGame.Stat.*;
import static org.junit.jupiter.api.Assertions.*;

final class OneBlockQuickPlayTest {
    private OneBlockRun run;
    private OneBlockProgressStore store;

    private InputStream resource(String path) {
        var sample = getClass().getResourceAsStream("/quick/" + path);
        return sample != null ? sample : getClass().getResourceAsStream("/" + path);
    }

    private boolean act(String input, Role role) {
        String[] parts = input.split(" ");
        assertTrue(run.game.rules.commands.contains(parts[0]), input);
        Choice c = OneBlockCommands.parse(run.game.rules, parts, role);
        assertNotNull(c, input);
        return store.decide(run, c).join();
    }

    private void breakBlock(Role role) {
        assertTrue(run.mineable(store.rules(), role));
        var live = run.anchor(role);
        live.advanceStage();
        store.markDirty(live);
    }

    private void mine(Role role, long limit) {
        int count = 0;
        while (run.game.get(role == NETHER ? NE : OW) < limit && count++ < 3000) breakBlock(role);
        assertTrue(count < 3000);
    }

    @Test
    void bundledFastProfileFromFirstBlockThroughCollection(@TempDir Path dir, TestReporter report) {
        // Paper resolves dimension biomes through its live RegistryAccess during server boot.
        var config = YamlLoader.parseString(OneBlockExamples.text("config.yml"));
        assertEquals(3, config.sectionList("dimensions").size());
        var preset = config.string("preset", "");
        var pack = new OneBlockPackLoader(dir, this::resource, null, () -> preset, () -> {});
        var r = pack.get();
        assertEquals("default:full_challenge", r.preset);
        assertFalse(r.commands.contains("withdraw"));
        assertEquals(159, r.route.choiceAt());
        assertEquals(209, r.route.secondAt());
        assertEquals(12, r.portal.required);
        try (var db = new OneBlockLedgerTest.Fixture(dir, r)) {
            store = db.store;
            run = db.join(db.first, new UUID(20, 42));
            assertEquals(18, r.expeditions.realms.get("realms__grove").blocks().amount(run.game.frame));
            assertEquals(60, r.expeditions.dungeons.get("dungeons__throne").waves()[4].hp().eval(run.game.frame));
            play(report);
            var j = run.game;
            db.sessions.detachPlayer(j.player);
            var restored = db.join(db.first, j.player).game;
            assertArrayEquals(j.playerBytes(), restored.playerBytes());
            assertArrayEquals(j.runBytes(), restored.runBytes());
            assertTrue(store.ledger.gate(db.first, db.rules).open());
        }
    }

    private void play(TestReporter report) {
        var j = run.game;
        mine(OVERWORLD, 159);
        assertTrue(j.value("event.star__star") > 0);
        assertTrue(act("path 2", OVERWORLD));
        int opened = 0;
        for (int rank = 0; rank <= 10; rank++) {
            if (rank >= 8) assertTrue(act("use heat set 3", OVERWORLD));
            if (rank >= 3) assertTrue(act("use boon force 1", OVERWORLD));
            if (rank >= 6) assertTrue(act("use overclock set 1 1500", OVERWORLD));
            mine(OVERWORLD, j.overworld());
            mine(NETHER, j.nether());
            if (opened == 0 && j.value("asset.default__0_portal_frame_bound") + j.value("asset.default__0_portal_frame_tradable") >= j.rules.portal.required) {
                assertTrue(act("contribute 12", OVERWORLD));
                assertTrue(store.decide(run, new Choice(Action.OPEN, 0, 0, OVERWORLD)).join());
                assertTrue(store.ledger.gate(j.island, j.rules).open());
                opened = rank;
            }
            if (rank >= 6) assertTrue(opened > 0);
            if (rank >= 4) clearRealms(j, opened > 0);
            if (opened > 0) clearTrials(j);
            while (!j.ready() && j.get(LIFETIME) < 30000) breakBlock(OVERWORLD);
            assertTrue(j.ready());
            assertTrue(act("claim", OVERWORLD));
            act("use gear craft", OVERWORLD);
            for (int i = 0; i < 100; i++) if (!act("use core raise", OVERWORLD)) break;
            assertTrue(act(rank == 0 ? "rebirth 1" : "rebirth", OVERWORLD));
        }
        assertEquals(4, j.value("upgrade.gear__sets"));
        assertEquals(20, j.value("upgrade.core__core_altar"));
        assertTrue(act("use collections wish_heart 1", OVERWORLD));
        assertTrue(act("use collections forge_heart 1", OVERWORLD));
        assertEquals(1, j.value("asset.collections__heart"));
        assertEquals(j.get(MINTED), j.get(COINS) + j.get(SPENT) + j.get(TAXED));
        assertTrue(j.get(LIFETIME) < 15000);
        report.publishEntry("quick-demo", "R" + opened + " portal, " + j.get(LIFETIME) + " mined");
    }

    private void clearRealms(OneBlockGame j, boolean opened) {
        for (Role role : Role.values()) {
            if (role == END && !opened) continue;
            if (act("use realms " + java.util.List.of("grove", "fissure", "vault").get(role.ordinal()) + (j.rank() >= 7 ? " 1" : " 0"), role)) {
                for (int i = 0; i < 18; i++) breakBlock(role);
                assertEquals(0, j.get(LEFT));
            }
        }
    }

    private void clearTrials(OneBlockGame j) {
        for (int tier = 1; tier <= 3; tier++) {
            if (!act("use dungeons " + java.util.List.of("ruin", "fort", "throne").get(tier - 1) + (j.rank() >= 7 ? " 1" : " 0"), END)) continue;
            int waves = j.waves();
            for (int wave = 1; wave <= waves; wave++) {
                assertTrue(store.decide(run, new Choice(Action.WAVE, wave, 0, END)).join());
            }
            assertEquals(0, j.get(BOSS));
        }
    }
}
