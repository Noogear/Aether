package com.aether.engine.world;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertThrows;

class BiomeFillTest {
    @Test void missingColumnsFailInsideTheRollbackBoundary() {
        WorldEditEngine.requireCompleteFill(2, 2);
        assertThrows(IllegalStateException.class, () -> WorldEditEngine.requireCompleteFill(2, 1));
    }
}
