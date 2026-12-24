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

    @Test void accessTimeAndLiteralSearch() {
        var id = UUID.randomUUID();
        var gate = new Warp.Access("", Warp.Access.parse(id.toString()), 100);
        assertFalse(gate.open(id, 99));
        assertTrue(gate.open(id, 100));
        assertFalse(gate.open(UUID.randomUUID(), 101));
        assertEquals(gate.allowed(), Warp.Access.parse(gate.encode()));
        var listing = new Warp.Listing("SKY.*", "Island", 1);
        assertTrue(listing.matches(QueryFilterState.EMPTY.withQuery("sky.*")));
        assertTrue(listing.matches(QueryFilterState.EMPTY.withCategory("ISLAND")));
        assertFalse(listing.matches(QueryFilterState.EMPTY.withCategory("land")));
        assertThrows(IllegalStateException.class, () -> new Warp.Listing("a", "b", -1));
    }
}
