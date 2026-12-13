package com.catwatcher.domain.entity;

import java.time.Instant;

/**
 * A static object in the room (couch, table, bed...) consolidated over many
 * frames. It plays the role a hand-drawn polygon would, but is discovered by
 * detection instead of configured in pixel coordinates.
 */
public record SceneObject(
        String id,
        String cameraId,
        ObjectClass objectClass,
        BoundingBox box,
        double confidence,
        int sightings,
        Instant firstSeen,
        Instant lastSeen,
        /**
         * Exact outline, only for a hand-marked surface (FixedSurface); null for
         * detected furniture, which only has a box. When present, it - not the
         * box - decides whether a subject is on top.
         */
        SurfacePolygon outline
) {

    /** Area used for the "on top of" test: the outline, or the box as a polygon. */
    public SurfacePolygon footprint() {
        return outline != null ? outline : SurfacePolygon.of(box);
    }
}
