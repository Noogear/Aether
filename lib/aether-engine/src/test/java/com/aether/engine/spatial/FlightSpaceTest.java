package com.aether.engine.spatial;

import org.junit.jupiter.api.Test;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class FlightSpaceTest {
    @Test
    void boundsStepsDoorsAndCornersUseWholeMovement() {
        var req = new FlightSpace.Request(UUID.randomUUID(), 0, 0, 0, 1, 0.4, 0.8, 8);
        var space = new FlightSpace(req, 1);
        var shapes = space.slice(0);
        shapes.add(-0.2, -0.8, -0.2, 1.2, 0.5, 1.2);
        shapes.add(0.8, -0.8, -0.2, 1.2, 2, 0.8);
        assertTrue(space.clear(0.5, 0.5, 0.5, 0.5, 1, 0.5));
        assertFalse(space.clear(0.5, 1, 0.5, 0.5, 0.49, 0.5));
        assertFalse(space.clear(0.5, 1, 0.5, 1.5, 1, 1.5));
        assertTrue(space.clear(0.5, 1, 1, 1.5, 1, 1));
        assertFalse(space.isPassable(2, 1, 1));
        assertFalse(space.clear(-2, 1, 1, 0, 1, 1));
        assertFalse(space.clear(0, 0, 0, Double.NaN, 1, 1));
    }

    @Test
    void preciseLandingLineOfSightAndConservativeCorners() {
        var r = new FlightSpace.Request(UUID.randomUUID(), 0, 0, 0, 3, 0.4, 0.8, 1);
        var slab = new FlightSpace(r, 1);
        slab.slice(0).add(-0.2, -0.8, -0.2, 1.2, 0.5, 1.2);
        double[] point = new double[3];
        assertTrue(ObstacleAvoidance.findSafeSpiralPoint(slab.seal(), .5, .2, .5, point));
        assertTrue(slab.clear(point[0], point[1], point[2], point[0], point[1], point[2]));
        var diagonal = new FlightSpace(r, 1);
        diagonal.slice(0).add(.15, 0, .65, .35, 1, .85);
        assertTrue(diagonal.seal().clear(.1, .5, .1, .9, .5, .9));
        var wall = new FlightSpace(r, 1);
        wall.slice(0).add(.81, 0, 0, 1.19, 1, 1);
        assertFalse(ObstacleAvoidance.hasLineOfSight(wall.seal(), .5, .5, .5, 1.5, .5, .5));
        var dense = new FlightSpace(r, 1);
        dense.slice(0).add(-1.5, -2.2, -3, 2.41, 3.3, 0.56);
        dense.seal();
        for (int x = -3; x <= 3; x++) for (int y = -3; y <= 3; y++) for (int z = -3; z <= 3; z++) {
            double a = x + .5, b = y + .5, c = z + .5;
            assertTrue(dense.clear(a, b, c, a, b, c) == dense.isPassable(x, y, z));
        }
        assertTrue(dense.contains(0.5, 0.5, 0.5));
        assertFalse(dense.contains(10.0, 0.5, 0.5));
    }

    @Test
    void springMoverRemainsStableUnderHighDampingAndPreservesFallbackYaw() {
        SpringMover spring = new SpringMover(0.0, 64.0, 0.0, 200.0, 50.0, 20.0, 0.1, 0.1);
        for (int i = 0; i < 80; i++) {
            spring.step(5.0, 64.0, -3.0, 0.0, 0.0, 0.0, 90.0F, 0.0F);
            assertTrue(Double.isFinite(spring.x()) && Double.isFinite(spring.y()) && Double.isFinite(spring.z()));
        }
        assertTrue(Math.abs(spring.x() - 5.0) < 0.25 && Math.abs(spring.z() + 3.0) < 0.25);
        assertTrue(Float.compare(SpringMover.computeYawTo(1.0, 2.0, 1.0, 2.0, 135.0F), 135.0F) == 0);
    }
}
