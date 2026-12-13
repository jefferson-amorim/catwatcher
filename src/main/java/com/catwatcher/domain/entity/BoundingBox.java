package com.catwatcher.domain.entity;

/**
 * Bounding box in frame pixels. Separate from DetectedObject because spatial
 * relations ("the cat is on the couch") need the full geometry, not just the
 * centroid.
 */
public record BoundingBox(double x, double y, double width, double height) {

    public Point2D centroid() {
        return new Point2D(x + width / 2.0, y + height / 2.0);
    }

    /**
     * Contact point with the surface: center of the bottom edge. It decides
     * "on top of what" the subject is, since feet/paws are at the bottom of
     * the box - using the centroid would put a cat sitting on the couch
     * "floating" above the backrest.
     */
    public Point2D bottomCenter() {
        return new Point2D(x + width / 2.0, y + height);
    }

    public double right() {
        return x + width;
    }

    public double bottom() {
        return y + height;
    }

    public double area() {
        return width * height;
    }

    public boolean contains(Point2D p) {
        return p.x() >= x && p.x() <= right() && p.y() >= y && p.y() <= bottom();
    }

    /** Same box with a tolerance margin in every direction. */
    public BoundingBox expanded(double margin) {
        return new BoundingBox(x - margin, y - margin, width + 2 * margin, height + 2 * margin);
    }

    /** Intersection over union - used to decide whether two detections are the same piece of furniture. */
    public double iou(BoundingBox other) {
        double interX1 = Math.max(x, other.x);
        double interY1 = Math.max(y, other.y);
        double interX2 = Math.min(right(), other.right());
        double interY2 = Math.min(bottom(), other.bottom());
        double interArea = Math.max(0, interX2 - interX1) * Math.max(0, interY2 - interY1);
        double union = area() + other.area() - interArea;
        return union <= 0 ? 0 : interArea / union;
    }

    /**
     * Weighted average between this box and another. Since furniture does not
     * move, successive detections of the same piece are smoothed this way to
     * remove the box jitter between frames.
     */
    public BoundingBox blend(BoundingBox other, double weightOther) {
        double w = Math.max(0, Math.min(1, weightOther));
        return new BoundingBox(
                x + (other.x - x) * w,
                y + (other.y - y) * w,
                width + (other.width - width) * w,
                height + (other.height - height) * w);
    }
}
