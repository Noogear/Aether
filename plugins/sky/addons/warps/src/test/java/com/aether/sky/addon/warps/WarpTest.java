package com.aether.sky.addon.warps;

import com.aether.core.config.YamlLoader;
import com.aether.engine.ui.view.core.QueryFilterState;
import com.aether.engine.ui.view.dialog.DialogTemplate;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class WarpTest {
    @Test void oldEditsAreRejectedButVisitsDoNotInvalidateTheForm() {
        var spot = new IslandSpot("world", 0, 0, 0, 0, 0);
        var warp = new Warp(UUID.randomUUID(), UUID.randomUUID(), spot, new Warp.Listing("a", "b", 1),
                Warp.Access.PUBLIC, 0, 7, 0, 12345L);
        assertThrows(IllegalStateException.class, () -> warp.move(spot).checkRevision("7"));
        assertThrows(IllegalStateException.class, () -> warp.promote(100).checkRevision("7"));
        assertThrows(IllegalStateException.class, () -> warp.checkRevision(null));
        warp.visited().checkRevision("7");
        assertEquals(12345L, warp.move(spot).createdAtMs());
        assertEquals(12345L, warp.promote(100).createdAtMs());
        assertEquals(12345L, warp.visited().createdAtMs());
    }

    @Test void travelQuoteBindsMemberExemptionOwnerAndRevision() {
        var id = UUID.randomUUID();
        var owner = UUID.randomUUID();
        var bounds = new com.aether.sky.api.Island.Area(0, 0, 32, 3, 31, 80);
        var island = new com.aether.sky.api.Island(id, owner, "one", bounds, "base", 1);
        var transferred = new com.aether.sky.api.Island(id, UUID.randomUUID(), "one", bounds, "base", 2);
        var warp = new Warp(UUID.randomUUID(), id, new IslandSpot("world", 0, 0, 0, 0, 0), new Warp.Listing("a", "b", 9),
                Warp.Access.PUBLIC, 0, 7, 0);
        var coin = com.aether.gameplay.economy.CurrencyId.COINS;
        var policy = new WarpConfig.VisitFee(true, 500, true, 4);
        var quote = new WarpTravel.Offer(UUID.randomUUID(), warp.id(), warp.revision(), owner, true, coin, 0, policy);
        assertTrue(quote.matches(warp.visited(), island, true, coin, policy));
        assertFalse(quote.matches(warp, transferred, true, coin, policy));
        assertFalse(quote.matches(warp, island, false, coin, policy));
        assertFalse(quote.matches(warp, island, true, coin, new WarpConfig.VisitFee(true, 500, true, 5)));
        assertFalse(quote.matches(warp, island, true, coin, new WarpConfig.VisitFee(true, 500, false, 4)));
        assertFalse(quote.matches(warp.promote(9), island, true, coin, policy));
    }

    @Test void accessTimeAndLiteralSearch() {
        var id = UUID.randomUUID();
        var gate = new Warp.Access("", Warp.Access.parse(id.toString()), 100, true, true, false);
        assertFalse(gate.open(id, 99));
        assertTrue(gate.open(id, 100));
        assertFalse(gate.open(UUID.randomUUID(), 101));
        assertEquals(gate.allowed(), Warp.Access.parse(gate.encode()));
        var listing = new Warp.Listing("SKY.*", "Island", 1);
        assertTrue(listing.matches(QueryFilterState.EMPTY.withQuery("sky.*"), "General"));
        assertTrue(listing.matches(QueryFilterState.EMPTY.withCategory("ISLAND"), "General"));
        assertFalse(listing.matches(QueryFilterState.EMPTY.withCategory("land"), "General"));
        assertThrows(IllegalStateException.class, () -> new Warp.Listing("a", "b", -1));
    }

    @Test
    void defaultCategoryIsResolvedForEachViewerAndCustomNamesStayLiteral() {
        var listing = new Warp.Listing("Mine", "", 0);
        var general = QueryFilterState.EMPTY.withCategory("general");
        assertEquals("", listing.category());
        assertEquals("普通", listing.category("普通"));
        assertTrue(listing.matches(general, "General"));
        assertFalse(listing.matches(general, "普通"));
        assertTrue(listing.matches(QueryFilterState.EMPTY.withQuery("ner"), "General"));
        assertTrue(listing.matches(QueryFilterState.EMPTY.withQuery("mine general"), "General"));
        assertTrue(new Warp.Listing("Mine", "General", 0).matches(general, "普通"));
    }

    @Test void visitCountersAreScopedAndPasswordsFollowTheSessionAndHash() {
        var actor = UUID.randomUUID();
        var warp = UUID.randomUUID();
        try (var store = new com.aether.gameplay.cooldown.CooldownStore(3)) {
            var visits = store.timer("sky:warp_visit");
            assertFalse(WarpTravel.countVisit(visits, actor, warp, true, 30));
            assertTrue(WarpTravel.countVisit(visits, actor, warp, false, 30));
            assertFalse(WarpTravel.countVisit(visits, actor, warp, false, 30));
            assertTrue(WarpTravel.countVisit(visits, actor, UUID.randomUUID(), false, 30));
            assertTrue(WarpTravel.countVisit(visits, UUID.randomUUID(), warp, false, 30));
            assertFalse(WarpTravel.countVisit(visits, UUID.randomUUID(), warp, false, 30));
            assertTrue(WarpTravel.countVisit(visits, actor, warp, false, 0));
        }
        var passwords = new WarpTravel.Passwords();
        passwords.remember(warp, "first");
        assertTrue(passwords.valid(warp, "first"));
        assertFalse(passwords.valid(warp, "second"));
        assertFalse(passwords.valid(actor, "first"));
        assertFalse(new WarpTravel.Passwords().valid(warp, "first"));
    }

    @Test void shippedSettingsRoundTripAndInvalidCategoriesAndTiersAreRejected() {
        var root = YamlLoader.loadFile(Path.of("src/main/resources/config.yml"));
        var cfg = WarpConfig.CODEC.decodeOrThrow(root);
        assertEquals(30, cfg.visitCooldownMinutes());
        assertEquals(WarpConfig.Shortcut.DEFAULT, cfg.shortcut());
        assertEquals(WarpConfig.Signs.DEFAULT, cfg.signs());
        assertEquals("shop", cfg.directory().category("SHOP"));
        assertEquals(Material.EMERALD, cfg.directory().categories().get("shop"));
        assertTrue(cfg.directory().blacklist().contains(Material.BARRIER));
        assertThrows(SkyProblem.class, () -> cfg.directory().category("missing"));
        assertEquals(WarpConfig.VisitFee.DEFAULT, cfg.visit());
        assertEquals(3, cfg.sponsor().slots());
        assertTrue(cfg.sponsor().deduplicate());
        assertEquals(168, cfg.sponsor().tier("Week").hours());
        var day = cfg.sponsor().tier("day");
        assertThrows(IllegalArgumentException.class, () -> new WarpConfig.Sponsor(1, 24, true, List.of(day, day)));
        assertThrows(IllegalArgumentException.class, () -> new WarpConfig.Sponsor(1, 23, true, List.of(day)));
        assertThrows(IllegalArgumentException.class, () -> new WarpConfig.Shortcut(true, "pw", List.of("pw")));
        assertThrows(IllegalArgumentException.class, () -> new WarpConfig.Directory(true, 2, true, true, 2, 1, 100,
                Map.of("shop", Material.BARRIER), Set.of(Material.BARRIER)));
    }

    @Test void publicWhitelistAndPermanentLockAreIndependentFromTheirContents() {
        var guest = UUID.randomUUID();
        var other = UUID.randomUUID();
        var empty = Warp.Access.PUBLIC.gate(true);
        assertFalse(empty.open(guest, 1));
        var gate = empty.allow(guest, true);
        assertTrue(gate.open(guest, 1));
        assertFalse(gate.open(other, 1));
        assertFalse(gate.visible(false).open(guest, 1));
        assertTrue(gate.gate(false).open(other, 1));
        assertEquals(gate, gate.gate(false).gate(true));
        var timed = gate.lock(false, 500);
        var permanent = WarpChanges.lock(timed, "on");
        assertFalse(permanent.open(guest, 501));
        assertTrue(timed.open(guest, 501));
        assertEquals(500, permanent.lockedUntil());
        assertEquals(timed, WarpChanges.lock(permanent, "off"));
        assertTrue(WarpChanges.lock(timed, "0").open(guest, 1));
        assertThrows(SkyProblem.class, () -> WarpChanges.deadline("-1"));
        assertThrows(SkyProblem.class, () -> WarpChanges.toggle("maybe"));
    }

    @Test void descriptionSearchUsesVisibleTextAndEditsChargeOnlyTheChanges() {
        var spot = new IslandSpot("world", 0, 0, 0, 0, 0);
        var base = new Warp(UUID.randomUUID(), UUID.randomUUID(), spot, new Warp.Listing("Alpha", "", 9),
                Warp.Access.PUBLIC, 0, 1, 0);
        String desc = Warp.Listing.checkedDescription("<gold>Market</gold>", 20);
        var listing = new Warp.Listing("Beta", "shop", 11, desc, "head:player");
        assertTrue(listing.matches(QueryFilterState.EMPTY.withQuery("market"), "General"));
        assertFalse(listing.matches(QueryFilterState.EMPTY.withQuery("gold"), "General"));
        assertThrows(SkyProblem.class, () -> Warp.Listing.checkedDescription("Market", 5));
        assertThrows(SkyProblem.class, () -> Warp.Listing.checkedDescription("A\nB", 40));
        var cost = new WarpConfig.Fees(11, 7, 5, 4, 3);
        var edited = base.edit(listing, Warp.Access.PUBLIC);
        assertEquals(11L, cost.cost(null, base));
        assertEquals(18L, cost.cost(null, edited));
        assertEquals(0L, cost.cost(base, base.access(Warp.Access.PUBLIC.gate(true))));
        assertEquals(14L, cost.cost(base, edited));
        assertEquals(19L, cost.cost(base, edited.move(new IslandSpot("world", 0, 2, 0, 0, 0))));
        var policy = new WarpConfig.VisitFee(false, 10, true, 0);
        assertEquals(0, policy.price(base));
        assertThrows(SkyProblem.class, () -> policy.checked(1));
        assertThrows(SkyProblem.class, () -> new WarpConfig.VisitFee(true, 10, false, 0).price(edited));
    }

    @Test void sponsorReservationsAccountForPendingPaymentsAndReducedCapacity() {
        var sponsor = new WarpSponsors();
        var a = UUID.randomUUID();
        var b = UUID.randomUUID();
        var c = UUID.randomUUID();
        long now = System.currentTimeMillis() + 10_000;
        sponsor.reserve(a, 1, now);
        assertThrows(SkyProblem.class, () -> sponsor.reserve(a, 1, now));
        assertThrows(SkyProblem.class, () -> sponsor.reserve(b, 1, now));
        sponsor.updated(a, now + 2_100);
        assertEquals(0, sponsor.earliestWaitSeconds(b, 2, now));
        sponsor.release(a);
        sponsor.updated(b, now + 4_000);
        assertEquals(0, sponsor.earliestWaitSeconds(a, 2, now));
        assertEquals(3, sponsor.earliestWaitSeconds(c, 2, now));
        assertEquals(4, sponsor.earliestWaitSeconds(c, 1, now));
        assertEquals(0, sponsor.earliestWaitSeconds(c, 2, now + 2_100));
        assertEquals(List.of(b), sponsor.advertised(now + 2_100));
        var day = new WarpConfig.Tier("day", 24, 10);
        var cfg = new WarpConfig.Sponsor(2, 48, true, List.of(day));
        long expires = cfg.until(cfg.until(0, now, day), now, day);
        assertEquals(now + 48L * 3_600_000, expires);
        assertThrows(SkyProblem.class, () -> cfg.until(expires, now, day));
    }

    @Test void dialogActionsAndFieldsUseTheEngineCodec() {
        for (String name : List.of("waypoint", "plaza", "travel")) {
            var yaml = YamlLoader.loadFile(Path.of("src/main/resources/views/dialogs/" + name + ".yml"));
            assertEquals(name, DialogTemplate.parse(yaml).id());
        }
    }

    @Test void pageTurnsSeekWithoutRescanningAndAdsUseOnlyOneSlot() {
        var ids = java.util.stream.IntStream.range(0, 8000).mapToObj(i -> new UUID(0, i)).toList();
        var ads = List.of(ids.get(0), ids.get(28), ids.get(76));
        var probes = new java.util.concurrent.atomic.AtomicInteger();
        var index = new WarpPages(WarpPages.Order.ids(ids), ads, true, id -> {
            probes.incrementAndGet();
            return id.getLeastSignificantBits() % 4 == 0;
        });
        var expected = ids.stream().filter(id -> id.getLeastSignificantBits() % 4 == 0 && !ads.contains(id)).toList();
        assertEquals(expected.size(), index.count());
        assertEquals(ads, index.featured());
        int initial = probes.get();
        for (int offset = 0; offset < index.count(); offset += 13) {
            assertEquals(expected.subList(offset, Math.min(expected.size(), offset + 37)), index.slice(offset, 37));
        }
        assertTrue(index.slice(expected.size(), 25).isEmpty());
        assertTrue(index.slice(8, 0).isEmpty());
        assertEquals(initial, probes.get());
        var duplicates = new WarpPages(WarpPages.Order.ids(ids), ads, false, ignored -> true);
        assertEquals(ids.getFirst(), duplicates.slice(0, 1).getFirst());
        assertEquals(ids.size(), duplicates.count());
        var empty = new WarpPages(WarpPages.Order.ids(ids), List.of(), false, ignored -> false);
        assertTrue(empty.slice(0, 5).isEmpty());
    }

    @Test void exactLookupIgnoresPrivateNamesAndAllowsAccessibleSavedRestrictedDestinations() {
        var actor = UUID.randomUUID();
        var island = new Island(UUID.randomUUID(), UUID.randomUUID(), "A", new Island.Area(0, 0, 32, 3, 31, 80), "base", 1);
        var sky = (SkyService) Proxy.newProxyInstance(SkyService.class.getClassLoader(), new Class<?>[]{SkyService.class},
                (p, method, args) -> switch (method.getName()) {
                    case "island" -> island;
                    case "banned", "locked" -> false;
                    default -> throw new AssertionError(method.getName());
                });
        var policy = new WarpConfig.Directory(true, 0, true, false, 5, 10, 100, Map.of(), Set.of());
        var warp = new Warp(UUID.randomUUID(), island.id(), new IslandSpot("island", 0, 0, 0, 0, 0),
                new Warp.Listing("Cafe", "", 0), Warp.Access.PUBLIC.password("secret"), 0, 1, 0);
        var hidden = new Warp(UUID.randomUUID(), UUID.randomUUID(), warp.spot(), warp.listing(),
                Warp.Access.PUBLIC.visible(false), 0, 1, 0);
        assertFalse(warp.discoverable(sky, policy, actor, null, 1, false));
        assertTrue(warp.discoverable(sky, policy, actor, null, 1, true));
        assertEquals(warp, WarpCommands.unique(List.of(hidden, warp), w -> w.discoverable(sky, policy, actor, null, 1, true)));
        assertThrows(SkyProblem.class, () -> WarpCommands.unique(List.of(hidden, warp), w -> true));
        var gated = warp.access(warp.access().gate(true));
        assertFalse(gated.discoverable(sky, policy, actor, null, 1, true));
        assertTrue(gated.access(gated.access().allow(actor, true)).discoverable(sky, policy, actor, null, 1, true));
        assertFalse(gated.access(gated.access().allow(actor, true)).discoverable(sky, policy, actor, null, 1, false));
    }

    @Test void unreadableIconsUseTheDefaultAndRestrictingVisibilityEndsAnAdvertisement() {
        var rules = WarpConfig.Directory.DEFAULT;
        assertEquals(Material.ENDER_PEARL, WarpIcons.material("NOT_A_REAL_MATERIAL", rules));
        assertEquals(Material.ENDER_PEARL, WarpIcons.material("AIR", rules));
        var warp = new Warp(UUID.randomUUID(), UUID.randomUUID(), new IslandSpot("island", 0, 0, 0, 0, 0),
                new Warp.Listing("Cafe", "", 0), Warp.Access.PUBLIC, Long.MAX_VALUE, 1, 0);
        var gate = warp.access();
        for (var access : List.of(gate.visible(false), gate.lock(true, 0), gate.lock(false, Long.MAX_VALUE),
                gate.password("password"), gate.gate(true))) {
            assertEquals(0, warp.access(access).promoted());
        }
        assertEquals(Long.MAX_VALUE, warp.access(gate.allow(UUID.randomUUID(), true)).promoted());
    }
}
