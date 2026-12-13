package com.catwatcher.domain.entity;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A real dining tabletop seen by a camera: a trapezoid in perspective. */
class SurfacePolygonTest {

    private final SurfacePolygon tabletop = new SurfacePolygon(List.of(
            new Point2D(505, 155), new Point2D(642, 158), new Point2D(768, 310), new Point2D(558, 322)));

    @Test
    void pointOnTabletopIsInside() {
        assertTrue(tabletop.contains(new Point2D(620, 240)));
    }

    @Test
    void cornerOfBoundingBoxOutsideTabletopIsOutside() {
        // Top-right corner of the bounding rectangle: floor/chair, not tabletop.
        // This is where the rectangle gave false positives.
        Point2D besideTable = new Point2D(740, 170);
        assertTrue(tabletop.bounds().contains(besideTable));
        assertFalse(tabletop.containsWithin(besideTable, 10));
    }

    @Test
    void toleranceCoversPawsJustPastTheEdge() {
        Point2D justInFront = new Point2D(660, 322);
        assertFalse(tabletop.contains(justInFront));
        assertTrue(tabletop.containsWithin(justInFront, 10));
    }

    @Test
    void areaOfBoxPolygonMatchesBox() {
        BoundingBox box = new BoundingBox(10, 20, 30, 40);
        assertEquals(box.area(), SurfacePolygon.of(box).area(), 1e-9);
    }
}
