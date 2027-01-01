package com.aether.shop.api;

import org.junit.jupiter.api.Test;

import java.util.BitSet;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class ShopViewItemsTest {
    @Test void sliderIsUsedOnlyForEvenlySpacedBatches() {
        var counts = new BitSet();
        for (int n : new int[]{3, 6, 9, 12}) counts.set(n);
        assertTrue(ShopViewItems.regular(counts, 3, 3));
        counts.set(4);
        counts.set(8);
        assertFalse(ShopViewItems.regular(counts, 3, 1));
    }

    @Test void noDeadDuplicateOrPartialStepsAndBothEndpointsAreReachable() {
        for (var amounts : List.of(List.of(1), List.of(1, 2), List.of(3, 4, 6, 8, 9, 12, 15, 16, 18, 21, 24, 27, 28, 30))) {
            var legal = new BitSet();
            amounts.forEach(legal::set);
            for (int current : amounts) {
                var steps = ShopViewItems.steps(legal, current, 10);
                assertEquals(6, steps.size());
                var targets = new HashSet<Integer>();
                for (int i = 0; i < steps.size(); i++) {
                    var params = steps.get(i).params();
                    if ("false".equals(params.string("qty.enabled"))) continue;
                    int next = Integer.parseInt(params.string("qty.target"));
                    assertTrue(legal.get(next) && targets.add(next));
                    assertTrue(i < 3 ? next < current : next > current);
                    assertEquals(Math.abs(next - current), Integer.parseInt(params.string("qty.delta")));
                    assertEquals(Boolean.toString(i == 1 || i == 4), params.string("qty.jump"));
                }
                if (current > amounts.getFirst()) assertTrue(targets.contains(amounts.getFirst()));
                if (current < amounts.getLast()) assertTrue(targets.contains(amounts.getLast()));
            }
            assertThrows(IllegalArgumentException.class, () -> ShopViewItems.steps(legal, 0, 10));
        }
    }

    @Test void multiStackJumpSetsJumpFlagAndFullStackDelta() {
        var bulk = new BitSet();
        bulk.set(1, 257);
        var steps = ShopViewItems.steps(bulk, 128, 64);
        assertEquals("64", steps.get(1).params().string("qty.target"));
        assertEquals("64", steps.get(1).params().string("qty.delta"));
        assertEquals("true", steps.get(1).params().string("qty.jump"));
        assertEquals("192", steps.get(4).params().string("qty.target"));
        assertEquals("64", steps.get(4).params().string("qty.delta"));
        assertEquals("true", steps.get(4).params().string("qty.jump"));
    }
}
