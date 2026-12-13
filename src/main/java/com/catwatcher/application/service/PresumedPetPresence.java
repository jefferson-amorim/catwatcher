package com.catwatcher.application.service;

import com.catwatcher.application.service.SandChangeAnalyzer.GrayImage;
import com.catwatcher.domain.entity.BoundingBox;
import com.catwatcher.domain.entity.ObjectClass;
import com.catwatcher.domain.entity.TrackedObject;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * A pet that lay down and "vanished" for the detector on a watched surface
 * (couch, table). Curled up, a cat becomes a lump of fur with no head or ears
 * in sight - the detector does not recognize it (measured at night on the
 * couch: nothing even at 10% confidence, with or without enhancement, not
 * even at full resolution).
 *
 * Two clues together:
 *  1. Memory: the pet was last seen on the surface and has not been seen
 *     anywhere else since.
 *  2. Image: the place where it was last seen still differs from the
 *     reference photo taken with the room empty - the lump is still there.
 *     When that difference goes away for a few readings, it left unseen and
 *     the presumption ends.
 *
 * With no way to compare (no reference, light changed too much, day/night
 * mode switched, a person in front), memory alone applies, for at most
 * {@link #MEMORY_ONLY_LIMIT}.
 *
 * Vanished NEAR the surface (e.g. last seen mid-jump, in front of the couch):
 * presumes only if the surface itself changed against the reference; with no
 * way to compare, it does not presume.
 *
 * Pure class (no OpenCV) so it can be tested with synthetic images.
 */
public class PresumedPetPresence {

    /**
     * @param confirmedByImage the lump still shows in the comparison with the reference
     * @param changedFraction  fraction of the pet's area that changed (-1 if it could not compare)
     * @param seenOnSurface    the detector saw the pet on the surface; false when it only
     *                         vanished near it (weaker: a child walking next to the table,
     *                         called a dog by the detector, also falls in this case)
     */
    public record Presumed(ObjectClass subject, ObjectClass surface, BoundingBox lastBox, Instant lastSeen,
                           boolean confirmedByImage, double changedFraction, boolean seenOnSurface) {
    }

    /** No pet or person in sight for this long: empty room, the reference can be taken. */
    static final Duration QUIET_BEFORE_REFERENCE = Duration.ofSeconds(60);
    static final Duration REFERENCE_REFRESH = Duration.ofSeconds(60);
    /** With no way to confirm by the image, memory alone lasts up to this. */
    static final Duration MEMORY_ONLY_LIMIT = Duration.ofMinutes(10);
    /** Fraction of the pet's area different from the reference to say "the lump is still there". */
    static final double CHANGED_MIN_FRACTION = 0.12;
    /** Per-pixel change (gray levels, light already discounted) that counts. */
    static final int CHANGE_THRESHOLD = 18;
    /**
     * In infrared the curled-up cat has the same mean brightness as the seat
     * (measured: 76 x 75) - only the texture changes. Night noise is low, so
     * the threshold goes down (as with the sand).
     */
    static final int IR_CHANGE_THRESHOLD = 8;
    /** "Near" the surface: up to this fraction of the pet's longer side. */
    static final double NEAR_SURFACE_FRACTION = 0.5;
    /** Consecutive readings without the lump to conclude it left. */
    static final int MISSES_TO_CLEAR = 3;
    /** Ring around the pet used to measure the global light change. */
    static final double RING_MARGIN_PX = 80;
    static final double MAX_GAIN_DEVIATION = 0.35;
    private static final double MIN_RELATIVE_BRIGHTNESS = 0.67;

    private final Set<ObjectClass> watchedSurfaces;
    /** Bounds of the hand-marked watched surfaces (fixedSurfaces), for "vanished nearby". */
    private final java.util.Map<ObjectClass, BoundingBox> watchedBounds;

    private GrayImage reference;
    private boolean referenceInfrared;
    private Instant referenceAt;
    private Instant lastSubjectVisibleAt;

    private ObjectClass lastPetClass;
    private BoundingBox lastPetBox;
    private ObjectClass lastPetSurface;
    private Instant lastPetSeenAt;
    /** The current disappearance was already evaluated (reset when the pet shows up again). */
    private boolean vanishHandled = true;
    /** Changed pixels needed to confirm (proportional to the pet's size). */
    private int requiredChanged;
    /** Presumption from "vanished nearby": needs image confirmation, no memory alone. */
    private boolean nearOnly;
    private String lastVanishReport;

    private Presumed presumed;
    private int misses;
    private Instant lastConfirmedAt;

    /** @param watchedSurfaces surfaces with a rule for the pet (alert or notice) */
    public PresumedPetPresence(Set<ObjectClass> watchedSurfaces) {
        this(watchedSurfaces, java.util.Map.of());
    }

    public PresumedPetPresence(Set<ObjectClass> watchedSurfaces, java.util.Map<ObjectClass, BoundingBox> watchedBounds) {
        this.watchedSurfaces = Set.copyOf(watchedSurfaces);
        this.watchedBounds = java.util.Map.copyOf(watchedBounds);
    }

    /**
     * Description of what was decided when the pet vanished near or on a
     * watched surface (once per disappearance), for logging and calibration.
     */
    public synchronized Optional<String> takeVanishReport() {
        String report = lastVanishReport;
        lastVanishReport = null;
        return Optional.ofNullable(report);
    }

    public synchronized Optional<Presumed> current() {
        return Optional.ofNullable(presumed);
    }

    /** Reference in use (to save the calibration image); null if none yet. */
    public synchronized GrayImage reference() {
        return reference;
    }

    /**
     * Call on every inference.
     *
     * @param surfaceUnder watched surface under the pet (empty = none)
     */
    public synchronized Optional<Presumed> update(GrayImage gray, boolean infrared, List<TrackedObject> tracks,
                                                  java.util.function.Function<BoundingBox, Optional<ObjectClass>> surfaceUnder,
                                                  Instant now) {
        // Only what was seen on THIS reading counts (the tracker keeps tracks for a few seconds).
        List<TrackedObject> visible = tracks.stream().filter(t -> now.equals(t.lastSeen())).toList();
        Optional<TrackedObject> pet = visible.stream()
                .filter(t -> t.objectClass().isAnimal() && t.currentBox() != null)
                .max(Comparator.comparingDouble(t -> t.currentBox().area()));
        List<BoundingBox> people = visible.stream()
                .filter(t -> t.objectClass() == ObjectClass.PERSON && t.currentBox() != null)
                .map(TrackedObject::currentBox)
                .toList();

        if (pet.isPresent()) {
            TrackedObject seen = pet.get();
            lastPetClass = seen.objectClass();
            lastPetBox = seen.currentBox();
            lastPetSurface = surfaceUnder.apply(seen.currentBox()).filter(watchedSurfaces::contains).orElse(null);
            lastPetSeenAt = now;
            lastSubjectVisibleAt = now;
            presumed = null;
            misses = 0;
            vanishHandled = false;
            return Optional.empty();
        }
        if (!people.isEmpty()) {
            lastSubjectVisibleAt = now;
        }

        if (presumed == null && !vanishHandled) {
            vanishHandled = true;
            onVanish(gray, infrared, people);
        }

        if (presumed != null) {
            evaluate(gray, infrared, people, now);
        } else {
            maybeRefreshReference(gray, infrared, now);
        }
        return Optional.ofNullable(presumed);
    }

    /** The pet just vanished: on a watched surface, near one, or far away. */
    private void onVanish(GrayImage gray, boolean infrared, List<BoundingBox> people) {
        requiredChanged = (int) Math.max(150, lastPetBox.area() * CHANGED_MIN_FRACTION);
        if (lastPetSurface != null) {
            start(lastPetSurface, lastPetBox, false);
            Optional<Integer> changed = changedPixels(gray, infrared, people);
            lastVanishReport = "vanished on %s %s; change in place: %s (needs %d) -> presumed"
                    .formatted(lastPetSurface, describe(lastPetBox), changed.map(String::valueOf).orElse("no reference"),
                            requiredChanged);
            return;
        }
        Optional<java.util.Map.Entry<ObjectClass, BoundingBox>> near = nearestWatchedSurface(lastPetBox);
        if (near.isEmpty()) {
            lastVanishReport = "vanished far from the watched surfaces " + describe(lastPetBox);
            return;
        }
        ObjectClass surface = near.get().getKey();
        // A lying cat sits above the seat outline: the region rises by part of the pet's height.
        BoundingBox seat = near.get().getValue();
        double rise = lastPetBox.height() * 0.6;
        BoundingBox region = new BoundingBox(seat.x() - 10, seat.y() - rise, seat.width() + 20, seat.height() + rise + 5);
        start(surface, region, true);
        Optional<Integer> changed = changedPixels(gray, infrared, people);
        boolean confirmed = changed.isPresent() && changed.get() >= requiredChanged;
        lastVanishReport = "vanished near %s %s; change on the surface: %s (needs %d) -> %s".formatted(
                surface, describe(lastPetBox), changed.map(String::valueOf).orElse("no reference"), requiredChanged,
                confirmed ? "presumed" : "discarded");
        if (!confirmed) {
            clear();
        }
    }

    private void start(ObjectClass surface, BoundingBox region, boolean near) {
        lastConfirmedAt = lastPetSeenAt;
        presumed = new Presumed(lastPetClass, surface, region, lastPetSeenAt, false, -1, !near);
        nearOnly = near;
        misses = 0;
    }

    private Optional<java.util.Map.Entry<ObjectClass, BoundingBox>> nearestWatchedSurface(BoundingBox pet) {
        BoundingBox reach = pet.expanded(Math.max(pet.width(), pet.height()) * NEAR_SURFACE_FRACTION);
        return watchedBounds.entrySet().stream()
                .filter(e -> watchedSurfaces.contains(e.getKey()))
                .filter(e -> overlaps(reach, e.getValue()))
                .min(Comparator.comparingDouble(e -> distance(pet, e.getValue())));
    }

    private static boolean overlaps(BoundingBox a, BoundingBox b) {
        return a.x() <= b.right() && b.x() <= a.right() && a.y() <= b.bottom() && b.y() <= a.bottom();
    }

    private static double distance(BoundingBox a, BoundingBox b) {
        return Math.hypot(a.centroid().x() - b.centroid().x(), a.centroid().y() - b.centroid().y());
    }

    private static String describe(BoundingBox box) {
        return "(%d,%d %dx%d)".formatted((int) box.x(), (int) box.y(), (int) box.width(), (int) box.height());
    }

    private void evaluate(GrayImage gray, boolean infrared, List<BoundingBox> people, Instant now) {
        Optional<Integer> changed = changedPixels(gray, infrared, people);
        if (changed.isPresent()) {
            double fraction = (double) changed.get() / Math.max(1, requiredChanged) * CHANGED_MIN_FRACTION;
            if (changed.get() >= requiredChanged) {
                misses = 0;
                lastConfirmedAt = now;
                presumed = withImage(true, fraction);
                return;
            }
            if (++misses >= MISSES_TO_CLEAR) {
                clear(); // the lump is gone: it left unseen
                return;
            }
            presumed = withImage(false, fraction);
            return;
        }
        // A presumption from "vanished nearby" does not hold without the image.
        if (nearOnly || Duration.between(lastConfirmedAt, now).compareTo(MEMORY_ONLY_LIMIT) > 0) {
            clear();
            return;
        }
        presumed = withImage(false, -1);
    }

    private Presumed withImage(boolean confirmed, double fraction) {
        return new Presumed(presumed.subject(), presumed.surface(), presumed.lastBox(), presumed.lastSeen(),
                confirmed, Math.round(fraction * 1000) / 1000.0, presumed.seenOnSurface());
    }

    private void clear() {
        presumed = null;
        lastPetSurface = null;
        nearOnly = false;
        misses = 0;
    }

    private void maybeRefreshReference(GrayImage gray, boolean infrared, Instant now) {
        boolean quiet = lastSubjectVisibleAt == null
                || Duration.between(lastSubjectVisibleAt, now).compareTo(QUIET_BEFORE_REFERENCE) >= 0;
        boolean due = reference == null || referenceInfrared != infrared
                || Duration.between(referenceAt, now).compareTo(REFERENCE_REFRESH) >= 0;
        if (quiet && due) {
            reference = gray;
            referenceInfrared = infrared;
            referenceAt = now;
        }
    }

    /**
     * Pixels of the watched region (where the pet was last seen, or the
     * surface it vanished near) that differ from the reference, after
     * discounting the global light change (measured in a ring around it).
     * Empty when it cannot compare.
     */
    private Optional<Integer> changedPixels(GrayImage gray, boolean infrared, List<BoundingBox> people) {
        if (reference == null || referenceInfrared != infrared || referenceAt.isAfter(presumed.lastSeen())
                || reference.width() != gray.width() || reference.height() != gray.height()) {
            return Optional.empty();
        }
        BoundingBox box = presumed.lastBox();
        BoundingBox region = box.expanded(Math.max(box.width(), box.height()) * 0.1);
        if (people.stream().anyMatch(p -> p.iou(region) > 0 || region.contains(p.centroid()))) {
            return Optional.empty(); // a person in front or sitting there: cannot judge
        }
        BoundingBox ring = box.expanded(RING_MARGIN_PX);

        int rx0 = clamp((int) ring.x(), gray.width());
        int ry0 = clamp((int) ring.y(), gray.height());
        int rx1 = clamp((int) ring.right(), gray.width());
        int ry1 = clamp((int) ring.bottom(), gray.height());
        int[] ratioHistogram = new int[801];
        int[] levelHistogram = new int[256];
        int ringCount = 0;
        for (int y = ry0; y <= ry1; y++) {
            for (int x = rx0; x <= rx1; x++) {
                if (inside(region, x, y)) {
                    continue;
                }
                int before = reference.at(x, y);
                double ratio = gray.at(x, y) / (double) Math.max(1, before);
                ratioHistogram[(int) Math.min(800, Math.round(ratio * 200))]++;
                levelHistogram[before]++;
                ringCount++;
            }
        }
        if (ringCount < 100) {
            return Optional.empty();
        }
        double gain = Math.max(0.005, median(ratioHistogram, ringCount) / 200.0);
        if (Math.abs(gain - 1) > MAX_GAIN_DEVIATION) {
            return Optional.empty(); // the light changed too much (switched on/off)
        }
        double level = Math.max(1, median(levelHistogram, ringCount));

        int x0 = clamp((int) region.x(), gray.width());
        int y0 = clamp((int) region.y(), gray.height());
        int x1 = clamp((int) region.right(), gray.width());
        int y1 = clamp((int) region.bottom(), gray.height());
        int threshold = infrared ? IR_CHANGE_THRESHOLD : CHANGE_THRESHOLD;
        int changed = 0;
        int total = 0;
        for (int y = y0; y <= y1; y++) {
            for (int x = x0; x <= x1; x++) {
                double expected = reference.at(x, y) * gain;
                double scale = level / Math.max(expected, level * MIN_RELATIVE_BRIGHTNESS);
                if (Math.abs(expected - gray.at(x, y)) * scale >= threshold) {
                    changed++;
                }
                total++;
            }
        }
        return total == 0 ? Optional.empty() : Optional.of(changed);
    }

    private static boolean inside(BoundingBox box, int x, int y) {
        return x >= box.x() && x <= box.right() && y >= box.y() && y <= box.bottom();
    }

    private static int clamp(int value, int size) {
        return Math.max(0, Math.min(size - 1, value));
    }

    private static double median(int[] histogram, int total) {
        int half = total / 2;
        int seen = 0;
        for (int v = 0; v < histogram.length; v++) {
            seen += histogram[v];
            if (seen > half) {
                return v;
            }
        }
        return 0;
    }
}
