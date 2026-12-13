package com.catwatcher.application.service;

import com.catwatcher.domain.entity.DetectedObject;
import com.catwatcher.domain.entity.Point2D;
import com.catwatcher.domain.entity.TrackedObject;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Minimal tracker by centroid proximity (greedy nearest neighbor). Enough for
 * a home with one pet; for many objects per frame the natural replacement is
 * ByteTrack (keeping TrackedObject as the output contract, so the swap stays
 * isolated here).
 *
 * One instance serves a single camera.
 */
public class CentroidTracker {

    private static final double MAX_MATCH_DISTANCE_PX = 80.0;
    private static final long TRACK_EXPIRY_SECONDS = 3;

    private final String cameraId;
    private final AtomicLong nextTrackId = new AtomicLong(1);
    private final List<TrackedObject> activeTracks = new ArrayList<>();

    public CentroidTracker(String cameraId) {
        this.cameraId = cameraId;
    }

    public List<TrackedObject> update(List<DetectedObject> detections, Instant now) {
        List<DetectedObject> unmatched = new ArrayList<>(detections);

        for (TrackedObject track : activeTracks) {
            DetectedObject best = null;
            double bestDistance = MAX_MATCH_DISTANCE_PX;
            for (DetectedObject candidate : unmatched) {
                if (!candidate.objectClass().sameKindAs(track.objectClass())) {
                    continue;
                }
                double distance = distance(track.currentPosition(), candidate.centroid());
                if (distance < bestDistance) {
                    bestDistance = distance;
                    best = candidate;
                }
            }
            if (best != null) {
                track.addObservation(best.centroid(), best.box(), now);
                unmatched.remove(best);
            }
        }

        for (DetectedObject leftover : unmatched) {
            activeTracks.add(new TrackedObject(nextTrackId.getAndIncrement(), cameraId, leftover.objectClass(),
                    leftover.centroid(), leftover.box(), now));
        }

        activeTracks.removeIf(t -> java.time.Duration.between(t.lastSeen(), now).getSeconds() > TRACK_EXPIRY_SECONDS);

        return List.copyOf(activeTracks);
    }

    private static double distance(Point2D a, Point2D b) {
        double dx = a.x() - b.x();
        double dy = a.y() - b.y();
        return Math.sqrt(dx * dx + dy * dy);
    }
}
