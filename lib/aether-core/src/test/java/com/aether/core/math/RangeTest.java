package com.aether.core.math;

import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlLoader;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class RangeTest {
    @Test
    void exactKeysBoundsAndScalarShorthand() {
        var codec = IntRange.codec(0, 10);
        var node = YamlLoader.parseString("a: 5\nb: {min: 1, max: 9}\nc: {min: 0.5, max: 1.5}");
        assertEquals(IntRange.fixed(5), codec.decodeOrThrow(node.node("a")));
        assertEquals(new IntRange(1, 9), codec.decodeOrThrow(node.node("b")));
        assertEquals(new FloatRange(0.5F, 1.5F), FloatRange.codec(0, 2).decodeOrThrow(node.node("c")));
        for (var bad : List.of("min: 5, max: 2", "min: 1", "min: 1, max: 11", "Min: 1, max: 9", "min: 0, max: 1, n: 3")) {
            assertThrows(IllegalArgumentException.class, () -> codec.decodeOrThrow(YamlLoader.parseString("{" + bad + "}")));
        }
        for (var good : List.of("#01feAB", "0x01FEAB")) {
            assertEquals(0x01feab, YamlCodec.HEX_RGB.decodeOrThrow(YamlLoader.parseString("c: '" + good + "'").node("c")));
        }
        assertThrows(IllegalArgumentException.class, () ->
                YamlCodec.HEX_RGB.decodeOrThrow(YamlLoader.parseString("c: '#+12345'").node("c")));
    }

    @Test
    void samplingRetainsExistingBitsAndHandlesFullWidthIntervals() {
        assertEquals(0xe220a8397b1dcdafL, SeedMath.mix(0));
        assertEquals(0.5, SeedMath.unit(Long.MIN_VALUE));
        assertEquals(4, new IntRange(1, 6).sample(3));
        assertEquals(Integer.MIN_VALUE, new IntRange(Integer.MIN_VALUE, Integer.MAX_VALUE).sample(0));
        assertEquals(0, new FloatRange(-Float.MAX_VALUE, Float.MAX_VALUE).sample(Long.MIN_VALUE));
    }
}
