package com.catwatcher.domain.entity;

import java.util.List;
import java.util.Optional;

/**
 * Config of a camera dedicated to the litter box (tight framing, from above).
 * Present in the YAML = monitoring on for that camera.
 *
 * Without {@code sandArea}, the whole frame is the zone ("cat detected" = "cat
 * in the box"). With it, only the cat over the sand counts - needed when the
 * framing catches more (the mat next to it) - and it turns on the before x
 * after sand comparison of each visit (see SandAnalysis). Points in pixels of
 * the working frame (960 wide).
 */
public record LitterBoxConfig(
        /** Watched class (CAT normally). */
        ObjectClass subject,
        /** Presences shorter than this are detection noise, not a visit. */
        long minVisitSeconds,
        /** Absence tolerated inside a visit before deciding the animal left. */
        long absenceGraceSeconds,
        /** Number of visits within the window that raises the frequency alert. */
        int frequencyAlertVisits,
        /** Frequency alert window, in minutes. */
        long frequencyAlertWindowMinutes,
        /**
         * The sand surface. Defines presence (cat's center over it, with some
         * slack) and the before x after analysis. Absent = whole frame, no analysis.
         */
        List<Point2D> sandArea,
        /**
         * The cat's habit: digging down to the box floor means poop (it covers
         * poop eagerly; pee it barely covers). With this on, an exposed floor
         * after the visit counts as poop. Absent/false = only the visible spot.
         */
        Boolean digToFloorMeansFeces,
        /**
         * EXPERIMENTAL: during the visit, compares the visible sand (outside the
         * cat) with the before photo, looking for poop in the seconds before it
         * gets covered. Records "poop seen" on the visit and saves the frames, but
         * does not change the daily count. Absent/false = off.
         */
        Boolean watchDuringVisit,
        /**
         * Inferences per second while a visit is open (poop stays exposed for
         * 1-3 s). Absent = uses the camera's detectionFps.
         */
        Double visitDetectionFps
) {

    public boolean watchDuringVisitOrDefault() {
        return Boolean.TRUE.equals(watchDuringVisit);
    }

    public boolean digToFloorMeansFecesOrDefault() {
        return Boolean.TRUE.equals(digToFloorMeansFeces);
    }

    public Optional<SurfacePolygon> sandPolygon() {
        return sandArea == null || sandArea.isEmpty() ? Optional.empty() : Optional.of(new SurfacePolygon(sandArea));
    }

    public ObjectClass subjectOrDefault() {
        return subject == null ? ObjectClass.CAT : subject;
    }

    public long minVisitSecondsOrDefault() {
        return minVisitSeconds > 0 ? minVisitSeconds : 5;
    }

    public long absenceGraceSecondsOrDefault() {
        // 30s: with 5s, a cat sitting still in the box (which the detector loses) became several visits.
        return absenceGraceSeconds > 0 ? absenceGraceSeconds : 30;
    }

    public int frequencyAlertVisitsOrDefault() {
        return frequencyAlertVisits > 0 ? frequencyAlertVisits : 3;
    }

    public long frequencyAlertWindowMinutesOrDefault() {
        return frequencyAlertWindowMinutes > 0 ? frequencyAlertWindowMinutes : 30;
    }
}
