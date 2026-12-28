package com.aether.sky.app.ui;

import org.junit.jupiter.api.Test;

import static com.aether.sky.app.ui.IslandMapPreview.*;
import static org.junit.jupiter.api.Assertions.*;

final class IslandMapPreviewTest {
    @Test void gridAndMarkersStayInsideViewportAtBothZoomLevels() {
        for (int width : new int[]{112, 224}) {
            assertEquals(SEA, background(-1, 0, width, 3));
            assertEquals(BOUNDARY, background(0, 0, width, 3));
            assertEquals(BOUNDARY, background(width - 1, 7, width, 3));
            assertEquals(CENTER, background(width / 2, width / 2, width, 3));
            assertEquals(SEA, background(width / 2, width / 2, width, 0));
            assertEquals(0, project(-384, -384, 48, width));
            assertEquals(width - 1, project(-336.0001, -384, 48, width));
            assertEquals(width - 1, project(Math.nextDown(0.0), -48, 48, width));
            for (int pixel = 0; pixel < width; pixel++) {
                int column = pixel + 8 - pan(pixel, width);
                assertTrue(column >= 8 && column < 120);
            }
        }
    }
}
