package com.catwatcher.domain.entity;

import java.util.List;

/**
 * Outline of a surface in the frame (e.g. a tabletop seen in perspective).
 *
 * An axis-aligned rectangle does not work for a surface seen from above at an
 * angle: the tabletop becomes a trapezoid, and the rectangle around it catches
 * floor and chairs in the corners - a cat on the floor next to the table would
 * count as "on top".
 */
public record SurfacePolygon(List<Point2D> points) {

    public SurfacePolygon {
        if (points == null || points.size() < 3) {
            throw new IllegalArgumentException("A surface polygon needs at least 3 points");
        }
        points = List.copyOf(points);
    }

    public static SurfacePolygon of(BoundingBox box) {
        return new SurfacePolygon(List.of(
                new Point2D(box.x(), box.y()),
                new Point2D(box.right(), box.y()),
                new Point2D(box.right(), box.bottom()),
                new Point2D(box.x(), box.bottom())));
    }

    /** Ray casting. */
    public boolean contains(Point2D p) {
        boolean inside = false;
        int n = points.size();
        for (int i = 0, j = n - 1; i < n; j = i++) {
            Point2D pi = points.get(i);
            Point2D pj = points.get(j);
            boolean intersects = ((pi.y() > p.y()) != (pj.y() > p.y()))
                    && (p.x() < (pj.x() - pi.x()) * (p.y() - pi.y()) / (pj.y() - pi.y()) + pi.x());
            if (intersects) {
                inside = !inside;
            }
        }
        return inside;
    }

    /** Inside, or outside by at most {@code tolerance} pixels from the edge. */
    public boolean containsWithin(Point2D p, double tolerance) {
        return contains(p) || distanceToEdge(p) <= tolerance;
    }

    /** Shortest distance from the point to any edge of the outline. */
    public double distanceToEdge(Point2D p) {
        double best = Double.MAX_VALUE;
        int n = points.size();
        for (int i = 0, j = n - 1; i < n; j = i++) {
            best = Math.min(best, distanceToSegment(p, points.get(j), points.get(i)));
        }
        return best;
    }

    /** Area by the shoelace formula. */
    public double area() {
        double sum = 0;
        int n = points.size();
        for (int i = 0, j = n - 1; i < n; j = i++) {
            sum += points.get(j).x() * points.get(i).y() - points.get(i).x() * points.get(j).y();
        }
        return Math.abs(sum) / 2.0;
    }

    /** Bounding rectangle, for code that only understands boxes (API, label drawing). */
    public BoundingBox bounds() {
        double minX = points.stream().mapToDouble(Point2D::x).min().orElseThrow();
        double minY = points.stream().mapToDouble(Point2D::y).min().orElseThrow();
        double maxX = points.stream().mapToDouble(Point2D::x).max().orElseThrow();
        double maxY = points.stream().mapToDouble(Point2D::y).max().orElseThrow();
        return new BoundingBox(minX, minY, maxX - minX, maxY - minY);
    }

    private static double distanceToSegment(Point2D p, Point2D a, Point2D b) {
        double dx = b.x() - a.x();
        double dy = b.y() - a.y();
        double lengthSquared = dx * dx + dy * dy;
        double t = lengthSquared == 0 ? 0
                : Math.max(0, Math.min(1, ((p.x() - a.x()) * dx + (p.y() - a.y()) * dy) / lengthSquared));
        double cx = a.x() + t * dx - p.x();
        double cy = a.y() + t * dy - p.y();
        return Math.sqrt(cx * cx + cy * cy);
    }
}
