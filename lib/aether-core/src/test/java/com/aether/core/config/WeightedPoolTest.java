package com.aether.core.config;

import org.junit.jupiter.api.Test;

import java.util.function.Predicate;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

final class WeightedPoolTest {
    private record Row(int index, double weight) implements WeightedPool.Entry<Integer> {
        @Override public boolean eligible(Predicate<Integer> test) { return test.test(index); }
    }

    @Test
    void filtersExactlyOnceAcrossMachineWordsAndAllowsRepeatsOnlyAfterExhaustion() {
        for (int size : new int[]{2, 64, 65, 129}) {
            var entries = IntStream.range(0, size).mapToObj(i -> new Row(i, i == 0 ? 1 : 3)).toList();
            var seen = new int[size];
            var used = new boolean[size];
            Predicate<Integer> test = i -> {
                seen[i]++;
                return i == 0 || i == size - 1;
            };
            assertEquals(0, WeightedPool.filteredIndex(entries, 0.25, used, test));
            for (int count : seen) assertEquals(1, count);
            assertEquals(size - 1, WeightedPool.filteredIndex(entries, 0, used, test));
            assertEquals(0, WeightedPool.filteredIndex(entries, 0, used, test));
            assertEquals(size - 1, WeightedPool.filteredIndex(entries, 0.5, used, test));
            assertTrue(used[0] && used[size - 1]);
            assertEquals(-1, WeightedPool.filteredIndex(entries, 0, used, ignored -> false));
        }
        assertEquals(0, WeightedPool.index(new double[]{1, 4}, 1));
        assertEquals(1, WeightedPool.index(new double[]{1, 4}, Math.nextUp(1d)));
    }
}
