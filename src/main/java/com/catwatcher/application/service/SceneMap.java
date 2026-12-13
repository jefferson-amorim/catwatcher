package com.catwatcher.application.service;

import com.catwatcher.domain.entity.BoundingBox;
import com.catwatcher.domain.entity.DetectedObject;
import com.catwatcher.domain.entity.FixedSurface;
import com.catwatcher.domain.entity.ObjectClass;
import com.catwatcher.domain.entity.Point2D;
import com.catwatcher.domain.entity.SceneObject;
import com.catwatcher.domain.entity.SurfacePolygon;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Semantic map of ONE camera's room: consolidates furniture detections into
 * stable surfaces and answers "on top of what" a subject is.
 *
 * Replaces hand-drawn pixel polygons for the surface use case: since furniture
 * does not move, evidence can be accumulated over frames instead of trusting
 * a single detection - which also removes box jitter between frames. And,
 * unlike fixed coordinates in cameras.yaml, it adjusts by itself when the
 * camera resolution or angle changes.
 *
 * Known limit: 2D overlap is not proof of 3D contact. A cat walking IN FRONT
 * of the couch (between camera and couch) reads as "on the couch". The
 * contact point heuristic reduces the error but does not remove it.
 */
public class SceneMap {

    /** Minimum IoU to treat two detections as the same piece of furniture. */
    private static final double MATCH_IOU = 0.45;
    /** Weight of the new detection when smoothing the box (furniture is static, so it converges). */
    private static final double SMOOTHING_WEIGHT = 0.1;
    /** How many times furniture must be seen before it becomes a trusted surface. */
    private static final int MIN_SIGHTINGS_STABLE = 15;
    /** Furniture not seen for this long leaves the map (e.g. a chair taken away). */
    private static final Duration EXPIRY = Duration.ofMinutes(10);
    /** Vertical tolerance of the contact point, as a fraction of the subject's height. */
    private static final double CONTACT_TOLERANCE_FRACTION = 0.15;
    /** Minimum confidence for furniture to enter the map. */
    private static final double MIN_CONFIDENCE = 0.45;

    private final String cameraId;
    private final Set<ObjectClass> expectedSurfaces;
    private final Map<String, SceneObject> objects = new ConcurrentHashMap<>();
    /** Hand-marked surfaces: always stable, never expire. */
    private final List<SceneObject> fixedObjects;
    /** Classes covered by a fixed surface: their detections are ignored. */
    private final Set<ObjectClass> fixedClasses;
    private final AtomicLong nextId = new AtomicLong(1);

    /**
     * @param expectedSurfaces furniture to detect on this camera; empty = none
     *                         (only the fixed surfaces). Used to discard detector
     *                         hallucinations ("toilet" in the living room,
     *                         "microwave" in the litter box).
     */
    public SceneMap(String cameraId, List<ObjectClass> expectedSurfaces) {
        this(cameraId, expectedSurfaces, List.of());
    }

    public SceneMap(String cameraId, List<ObjectClass> expectedSurfaces, List<FixedSurface> fixedSurfaces) {
        this.cameraId = cameraId;
        Instant epoch = Instant.EPOCH;
        this.fixedObjects = fixedSurfaces.stream()
                .map(f -> {
                    SurfacePolygon outline = f.area();
                    return new SceneObject(f.surface().name().toLowerCase() + "-fixed", cameraId, f.surface(),
                            outline.bounds(), 1.0, Integer.MAX_VALUE, epoch, epoch, outline);
                })
                .toList();
        this.fixedClasses = fixedSurfaces.isEmpty()
                ? Set.of()
                : EnumSet.copyOf(fixedSurfaces.stream().map(FixedSurface::surface).toList());
        this.expectedSurfaces = expectedSurfaces == null || expectedSurfaces.isEmpty()
                ? Set.of()
                : EnumSet.copyOf(expectedSurfaces);
    }

    public void update(List<DetectedObject> sceneryDetections, Instant now) {
        for (DetectedObject detection : sceneryDetections) {
            if (detection.confidence() < MIN_CONFIDENCE) {
                continue;
            }
            if (!expectedSurfaces.contains(detection.objectClass())) {
                continue;
            }
            if (fixedClasses.contains(detection.objectClass())) {
                continue;
            }
            merge(detection, now);
        }
        objects.values().removeIf(o -> Duration.between(o.lastSeen(), now).compareTo(EXPIRY) > 0);
    }

    private void merge(DetectedObject detection, Instant now) {
        SceneObject match = objects.values().stream()
                .filter(o -> o.objectClass() == detection.objectClass())
                .filter(o -> o.box().iou(detection.box()) >= MATCH_IOU)
                .max(Comparator.comparingDouble(o -> o.box().iou(detection.box())))
                .orElse(null);

        if (match == null) {
            String id = detection.objectClass().name().toLowerCase() + "-" + nextId.getAndIncrement();
            objects.put(id, new SceneObject(id, cameraId, detection.objectClass(), detection.box(),
                    detection.confidence(), 1, now, now, null));
            return;
        }

        BoundingBox smoothed = match.box().blend(detection.box(), SMOOTHING_WEIGHT);
        double smoothedConfidence = match.confidence()
                + (detection.confidence() - match.confidence()) * SMOOTHING_WEIGHT;
        objects.put(match.id(), new SceneObject(match.id(), cameraId, match.objectClass(), smoothed,
                smoothedConfidence, match.sightings() + 1, match.firstSeen(), now, null));
    }

    /** Furniture seen often enough to be treated as a surface. */
    public List<SceneObject> stableObjects() {
        return java.util.stream.Stream.concat(
                        fixedObjects.stream(),
                        objects.values().stream().filter(o -> o.sightings() >= MIN_SIGHTINGS_STABLE))
                .sorted(Comparator.comparing(SceneObject::id))
                .toList();
    }

    /** Everything seen so far, including what has not stabilized yet (useful for diagnosis). */
    public List<SceneObject> allObjects() {
        return java.util.stream.Stream.concat(fixedObjects.stream(), objects.values().stream())
                .sorted(Comparator.comparing(SceneObject::id))
                .toList();
    }

    /**
     * Which surface is under the subject. Uses the contact point (bottom of
     * the box) and, with several candidates, picks the smallest area - the
     * most specific surface, so a chair inside the table region wins over
     * the table.
     */
    public Optional<SceneObject> surfaceUnder(BoundingBox subjectBox) {
        if (subjectBox == null) {
            return Optional.empty();
        }
        Point2D contact = subjectBox.bottomCenter();
        double tolerance = subjectBox.height() * CONTACT_TOLERANCE_FRACTION;
        return stableObjects().stream()
                .filter(o -> o.footprint().containsWithin(contact, tolerance))
                .min(Comparator.comparingDouble(o -> o.footprint().area()));
    }

    /** Convenience: just the class of the surface under the subject. */
    public Optional<ObjectClass> surfaceClassUnder(BoundingBox subjectBox) {
        return surfaceUnder(subjectBox).map(SceneObject::objectClass);
    }
}
