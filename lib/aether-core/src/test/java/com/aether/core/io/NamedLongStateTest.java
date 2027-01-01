package com.aether.core.io;

import org.junit.jupiter.api.Test;

import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.*;

final class NamedLongStateTest {
    private static NamedLongState.Layout layout(String... names) {
        var layout = new NamedLongState.Layout();
        for (String name : names) layout.register(name);
        return layout.seal();
    }

    @Test
    void sparseWireFormatSurvivesRemovalCreditReorderAndCopy() {
        var state = new NamedLongState(0x4f423401, layout("a", "b"));
        byte[] fixture = HexFormat.of().parseHex("4f4234010201618101016202");
        state.decode(fixture);
        assertArrayEquals(fixture, state.encode());
        assertEquals(129, state.get(0));
        state.bind(layout("b"));
        state.credit("a", 7);
        var copy = new NamedLongState(0x4f423401, layout());
        copy.copy(state);
        state.credit("a", 1);
        copy.bind(layout("b", "c", "a"));
        assertEquals(2, copy.get(0));
        assertEquals(0, copy.get(1));
        assertEquals(136, copy.get(2));
        state.decode(state.encode());
        state.bind(layout("a"));
        assertEquals(137, state.get(0));
    }

    @Test
    void corruptInputCannotReplaceStateAndKeysMustRoundTrip() {
        var layout = layout("a");
        var state = new NamedLongState(1, layout);
        state.set(0, Long.MAX_VALUE);
        assertThrows(ArithmeticException.class, () -> state.credit("a", 1));
        assertThrows(IllegalStateException.class, () -> layout.register("b"));
        assertThrows(IllegalArgumentException.class, () -> layout(""));
        assertThrows(IllegalArgumentException.class, () -> state.credit("two words", 1));
        for (String suffix : new String[]{"00ff", "01016180", "01016100", "02016101016102", "0101618100", "01018001"}) {
            var bytes = HexFormat.of().parseHex("00000001" + suffix);
            assertThrows(IllegalStateException.class, () -> state.decode(bytes), suffix);
            assertEquals(Long.MAX_VALUE, state.get(0));
        }
        state.decode(state.encode());
        assertEquals(Long.MAX_VALUE, state.get(0));
    }

    @Test
    void snapshotProducesCanonicalBytesAndStaysImmutableAfterMutations() {
        var state = new NamedLongState(0x4f423401, layout("a", "b"));
        state.set(0, 129);
        state.set(1, 2);
        state.credit("legacy", 11);

        NamedLongState.Snapshot snap = state.snapshot();
        byte[] expected = state.encode();

        state.set(0, 999);
        state.credit("legacy", 5);
        state.bind(layout("b", "c"));
        state.clear();

        assertArrayEquals(expected, snap.encode());
        var restored = new NamedLongState(0x4f423401, layout("a", "b", "legacy"));
        restored.decode(snap.encode());
        assertEquals(129, restored.get(0));
        assertEquals(2, restored.get(1));
        assertEquals(11, restored.get(2));
    }
}
