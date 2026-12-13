package com.catwatcher.domain.entity;

import java.util.List;

/**
 * Surface marked by hand in cameras.yaml, in pixels of the working frame
 * (max width 960 - see FrameIngestionService.MAX_FRAME_WIDTH).
 *
 * It exists because the detector does not always recognize the furniture: at
 * night, in infrared, the tabletop came out as "chair" or not at all. A fixed
 * surface always applies, without depending on detection, and replaces the
 * detections of the same class on that camera. Cost: if the camera angle, the
 * resolution or the furniture position changes, the marking must be redone.
 *
 * Give {@code points} (outline, preferred - follows the perspective) or
 * {@code box} (rectangle). Mark only where the subject steps (the tabletop,
 * not the table legs): the rule uses the bottom of the subject's box as the
 * contact point.
 */
public record FixedSurface(ObjectClass surface, BoundingBox box, List<Point2D> points) {

    public SurfacePolygon area() {
        if (points != null && !points.isEmpty()) {
            return new SurfacePolygon(points);
        }
        if (box != null) {
            return SurfacePolygon.of(box);
        }
        throw new IllegalArgumentException("Fixed surface " + surface + " has neither 'points' nor 'box' in cameras.yaml");
    }
}
