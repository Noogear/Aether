package com.aether.sky.app.storage;

import com.aether.sky.api.IslandSpot;
import org.junit.jupiter.api.Test;

import java.io.UncheckedIOException;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class IslandSpotCodecTest {
    @Test
    void validEmptyHomesAreDistinctFromATruncatedIndex() {
        var decoded = new HashMap<String, IslandSpot>();
        IslandSpotCodec.decodeHomes(IslandSpotCodec.encodeHomes(Map.of()), decoded);
        assertEquals(Map.of(), decoded);
        assertThrows(UncheckedIOException.class, () -> IslandSpotCodec.decodeHomes(new byte[0], decoded));
        var spot = new IslandSpot("sky_nether", -14, 70, 7.5, 90, 0);
        var homes = Map.of("main", spot);
        IslandSpotCodec.decodeHomes(IslandSpotCodec.encodeHomes(homes), decoded);
        assertEquals(homes, decoded);
    }
}
