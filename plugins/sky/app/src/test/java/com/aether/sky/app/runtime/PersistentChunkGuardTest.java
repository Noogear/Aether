package com.aether.sky.app.runtime;

import com.aether.sky.api.Island;
import org.junit.jupiter.api.Test;

import java.util.BitSet;

import static org.junit.jupiter.api.Assertions.*;

final class PersistentChunkGuardTest {
    @Test void expansionVisitsEachNewChunkOnceIncludingOddToEvenAndNegativeCoordinates() {
        for (int size = 1; size <= 32; size++) {
            var area = new Island.Area(-2, -3, 32, size, 32, 80);
            for (int prev = 0; prev < size; prev++) {
                var scan = new PersistentChunkGuard.Scan(size, prev);
                var seen = new BitSet();
                var old = prev == 0 ? null : area.resize(prev);
                for (int i = 0; i < scan.count(); i++) {
                    int pos = scan.cell(i);
                    assertTrue(pos >= 0 && pos < size * size);
                    assertFalse(seen.get(pos));
                    seen.set(pos);
                    if (old != null) assertFalse(old.containsChunk(area.minChunkX() + pos % size, area.minChunkZ() + pos / size));
                }
                assertEquals(size * size - prev * prev, seen.cardinality());
            }
        }
    }
}
