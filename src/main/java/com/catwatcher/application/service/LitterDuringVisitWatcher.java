package com.catwatcher.application.service;

import com.catwatcher.application.service.SandChangeAnalyzer.Blob;
import com.catwatcher.application.service.SandChangeAnalyzer.ColorImage;
import com.catwatcher.application.service.SandChangeAnalyzer.GrayImage;
import com.catwatcher.domain.entity.BoundingBox;
import com.catwatcher.domain.entity.Point2D;
import com.catwatcher.domain.entity.SurfacePolygon;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * EXPERIMENTAL: tries to see the poop DURING the visit, before it is covered.
 *
 * Why: some cats bury poop deep, so after the visit only the hole is left. The
 * window in which the poop is exposed is short (1-3 s, when the cat finishes
 * squatting and turns to cover it) and, from the camera angle, its own body
 * hides much of the sand.
 *
 * How: on each reading, compares the visible sand with the photo from before
 * the visit, ignoring the cat (and any person) with some slack for the shadow.
 * Only a strong signal is accepted:
 *  - a spot classified as poop by SandChangeAnalyzer (dark, compact, brown by
 *    day); at night, any almost-black spot - without color, poop and the
 *    exposed steel floor cannot be told apart;
 *  - near the cat (it shows up right behind/next to where it squatted);
 *  - in the same place on consecutive readings (2 by day, 3 at night - in
 *    infrared there is no color, only brightness), which filters out shadow,
 *    tail and paws.
 *
 * Pure class (no OpenCV) so it can be tested with synthetic images.
 */
public class LitterDuringVisitWatcher {

    /** Poop confirmed on this reading. */
    public record Sighting(BoundingBox box, double meanDarkening, boolean colorUsed, int hits) {
    }

    /** Slack around the cat, as a fraction of its box size: shadow, fur, tail. */
    static final double OCCLUDER_MARGIN_FRACTION = 0.2;
    /** Poop shows up next to the cat: spot center within this distance of its box (fraction of the longer side). */
    static final double NEAR_SUBJECT_FRACTION = 0.75;
    /** Same spot across readings: centers within this distance. */
    static final double MATCH_DISTANCE_PX = 15;
    static final int REQUIRED_HITS_WITH_COLOR = 2;
    static final int REQUIRED_HITS_WITHOUT_COLOR = 3;
    /** Readings without seeing the spot before forgetting it (the cat may cover it for a moment). */
    static final int MAX_MISSES = 2;

    private static final class Candidate {
        BoundingBox box;
        double meanDarkening;
        int hits;
        int misses;
        boolean confirmed;

        Candidate(Blob blob) {
            this.box = blob.box();
            this.meanDarkening = blob.meanDarkening();
            this.hits = 1;
        }
    }

    private final SandChangeAnalyzer analyzer = new SandChangeAnalyzer();
    private final List<Candidate> candidates = new ArrayList<>();
    private List<BoundingBox> confirmedBoxes = List.of();

    /** New visit: forgets the previous visit's candidates. */
    public void reset() {
        candidates.clear();
        confirmedBoxes = List.of();
    }

    /** Spots already confirmed in this visit (to draw on the video). */
    public List<BoundingBox> confirmedBoxes() {
        return confirmedBoxes;
    }

    /**
     * @param subjects boxes of the cat (which defines "near") and of people/other animals
     * @return spots confirmed for the first time on this reading
     */
    public List<Sighting> observe(GrayImage before, ColorImage colorBefore, GrayImage now, ColorImage colorNow,
                                  SurfacePolygon sand, List<BoundingBox> subjects, Instant at) {
        List<BoundingBox> occluders = subjects.stream()
                .map(b -> b.expanded(Math.max(b.width(), b.height()) * OCCLUDER_MARGIN_FRACTION))
                .toList();
        SandChangeAnalyzer.Result result = analyzer.analyze(before, now, sand, colorBefore, colorNow, occluders);

        // At night (no color) poop and the exposed steel look the same - almost
        // black - and the analyzer marks both as exposed floor. For this watcher,
        // at night, an almost-black spot near the cat counts.
        List<Blob> feces = result.blobs().stream()
                .filter(b -> b.kind() == Blob.Kind.FECES
                        || (!result.colorUsed() && b.kind() == Blob.Kind.EXPOSED_FLOOR))
                .filter(b -> nearAnySubject(b.box(), subjects))
                .toList();

        List<Candidate> seen = new ArrayList<>();
        for (Blob blob : feces) {
            Candidate match = nearest(blob.box());
            if (match == null || seen.contains(match)) {
                Candidate fresh = new Candidate(blob);
                candidates.add(fresh);
                seen.add(fresh);
                continue;
            }
            match.box = blob.box();
            match.meanDarkening = blob.meanDarkening();
            match.hits++;
            match.misses = 0;
            seen.add(match);
        }

        // Not seen on this reading: it may just be covered by the cat. Forgotten after MAX_MISSES.
        candidates.removeIf(c -> !seen.contains(c) && !c.confirmed && ++c.misses > MAX_MISSES);

        int required = result.colorUsed() ? REQUIRED_HITS_WITH_COLOR : REQUIRED_HITS_WITHOUT_COLOR;
        List<Sighting> confirmedNow = new ArrayList<>();
        for (Candidate c : candidates) {
            if (!c.confirmed && c.hits >= required) {
                c.confirmed = true;
                confirmedNow.add(new Sighting(c.box, c.meanDarkening, result.colorUsed(), c.hits));
            }
        }
        confirmedBoxes = candidates.stream().filter(c -> c.confirmed).map(c -> c.box).toList();
        return confirmedNow;
    }

    private Candidate nearest(BoundingBox box) {
        Point2D center = box.centroid();
        Candidate best = null;
        double bestDistance = MATCH_DISTANCE_PX;
        for (Candidate c : candidates) {
            double distance = distance(center, c.box.centroid());
            if (distance <= bestDistance) {
                bestDistance = distance;
                best = c;
            }
        }
        return best;
    }

    private static boolean nearAnySubject(BoundingBox blob, List<BoundingBox> subjects) {
        Point2D center = blob.centroid();
        for (BoundingBox subject : subjects) {
            double reach = Math.max(subject.width(), subject.height()) * NEAR_SUBJECT_FRACTION;
            if (subject.expanded(reach).contains(center)) {
                return true;
            }
        }
        return false;
    }

    private static double distance(Point2D a, Point2D b) {
        return Math.hypot(a.x() - b.x(), a.y() - b.y());
    }
}
