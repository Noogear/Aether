package com.aether.sky.addon.oneblock.rules;

import com.aether.sky.addon.oneblock.OneBlockExamples;
import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.game.OneBlockMenus;
import com.aether.sky.addon.oneblock.runtime.OneBlockCommands;
import com.aether.sky.addon.oneblock.storage.OneBlockLedgerTest;
import com.aether.sky.addon.oneblock.storage.OneBlockRun;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static com.aether.sky.addon.oneblock.game.OneBlockDecisions.*;
import static com.aether.sky.addon.oneblock.rules.OneBlockEffects.Channel.*;
import static com.aether.sky.addon.oneblock.game.OneBlockGame.Role.*;
import static com.aether.sky.addon.oneblock.game.OneBlockGame.Stat.*;
import static com.aether.sky.addon.oneblock.game.OneBlockPipeline.*;
import static com.aether.sky.addon.oneblock.rules.OneBlockServices.Kind;
import static org.junit.jupiter.api.Assertions.*;

/** Each parameter has to change an observed result. Merely accepting its YAML is insufficient. */
final class OneBlockMountTest {
    private enum Scenario {
        PROGRESSION(0, 4), NETHER(3, 0.2), ROUTES(0, 4), SUPPLIES(0, 530), STAR(0, 340),
        TALENT(0, 10), BUFF(2, 300), BOON(3, 4), COMPASS(4, 5), RESONANCE(2, 0.12),
        AFFIX(2, 0), SHINY(2, 0.75), FUSION(8, 2), HEAT(8, 2), FEVER(1, 70), GEAR(3, 8000),
        PITY(3, 1), MILESTONE(9, 5), LUCKY(3, 50), GREEDY(6, 300), OVERCLOCK(6, 8),
        CORE(5, 200), PORTAL(2, 40), REALMS(4, 24), DUNGEONS(7, 720), ASSIST(7, 1),
        JUICE(7, 2000), CATALYST(7, 12000), COLLECTIONS(7, 80000), JACKPOT(10, 0.015),
        MARKET(3, 499), WITHDRAW(3, 200), HUD(0, 900), ALERTS(0, 5), PREVIEW(0, 5), MENU(0, 25), EFFECTS(0, 12);

        final int rank;
        final Number value;

        Scenario(int rank, Number value) {
            this.rank = rank;
            this.value = value;
        }
    }

    @TempDir Path base;

    @Test
    void everyOfficialMountChangesBehaviorWithItsOwnSwitchParameterAndRuntimeCondition() throws Exception {
        var files = OneBlockExamples.files();
        String file = "presets/full_challenge.yml";
        var root = files.get(file);
        assertEquals(Scenario.values().length, root.section("mounts").keys().size());
        for (var scenario : Scenario.values()) {
            String id = scenario.name().toLowerCase(Locale.ROOT);
            String path = "mounts." + id + ".";
            String arg = root.section(path + "with").keys().iterator().next();
            String baseline = sample(scenario, OneBlockExamples.FULL);
            files.put(file, root.withValue(path + "with." + arg, scenario.value));
            assertNotEquals(baseline, sample(scenario, OneBlockExamples.rules("full_challenge", files)), id + " parameter");
            files.put(file, root.withValue(path + "enabled", false));
            assertNotEquals(baseline, sample(scenario, OneBlockExamples.rules("full_challenge", files)), id + " disabled");
            files.put(file, root.withValue(path + "active-when", "cycle.lifetime_breaks >= 9999999"));
            assertNotEquals(baseline, sample(scenario, OneBlockExamples.rules("full_challenge", files)), id + " inactive");
        }
    }

    private static void set(OneBlockGame j, String key, long value) {
        j.write(j.rules.symbols.slot(key), value);
    }

    private static boolean act(OneBlockGame j, String input) {
        var choice = OneBlockCommands.parse(j.rules, input.split(" "), OVERWORLD);
        return choice != null && apply(j, choice);
    }

    private static String result(Object... fields) {
        return java.util.Arrays.toString(fields);
    }

    private String sample(Scenario key, OneBlockPack p) throws Exception {
        var j = new OneBlockGame(new UUID(100, 10), new UUID(123, 456), p, new OneBlockGame.Account());
        j.set(RANK, key.rank);
        j.resetCycle();
        var run = new OneBlockRun(j);
        return switch (key) {
            case PROGRESSION, STAR, SUPPLIES -> opening(run, key);
            case NETHER -> result(j.nether(), j.visible(NETHER));
            case ROUTES -> {
                j.set(OW, 400);
                yield result(act(j, "path 2"), act(j, "path 4"));
            }
            case COMPASS -> result(act(j, "compass 2"));
            case BOON -> result(act(j, "use boon force 1"));
            case RESONANCE, SHINY, AFFIX -> nextAct(j);
            case FUSION -> result(OneBlockRoutes.index(j, OVERWORLD, 1));
            case HEAT -> result(act(j, "use heat set 3"));
            case FEVER, LUCKY, PITY -> rolls(j);
            case MILESTONE -> {
                j.set(CLAIMED, j.acts() - 1);
                j.set(DUE, 1);
                yield result(act(j, "claim"), j.value("asset.default__0_souls"));
            }
            case REALMS, JUICE, DUNGEONS, CATALYST -> trial(key, j);
            case ASSIST -> result(run.admit(new UUID(1, 1)), run.admit(new UUID(1, 2)));
            case JACKPOT -> {
                j.income(1000);
                yield result(j.get(COINS), j.get(FEE));
            }
            case PORTAL, MARKET, WITHDRAW -> ledger(p, key);
            case HUD -> result(j.on(Kind.HUD), p.visual.progress.durationMs());
            case ALERTS -> result(j.on(Kind.ALERTS), p.visual.warning);
            case PREVIEW -> result(j.on(Kind.PREVIEW), p.visual.preview);
            case MENU -> result(j.on(Kind.MENU), OneBlockMenus.args(j).get("ob_cmd0"));
            case EFFECTS -> result(j.on(Kind.DISPLAY), p.burst == null ? 0 : p.burst.style().count());
            default -> purchase(key, j);
        };
    }

    private static String opening(OneBlockRun run, Scenario key) {
        var j = run.game;
        int blocks = key == Scenario.PROGRESSION ? 1600 : key == Scenario.STAR ? 339 : 520;
        for (int i = 0; i < blocks; i++) run.anchor(OVERWORLD).advanceStage();
        return result(j.get(DUE), j.value("event.star__star"), j.value("event.supplies__drip_0"));
    }

    private static String nextAct(OneBlockGame j) {
        set(j, "event.shiny__shiny.pity", 10);
        j.set(PROGRESS, Math.ceilDiv(j.required(), (long) j.acts()));
        advanceActs(j);
        return result(j.value("event.affix__temper.hits"), j.value("state.shiny__shine"), j.stats().value(YIELD, 1),
                j.value("asset.resonance__combo"), j.stats().value(PROGRESS_STEP, 1));
    }

    private static String rolls(OneBlockGame j) {
        j.set(LIFETIME, 199);
        mine(j, OVERWORLD);
        long early = j.value("event.lucky__lucky.hits");
        set(j, "event.lucky__lucky.pity", 219);
        mine(j, OVERWORLD);
        return result(early, j.value("event.lucky__lucky.hits"), j.get(PROGRESS), j.value("state.fever__fever"));
    }

    private static String purchase(Scenario key, OneBlockGame j) {
        j.income(120000);
        set(j, "asset.default__0_relics", 8);
        set(j, "asset.default__0_souls", 12);
        set(j, "asset.default__0_stones", 4);
        set(j, "event.greedy__greedy.pool", 1);
        boolean done = switch (key) {
            case TALENT -> act(j, "use talent raise");
            case BUFF -> act(j, "use buff buy 1");
            case GEAR -> act(j, "use gear craft");
            case GREEDY -> act(j, "use greedy bet");
            case OVERCLOCK -> act(j, "use overclock set 1 100");
            case CORE -> act(j, "use core raise");
            case COLLECTIONS -> {
                for (var id : List.of("focus", "earth", "inferno", "stardust", "ember")) set(j, "asset.default__0_" + id, 12);
                yield act(j, "use collections wish_heart 1") && act(j, "use collections forge_heart 1");
            }
            default -> throw new AssertionError(key);
        };
        mine(j, OVERWORLD);
        return result(done, j.get(SPENT), j.value("asset.default__0_souls"), j.value("state.buff__tonic"));
    }

    private static String trial(Scenario key, OneBlockGame j) {
        j.income(20000);
        set(j, "asset.default__0_ticket", 1);
        set(j, "asset.default__0_key", 1);
        if (key == Scenario.REALMS || key == Scenario.JUICE) {
            boolean ok = act(j, "use realms grove " + (key == Scenario.JUICE ? 1 : 0));
            long blocks = j.get(LEFT);
            for (int n = 0; n < blocks; n++) mine(j, OVERWORLD);
            return result(ok, blocks, j.get(SPENT), j.get(CLEARS));
        }
        var c = new Choice(Action.CHALLENGE, key == Scenario.CATALYST ? 1 : 0, 0, END, "dungeons__ruin");
        boolean ok = apply(j, c);
        int waves = j.waves();
        for (int i = 1; i <= waves; i++) assertTrue(apply(j, new Choice(Action.WAVE, i, 0, END)));
        return result(ok, waves, j.get(SPENT), j.get(CLEARS), j.get(PROGRESS));
    }

    private String ledger(OneBlockPack p, Scenario key) throws Exception {
        try (var db = new OneBlockLedgerTest.Fixture(Files.createTempDirectory(base, key.name()), p)) {
            var a = db.join(db.first, new UUID(1, 1));
            if (key == Scenario.MARKET) {
                set(a.game, "asset.default__0_ticket", 1);
                return result(db.act(a, Action.SELL, 3, 500));
            }
            if (key == Scenario.WITHDRAW) {
                a.game.income(1000);
                return result(db.act(a, Action.WITHDRAW, 0, 250), a.game.get(PAYOUT));
            }
            for (int r = 0; r < 2; r++) {
                a.game.set(OW, a.game.required());
                a.game.set(PROGRESS, a.game.required());
                assertTrue(db.act(a, Action.REBIRTH, 1, 0));
            }
            set(a.game, "asset.default__0_portal_frame_bound", 48);
            return result(db.act(a, Action.CONTRIBUTE, 48, 0), db.act(a, Action.CONTRIBUTE, 40, 0));
        }
    }
}
