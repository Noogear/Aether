package com.aether.sky.addon.warps;

import org.junit.jupiter.api.Test;
import com.aether.sky.api.IslandSpot;
import com.aether.engine.ui.view.core.QueryFilterState;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class WarpTest {
    @Test void oldEditsAreRejectedButVisitsDoNotInvalidateTheForm() {
        var spot = new IslandSpot("world", 0, 0, 0, 0, 0);
        var warp = new Warp(UUID.randomUUID(), UUID.randomUUID(), spot, new Warp.Listing("a", "b", 1),
                new Warp.Access("", java.util.Set.of(), 0), 0, 7, 0, 12345L);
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
                new Warp.Access("", java.util.Set.of(), 0), 0, 7, 0);
        var coin = com.aether.gameplay.economy.CurrencyId.COINS;
        var quote = new WarpTravel.Offer(UUID.randomUUID(), warp.id(), warp.revision(), owner, true, coin, 0, 4);
        assertTrue(quote.matches(warp.visited(), island, true, coin, 4));
        assertFalse(quote.matches(warp, transferred, true, coin, 4));
        assertFalse(quote.matches(warp, island, false, coin, 4));
        assertFalse(quote.matches(warp, island, true, coin, 5));
        assertFalse(quote.matches(warp.promote(9), island, true, coin, 4));
    }

    @Test void accessTimeAndLiteralSearch() {
        var id = UUID.randomUUID();
        var gate = new Warp.Access("", Warp.Access.parse(id.toString()), 100);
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
}
