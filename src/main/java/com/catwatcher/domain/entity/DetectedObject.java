package com.catwatcher.domain.entity;

/** A raw detection in one frame, before any association across frames (tracking). */
public record DetectedObject(
        ObjectClass objectClass,
        double confidence,
        double x, double y, double width, double height
) {
    public Point2D centroid() {
        return new Point2D(x + width / 2.0, y + height / 2.0);
    }

    public BoundingBox box() {
        return new BoundingBox(x, y, width, height);
    }
}
