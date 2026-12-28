package com.aether.engine.ui.menu;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class CartographyPreviewTest {
    @Test void cartographyLayoutAndDirtyBounds() {
        var kind = MenuKind.CARTOGRAPHY_TABLE;
        assertEquals(3, kind.size());
        assertEquals(145, NativeMenuGeometry.topSlotX(kind, 2));
        assertEquals(52, NativeMenuGeometry.topSlotY(kind, 1));
        assertEquals(39, NativeMenuGeometry.topSlotY(kind, 2));
        assertEquals(84, NativeMenuGeometry.playerInventoryY(kind));
        var canvas = new CartographyPreview.Canvas();
        assertTrue(canvas.dirty());
        canvas.sent();
        assertFalse(canvas.dirty());
        canvas.pixel(127, 127, (byte) 18);
        assertTrue(canvas.dirty());
        canvas.sent();
        canvas.pixel(127, 127, (byte) 18);
        assertFalse(canvas.dirty());
        assertThrows(IndexOutOfBoundsException.class, () -> canvas.pixel(-1, 1, (byte) 18));
        assertThrows(IndexOutOfBoundsException.class, () -> canvas.pixel(128, 1, (byte) 18));
    }

    @Test void dirtyRectangleSurvivesRejectedWritesAndNeverMutatesInFlightPackets() {
        var canvas = new CartographyPreview.Canvas();
        var first = canvas.copyPatch();
        assertEquals(128, first.width());
        assertEquals(128, first.height());
        canvas.sent();
        assertThrows(IllegalStateException.class, canvas::copyPatch);
        canvas.pixel(126, 126, (byte) 3);
        canvas.pixel(127, 127, (byte) 5);
        var retry = canvas.copyPatch();
        assertTrue(canvas.dirty());
        assertEquals(126, retry.startX());
        assertEquals(126, retry.startY());
        assertEquals(2, retry.width());
        assertEquals(2, retry.height());
        assertArrayEquals(new byte[]{3, 0, 0, 5}, retry.mapColors());
        canvas.pixel(126, 126, (byte) 7);
        assertArrayEquals(new byte[]{3, 0, 0, 5}, retry.mapColors());
        assertArrayEquals(new byte[]{7, 0, 0, 5}, canvas.copyPatch().mapColors());
        canvas.sent();
        assertFalse(canvas.dirty());
    }
}
