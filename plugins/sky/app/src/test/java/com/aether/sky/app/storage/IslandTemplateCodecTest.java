package com.aether.sky.app.storage;

import com.aether.sky.app.island.PermissionTemplate;
import com.aether.sky.domain.TriStateBitSet;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

import static com.aether.sky.domain.TriStateBitSet.EMPTY;
import static com.aether.sky.domain.TriStateBitSet.Value.ALLOW;
import static com.aether.sky.domain.TriStateBitSet.Value.DENY;
import static org.junit.jupiter.api.Assertions.*;

final class IslandTemplateCodecTest {
    @Test void deterministicSparseLayersKeepEmptyDistinctFromAbsentAtCapacity() {
        var values = new LinkedHashMap<String, PermissionTemplate>();
        for (int n = 0; n < PermissionTemplate.MAX_COUNT; n++) {
            String id = "模板" + n;
            values.put(id, new PermissionTemplate(id, n + 1, EMPTY.with(32, ALLOW), Map.of("z", EMPTY)));
        }
        values.put("模板0", new PermissionTemplate("自定义", 999, EMPTY, Map.of("a", EMPTY.with(65535, DENY))));
        byte[] bytes = IslandTemplateCodec.encode(values);
        assertArrayEquals(bytes, IslandTemplateCodec.encode(values.reversed()));
        assertEquals(values, IslandTemplateCodec.decode(bytes));
        values.put("overflow", values.get("模板0"));
        assertThrows(IllegalArgumentException.class, () -> IslandTemplateCodec.encode(values));
    }

    @Test void malformedDictionaryOrLayerCannotProduceAuthorizationInputs() {
        var template = new PermissionTemplate("a", 1, EMPTY, Map.of("x", EMPTY, "y", EMPTY.with(0, DENY)));
        byte[] bytes = IslandTemplateCodec.encode(Map.of("a", template));
        for (int len = 0; len < bytes.length; len++) {
            byte[] shortInput = Arrays.copyOf(bytes, len);
            assertThrows(IllegalArgumentException.class, () -> IslandTemplateCodec.decode(shortInput));
        }
        assertThrows(IllegalArgumentException.class, () -> IslandTemplateCodec.decode(Arrays.copyOf(bytes, bytes.length + 1)));
        var duplicateWorld = bytes.clone();
        duplicateWorld[6] = duplicateWorld[4];
        assertThrows(IllegalArgumentException.class, () -> IslandTemplateCodec.decode(duplicateWorld));
        bytes[bytes.length - 1] = 3;
        assertThrows(IllegalArgumentException.class, () -> IslandTemplateCodec.decode(bytes));
        assertThrows(IllegalArgumentException.class, () -> IslandTemplateCodec.decode(new byte[]{2, 0, 0, 0}));
        assertThrows(IllegalArgumentException.class, () -> IslandTemplateCodec.decode(new byte[]{1, 0, 0, (byte) 129}));
    }

    @Test void duplicateIdsAndOversizedBitSetsAreRejected() {
        var a = new PermissionTemplate("a", 1, EMPTY, Map.of());
        var b = new PermissionTemplate("b", 1, EMPTY, Map.of());
        var duplicate = IslandTemplateCodec.encode(Map.of("a", a, "b", b));
        duplicate[12] = 'a';
        assertThrows(IllegalArgumentException.class, () -> IslandTemplateCodec.decode(duplicate));
        assertThrows(IllegalArgumentException.class, () -> TriStateBitSet.decode(new byte[16392]));
        assertThrows(IllegalArgumentException.class, () -> TriStateBitSet.decode(new byte[7]));
        assertArrayEquals(new byte[]{0, 0, 0, 0, 0, 0, 0, 1}, EMPTY.with(0, ALLOW).encode());
    }
}
