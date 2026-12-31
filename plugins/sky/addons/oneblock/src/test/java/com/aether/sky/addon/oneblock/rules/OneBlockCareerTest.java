package com.aether.sky.addon.oneblock.rules;

import com.aether.sky.addon.oneblock.OneBlockExamples;
import com.aether.sky.addon.oneblock.game.OneBlockActions;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions;
import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.game.OneBlockPipeline;
import com.aether.sky.addon.oneblock.pack.OneBlockPackLoader;
import com.aether.sky.addon.oneblock.runtime.OneBlockCommands;
import com.aether.sky.addon.oneblock.runtime.OneBlockPortals;
import com.aether.sky.addon.oneblock.runtime.OneBlockProgress;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions.Action;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions.Choice;
import com.aether.sky.addon.oneblock.game.OneBlockGame.Role;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.ContainerStageEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.UUID;

import static com.aether.sky.addon.oneblock.game.OneBlockGame.Role.*;
import static com.aether.sky.addon.oneblock.game.OneBlockGame.Stat.*;
import static org.junit.jupiter.api.Assertions.*;

final class OneBlockCareerTest {
    private static OneBlockGame game(String preset, long seed) {
        return new OneBlockGame(new UUID(10, seed), new UUID(20, seed), OneBlockExamples.forPreset(preset), new OneBlockGame.Account());
    }

    private static boolean decide(OneBlockGame j, Action action, int count, long value, Role role) {
        return OneBlockDecisions.apply(j, new Choice(action, count, value, role));
    }

    private static boolean act(OneBlockGame j, String command, Role role) {
        var request = OneBlockCommands.parse(OneBlockExamples.FULL, ("use " + command).split(" "), role);
        assertNotNull(request, command);
        return OneBlockDecisions.apply(j, request);
    }

    private static void mine(OneBlockGame j, Role role, long count) {
        for (long k = 0; k < count; k++) OneBlockPipeline.mine(j, role);
    }

    @Test
    void openingUsesRealPackAndStageLocalBarrelsEvenWhenNetherInterleaves(@TempDir Path dir) {
        var pack = new OneBlockPackLoader(dir, path -> getClass().getResourceAsStream("/" + path), null,
                () -> "default:full_challenge", () -> {});
        var route = pack.get().route;
        var j = game("full_challenge", 90);
        for (int n = 1; n <= 400; n++) {
            var phase = route.phase(OneBlockRoutes.index(j, OVERWORLD, n - 1));
            int local = OneBlockRoutes.local(j, OVERWORLD, n - 1);
            var primary = OneBlockProgress.selectPrimaryEntry(j.island, j.player, local, phase, c -> true);
            if (n == 25 || n == 374) {
                assertInstanceOf(ContainerStageEntry.class, primary);
                assertEquals(n == 25 ? 25 : 224, local);
            }
            if (n == 150) mine(j, NETHER, 400);
            OneBlockPipeline.mine(j, OVERWORLD);
        }
        assertEquals(400, j.get(OW));
        assertEquals(800, j.get(LIFETIME));
        assertTrue(j.rules.supplies.reserves[0].check(j, 374, false));
        assertFalse(j.rules.supplies.reserves[0].check(j, 374, false));
        assertTrue(j.value("event.star__star") > 0);
        assertTrue(decide(j, Action.PATH, 2, 0, OVERWORLD));
        int first = OneBlockRoutes.index(j, OVERWORLD, 400);
        assertEquals(OneBlockRoutes.candidate(j, 1), first);
        mine(j, OVERWORLD, 250);
        assertNotEquals(first, OneBlockRoutes.index(j, OVERWORLD, 650));
        assertFalse(decide(j, Action.PATH, 1, 0, OVERWORLD));
        mine(j, OVERWORLD, 649);
        assertTrue(j.get(PROGRESS) >= 1600);
        assertFalse(j.ready());
        OneBlockPipeline.mine(j, OVERWORLD);
        assertTrue(j.ready());
        assertTrue(decide(j, Action.REBIRTH, 2, 0, OVERWORLD));
        assertEquals(first, OneBlockRoutes.index(j, OVERWORLD, 0));
        var prior = game("full_challenge", 1);
        assertFalse(prior.rules.supplies.reserves[0].check(prior, 25, true));
        assertFalse(prior.rules.supplies.reserves[0].check(prior, 178, true));
        assertFalse(prior.rules.supplies.reserves[0].check(prior, 374, false));
    }

    @Test
    void careerFromFreshAccountThroughTwentyUsesOnlyEarnedItems(org.junit.jupiter.api.TestReporter report) {
        int[] opened = new int[7];
        long[] physical = new long[32];
        int maxed = 0;
        int lastUpgrade = 10;
        for (int seed = 0; seed < physical.length; seed++) {
            var j = game("full_challenge", 42 + seed);
            play(j, 10, opened);
            physical[seed] = j.get(LIFETIME);
            if (j.value("upgrade.gear__sets") == 4 && j.value("upgrade.core__core_altar") == 20) maxed++;
            else {
                while (j.rank() <= 15 && (j.value("upgrade.gear__sets") < 4 || j.value("upgrade.core__core_altar") < 20)) {
                    play(j, j.rank(), opened);
                }
                lastUpgrade = Math.max(lastUpgrade, j.rank() - 1);
                assertEquals(4, j.value("upgrade.gear__sets"));
                assertEquals(20, j.value("upgrade.core__core_altar"));
            }
        }
        java.util.Arrays.sort(physical);
        report.publishEntry("CareerProbe", java.util.Arrays.toString(opened) + " R10 physical "
                + physical[0] + "/" + physical[16] + "/" + physical[31] + " T4+20 " + maxed + " last R" + lastUpgrade);
        var j = game("full_challenge", 42);
        play(j, 20, new int[7]);
        assertEquals(4, j.value("upgrade.gear__sets"));
        assertEquals(20, j.value("upgrade.core__core_altar"));
        assertTrue(act(j, "collections wish_sunrise 1", END));
        assertTrue(act(j, "collections forge_sunrise 1", END));
        assertEquals(1, j.value("asset.collections__sunrise"));
    }

    private static void play(OneBlockGame j, int last, int[] opened) {
        assertFalse(j.mineable(END));
        assertThrows(IllegalStateException.class, () -> OneBlockPipeline.mine(j, END));
        boolean portal = j.rank() > 6;
        boolean fresh = j.rank() == 0;
        int dungeons = 0;
        int realms = 0;
        for (int rank = j.rank(); rank <= last; rank++) {
            assertEquals(rank, j.rank());
            if (rank >= 8) assertTrue(act(j, "heat set 4", OVERWORLD));
            if (rank >= 3) assertTrue(act(j, "boon force 1", OVERWORLD));
            while (j.get(OW) < j.overworld()) OneBlockPipeline.mine(j, OVERWORLD);
            if (rank >= 2) assertFalse(j.ready());
            while (j.get(NE) < j.nether()) OneBlockPipeline.mine(j, NETHER);
            assertTrue(j.value("event.portal__fragments.pass") <= j.rules.guarantees.cap(j, 0));
            if (rank >= 4) realms += realms(j, portal);
            if (!portal && j.value("asset.default__0_portal_frame_bound") + j.value("asset.default__0_portal_frame_tradable") >= 48) {
                portal = decide(j, Action.CONTRIBUTE, 48, 0, OVERWORLD);
                assertTrue(portal && rank >= 3 && rank <= 6);
                opened[rank]++;
            }
            if (rank >= 6) assertTrue(portal);
            if (portal) dungeons += trials(j);
            while (!j.ready()) OneBlockPipeline.mine(j, OVERWORLD);
            assertEquals(j.acts(), j.get(DUE));
            assertTrue(decide(j, Action.CLAIM, 0, 0, OVERWORLD));
            assertFalse(decide(j, Action.CLAIM, 0, 0, OVERWORLD));
            upgrade(j);
            assertEquals(j.get(MINTED), j.get(COINS) + j.get(SPENT) + j.get(TAXED));
            if (rank < 10) assertEquals(0, j.get(TAXED));
            assertTrue(decide(j, Action.REBIRTH, 1, 0, OVERWORLD));
            assertFalse(decide(j, Action.REBIRTH, 1, 0, OVERWORLD));
        }
        assertTrue(j.get(TAXED) > 0);
        assertTrue(j.get(LIFETIME) > 100000);
        if (fresh) assertTrue(realms > 20 && dungeons > 10);
    }

    private static int realms(OneBlockGame j, boolean portal) {
        int completed = 0;
        for (Role role : Role.values()) {
            if (role == END && !portal) continue;
            String id = java.util.List.of("grove", "fissure", "vault").get(role.ordinal());
            for (int i = 0; i < 3; i++) {
                if (!act(j, "realms " + id + (j.rank() >= 7 ? " 1" : " 0"), role)) break;
                assertFalse(act(j, "realms " + id + " 0", role));
                long physical = j.get(LIFETIME);
                mine(j, role, 96);
                assertEquals(physical + 96, j.get(LIFETIME));
                assertEquals(0, j.get(LEFT));
                assertFalse(j.mineable(END));
                completed++;
            }
        }
        return completed;
    }

    private static int trials(OneBlockGame j) {
        int completed = 0;
        for (int tier = 1; tier <= 3; tier++) {
            if (!act(j, "dungeons " + java.util.List.of("ruin", "fort", "throne").get(tier - 1) + " 0", END)) continue;
            long before = j.get(LIFETIME);
            long progress = j.get(PROGRESS);
            assertFalse(j.mineable(END));
            for (int wave = 1; wave <= tier + 2; wave++) {
                assertTrue(decide(j, Action.WAVE, wave, 0, END));
                assertFalse(decide(j, Action.WAVE, wave, 0, END));
            }
            assertEquals(before, j.get(LIFETIME));
            assertEquals(progress + 520, j.get(PROGRESS));
            completed++;
        }
        return completed;
    }

    private static void upgrade(OneBlockGame j) {
        for (int i = 0; i < 3; i++) act(j, "talent raise", OVERWORLD);
        act(j, "gear craft", OVERWORLD);
        for (int i = 0; i < 100; i++) {
            if (!act(j, "core raise", OVERWORLD)) break;
        }
    }

    @Test
    void closedPresetsAndIndependentNetherGate() {
        var vanilla = game("vanilla", 5);
        mine(vanilla, OVERWORLD, 8100);
        assertFalse(vanilla.ready());
        assertFalse(vanilla.mineable(NETHER));
        assertEquals(0, vanilla.get(MINTED));
        var loop = game("skyblock_loop", 9);
        for (int r = 0; r <= 10; r++) {
            while (loop.get(PROGRESS) < loop.required()) OneBlockPipeline.mine(loop, OVERWORLD);
            if (r >= 2) {
                assertFalse(loop.ready());
                while (loop.get(NE) < loop.nether()) OneBlockPipeline.mine(loop, NETHER);
            }
            assertTrue(decide(loop, Action.REBIRTH, 1, 0, OVERWORLD));
            upgrade(loop);
        }
        assertEquals(2, loop.value("upgrade.gear__sets"));
        assertEquals(0, loop.value("upgrade.core__core_altar") + loop.value("event.portal__fragments.earned") + loop.value("asset.default__0_ticket"));
        assertFalse(act(loop, "overclock set 1 10", OVERWORLD));
    }

    @Test
    void budgetBoundariesAndPityDoNotSpendFutureRewards() {
        var j = game("full_challenge", 3);
        j.set(RANK, 7);
        j.resetCycle();
        j.write(j.rules.symbols.slot("state.fever__fever"), 1);
        long cost = j.rules.mechanics.modes.get("overclock__overclock").price(j, 3, true);
        j.set(COINS, cost);
        assertTrue(act(j, "overclock burst 3 " + (cost - 1), OVERWORLD));
        j.rules.mechanics.charge(j);
        assertEquals(0, j.value("state.overclock__overclock"));
        assertEquals(cost, j.get(COINS));
        assertTrue(act(j, "overclock burst 3 " + cost, OVERWORLD));
        j.set(COINS, cost - 1);
        j.rules.mechanics.charge(j);
        assertEquals(0, j.value("state.overclock__overclock"));
        j.set(COINS, cost);
        assertTrue(act(j, "overclock burst 3 " + cost, OVERWORLD));
        j.write(j.rules.symbols.slot("event.realms__keys.pity"), 879);
        j.write(j.rules.symbols.slot("event.dungeons__tickets.pity"), 2599);
        j.write(j.rules.symbols.slot("event.greedy__greedy.pity"), 519);
        j.write(j.rules.symbols.slot("event.lucky__lucky.pity"), 219);
        OneBlockPipeline.mine(j, OVERWORLD);
        assertEquals(cost, j.get(SPENT));
        assertEquals(0, j.value("state.overclock__overclock.burst"));
        assertEquals(1, j.value("event.greedy__greedy.pool"));
        assertEquals(1, j.value("asset.default__0_key") + j.value("asset.default__0_end_key"));
        assertEquals(1, j.value("asset.default__0_ticket") + j.value("asset.default__0_citadel") + j.value("asset.default__0_final_ticket"));
        assertEquals(1, j.get(LIFETIME));
        assertTrue(j.get(PROGRESS) > 32);
        j.set(COINS, 0);
        assertFalse(act(j, "buff buy 1", OVERWORLD));
        assertFalse(act(j, "greedy bet", OVERWORLD));
        assertEquals(1, j.value("event.greedy__greedy.pool"));
    }

    @Test
    void realmOnlyDiscountsItsOwnWorldAndFinishedActsStopAutomaticCoinRolls() {
        var j = game("full_challenge", 48);
        j.set(RANK, 7);
        j.resetCycle();
        j.write(j.rules.symbols.slot("asset.default__0_end_key"), 1);
        j.set(COINS, 5000);
        assertTrue(act(j, "realms vault 1", END));
        var window = j.rules.mechanics.modes.get("overclock__overclock").window();
        j.frame.role = OVERWORLD;
        assertFalse(window.test(j.frame));
        assertEquals(1f, OneBlockPipeline.speed(j, OVERWORLD));
        j.frame.role = END;
        assertTrue(window.test(j.frame));
        assertTrue(OneBlockPipeline.speed(j, END) > 1f);
        j.set(PROGRESS, j.required());
        OneBlockPipeline.advanceActs(j);
        assertTrue(decide(j, Action.CLAIM, 0, 0, OVERWORLD));
        long balance = j.get(COINS);
        j.write(j.rules.symbols.slot("event.lucky__lucky.pity"), 219);
        j.write(j.rules.symbols.slot("event.greedy__greedy.pity"), 519);
        j.write(j.rules.symbols.slot("event.dungeons__tickets.pity"), 2599);
        mine(j, NETHER, 1000);
        assertEquals(96, j.get(LEFT));
        assertEquals(balance, j.get(COINS));
        assertEquals(0, j.value("event.greedy__greedy.pool"));
        assertTrue(j.value("asset.dungeons__tickets_obtained") > 0);
    }

    @Test
    void portalSoloFloorRespectsCapAndDoesNotIssueReplacementAfterSale() {
        for (int i = 0; i < 100; i++) {
            var j = game("full_challenge", i);
            for (int rank = 3; rank <= 6; rank++) {
                j.set(RANK, rank);
                j.resetCycle();
                j.set(NE, j.nether() - 1);
                OneBlockPipeline.mine(j, NETHER);
                assertTrue(j.value("event.portal__fragments.pass") <= j.rules.guarantees.cap(j, 0));
                assertTrue(j.value("event.portal__fragments.pass") < 48);
                j.write(j.rules.symbols.slot("asset.default__0_portal_frame_tradable"), 0);
            }
            assertTrue(j.value("event.portal__fragments.earned") >= 48);
            assertTrue(j.value("asset.default__0_portal_frame_bound") <= j.value("event.portal__fragments.earned"));
        }
    }

    private java.util.Set<String> languageKeys(String lang) throws Exception {
        try (var stream = getClass().getResourceAsStream("/lang/" + lang + "/messages.yml")) {
            assertNotNull(stream);
            String yaml = new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            return com.aether.core.config.YamlLoader.parseString(yaml).section("oneblock").keys();
        }
    }

    @Test
    void bothLanguagesExposePricedChoicesAndCorePity() throws Exception {
        var keys = languageKeys("zh_cn");
        assertEquals(keys, languageKeys("en_us"));
        assertTrue(keys.containsAll(java.util.List.of("confirm", "gate", "trial", "books", "summary", "help")));
        var j = game("full_challenge", 5);
        j.set(RANK, 9);
        j.resetCycle();
        j.write(j.rules.symbols.slot("upgrade.core__core_altar"), 19);
        j.write(j.rules.symbols.slot("upgrade.core__core_altar.pity"), 10000);
        j.write(j.rules.symbols.slot("asset.default__0_stones"), 58);
        j.set(COINS, j.value("asset.default__0_stones") * 240);
        var core = j.rules.mechanics.upgrades.get("core__core_altar");
        assertEquals(1, core.chance(core.context(j)));
        assertTrue(act(j, "core raise", OVERWORLD));
        assertEquals(20, j.value("upgrade.core__core_altar"));
        assertEquals(0, j.get(COINS) + j.value("asset.default__0_stones") + j.value("upgrade.core__core_altar.pity"));
        assertFalse(act(j, "core raise", OVERWORLD));
    }

    @Test
    void publicCommandsCannotForgeInternalEvents() {
        assertNull(OneBlockCommands.parse(OneBlockExamples.FULL, new String[]{"use", "overclock", "set", "65", "100"}, END));
        assertFalse(OneBlockActions.allowed(game("full_challenge", 3),
                OneBlockCommands.parse(OneBlockExamples.FULL, new String[]{"use", "overclock", "set", "4", "100"}, END)));
        assertNull(OneBlockCommands.parse(OneBlockExamples.FULL, new String[]{"use", "overclock", "burst", "-1", "100"}, END));
        assertNotNull(OneBlockCommands.parse(OneBlockExamples.FULL, new String[]{"use", "overclock", "set", "3", "100"}, END));
        for (String legacy : new String[]{"mode", "modifier", "recipe", "gamble", "realm", "dungeon", "burst"}) {
            assertNull(OneBlockCommands.parse(OneBlockExamples.FULL, new String[]{"act", legacy, "overclock", "1", "100"}, END));
        }
        assertTrue(OneBlockExamples.FULL.commands.contains("preview"));
        assertFalse(OneBlockExamples.FULL.commands.contains("holo"));
        for (String internal : new String[]{"paid", "wave", "badge", "open"}) {
            assertNull(OneBlockCommands.parse(OneBlockExamples.FULL, new String[]{internal, "1"}, END));
        }
        int frames = 0;
        for (int x = -2; x <= 2; x++) {
            for (int z = -2; z <= 2; z++) {
                if (OneBlockPortals.face(x, z) != null) frames++;
            }
        }
        assertEquals(12, frames);
    }

    @Test
    void settingsGuardKeepsStealthReserveReachableOnReload(@TempDir Path dir) throws Exception {
        var pack = new OneBlockPackLoader(dir, path -> getClass().getResourceAsStream("/" + path), null,
                () -> "default:full_challenge", () -> {});
        var before = pack.get();
        Path file = dir.resolve("packs/default/phases/vanilla/overworld/02_mineshaft.yml");
        java.nio.file.Files.writeString(file, java.nio.file.Files.readString(file).replace("every: 28", "every: 29"));
        assertThrows(IllegalArgumentException.class, pack::prepareReload);
        assertSame(before, pack.get());
    }

    @Test
    void stalledTrialCanBeForfeitedWithoutAwardsOrRefund() {
        var j = game("full_challenge", 18);
        j.set(RANK, 7);
        j.resetCycle();
        j.write(j.rules.symbols.slot("asset.default__0_ticket"), 1);
        j.set(COINS, 16000);
        j.set(OW, j.overworld());
        j.set(NE, j.nether());
        j.set(PROGRESS, j.required());
        assertTrue(act(j, "dungeons ruin 1", END));
        assertFalse(j.ready());
        assertTrue(decide(j, Action.ABANDON, 0, 0, OVERWORLD));
        assertFalse(decide(j, Action.WAVE, 1, 0, END));
        assertFalse(decide(j, Action.ABANDON, 0, 0, END));
        assertEquals(0, j.value("asset.default__0_ticket") + j.get(COINS) + j.get(CLEARS) + j.get(CATALYST));
        assertTrue(j.ready());
    }

    @Test
    void smallRewardsCarryFractionsAndChargedPowersAreDeniedWithoutFunds() {
        var j = game("full_challenge", 8);
        j.set(RANK, 10);
        j.resetCycle();
        for (int n = 0; n < 100; n++) j.income(1);
        assertEquals(96, j.get(COINS));
        assertEquals(4, j.get(TAXED));
        j.write(j.rules.symbols.slot("asset.default__0_key"), 1);
        j.write(j.rules.symbols.slot("asset.default__0_stones"), 4);
        j.write(j.rules.symbols.slot("asset.default__0_ticket"), 1);
        assertFalse(act(j, "realms grove 1", OVERWORLD));
        assertFalse(act(j, "core raise", OVERWORLD));
        assertFalse(act(j, "dungeons ruin 1", END));
        assertEquals(1, j.value("asset.default__0_key"));
        assertEquals(1, j.value("asset.default__0_ticket"));
        assertEquals(4, j.value("asset.default__0_stones"));
        assertEquals(96, j.get(COINS));
    }
}
