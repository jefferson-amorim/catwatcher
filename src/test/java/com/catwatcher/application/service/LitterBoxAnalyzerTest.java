package com.catwatcher.application.service;

import com.catwatcher.domain.entity.BoundingBox;
import com.catwatcher.domain.entity.LitterBoxConfig;
import com.catwatcher.domain.entity.LitterBoxVisit;
import com.catwatcher.domain.entity.SandAnalysis;
import com.catwatcher.domain.entity.ObjectClass;
import com.catwatcher.domain.entity.Point2D;
import com.catwatcher.domain.entity.PetEvent;
import com.catwatcher.domain.entity.PetEventType;
import com.catwatcher.domain.entity.TrackedObject;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LitterBoxAnalyzerTest {

    private static final Instant T0 = Instant.EPOCH;
    private static final String CAMERA = "cam-litter";
    private static final int FRAME_WIDTH = 640;

    /** minVisit 5s, absence grace 5s, alert at 3 visits / 30 min. */
    private final LitterBoxConfig config = new LitterBoxConfig(ObjectClass.CAT, 5, 5, 3, 30, null, null, null, null);

    private TrackedObject cat(long trackId, double x, double y, Instant at) {
        return new TrackedObject(trackId, CAMERA, ObjectClass.CAT, new Point2D(x, y),
                new BoundingBox(x - 30, y - 30, 60, 60), at);
    }

    private void observe(TrackedObject cat, double x, double y, Instant at) {
        cat.addObservation(new Point2D(x, y), new BoundingBox(x - 30, y - 30, 60, 60), at);
    }

    @Test
    void registersVisitWithStationaryPhaseWhenCatStaysStill() {
        LitterBoxAnalyzer analyzer = new LitterBoxAnalyzer(CAMERA, config);
        TrackedObject cat = cat(1, 300, 300, T0);

        analyzer.update(List.of(cat), FRAME_WIDTH, T0);
        for (int second = 1; second <= 20; second++) {
            observe(cat, 300, 300, T0.plusSeconds(second)); // still: eliminating
            analyzer.update(List.of(cat), FRAME_WIDTH, T0.plusSeconds(second));
        }
        // cat leaves: absence beyond the grace period closes the visit
        analyzer.update(List.of(), FRAME_WIDTH, T0.plusSeconds(26));

        List<LitterBoxVisit> visits = analyzer.visits();
        assertEquals(1, visits.size());
        LitterBoxVisit visit = visits.get(0);
        assertEquals(20.0, visit.totalSeconds(), 0.5);
        assertTrue(visit.stationarySeconds() > 15,
                "expected most of the visit to be still, was " + visit.stationarySeconds());
    }

    /**
     * Real case: the cat stayed curled up in the box for ~3 min and the detector
     * lost it for much longer than the grace period. The image (occupied sand)
     * keeps the visit open: one trip, not three.
     */
    @Test
    void catLostByTheDetectorButSeenInTheSandIsOneVisit() {
        LitterBoxAnalyzer analyzer = new LitterBoxAnalyzer(CAMERA, config);
        TrackedObject cat = cat(1, 300, 300, T0);
        analyzer.update(List.of(cat), FRAME_WIDTH, T0);
        for (int second = 1; second <= 10; second++) {
            observe(cat, 300, 300, T0.plusSeconds(second));
            analyzer.update(List.of(cat), FRAME_WIDTH, T0.plusSeconds(second));
        }
        for (int second = 11; second <= 70; second++) {
            analyzer.update(List.of(), FRAME_WIDTH, T0.plusSeconds(second), true);
        }
        TrackedObject again = cat(2, 310, 300, T0.plusSeconds(71));
        for (int second = 71; second <= 80; second++) {
            observe(again, 310, 300, T0.plusSeconds(second));
            analyzer.update(List.of(again), FRAME_WIDTH, T0.plusSeconds(second));
        }
        analyzer.update(List.of(), FRAME_WIDTH, T0.plusSeconds(90), false);

        assertEquals(1, analyzer.visits().size());
        assertEquals(80.0, analyzer.visits().getFirst().totalSeconds(), 0.5);
    }

    @Test
    void absenceGraceDefaultsTo30Seconds() {
        assertEquals(30, new LitterBoxConfig(ObjectClass.CAT, 0, 0, 0, 0, null, null, null, null)
                .absenceGraceSecondsOrDefault());
    }

    @Test
    void classifiesBackAndForthMovementAsDigging() {
        LitterBoxAnalyzer analyzer = new LitterBoxAnalyzer(CAMERA, config);
        TrackedObject cat = cat(1, 300, 300, T0);
        analyzer.update(List.of(cat), FRAME_WIDTH, T0);

        // back and forth in place: long path, net displacement ~zero
        for (int step = 1; step <= 40; step++) {
            double x = 300 + (step % 2 == 0 ? 12 : -12);
            Instant at = T0.plusMillis(step * 250L);
            observe(cat, x, 300, at);
            analyzer.update(List.of(cat), FRAME_WIDTH, at);
        }
        analyzer.update(List.of(), FRAME_WIDTH, T0.plusSeconds(16));

        List<LitterBoxVisit> visits = analyzer.visits();
        assertEquals(1, visits.size());
        assertTrue(visits.get(0).diggingSeconds() > 5,
                "expected an agitated (digging) phase, was " + visits.get(0).diggingSeconds());
    }

    @Test
    void ignoresPresenceShorterThanMinimumVisit() {
        LitterBoxAnalyzer analyzer = new LitterBoxAnalyzer(CAMERA, config);
        TrackedObject cat = cat(1, 300, 300, T0);

        analyzer.update(List.of(cat), FRAME_WIDTH, T0);
        observe(cat, 300, 300, T0.plusSeconds(2));
        analyzer.update(List.of(cat), FRAME_WIDTH, T0.plusSeconds(2)); // only 2s: noise
        analyzer.update(List.of(), FRAME_WIDTH, T0.plusSeconds(10));

        assertTrue(analyzer.visits().isEmpty(), "short presence should not become a visit");
    }

    @Test
    void briefAbsenceDoesNotSplitVisitInTwo() {
        LitterBoxAnalyzer analyzer = new LitterBoxAnalyzer(CAMERA, config);
        TrackedObject cat = cat(1, 300, 300, T0);
        analyzer.update(List.of(cat), FRAME_WIDTH, T0);

        for (int second = 1; second <= 10; second++) {
            observe(cat, 300, 300, T0.plusSeconds(second));
            analyzer.update(List.of(cat), FRAME_WIDTH, T0.plusSeconds(second));
        }
        // detection drops for 3s (below the 5s grace) and then comes back
        analyzer.update(List.of(), FRAME_WIDTH, T0.plusSeconds(12));
        for (int second = 13; second <= 20; second++) {
            observe(cat, 300, 300, T0.plusSeconds(second));
            analyzer.update(List.of(cat), FRAME_WIDTH, T0.plusSeconds(second));
        }
        analyzer.update(List.of(), FRAME_WIDTH, T0.plusSeconds(30));

        assertEquals(1, analyzer.visits().size(), "a brief detection gap should not split the visit in two");
    }

    @Test
    void emitsFrequencyAlertAfterClusteredVisits() {
        LitterBoxAnalyzer analyzer = new LitterBoxAnalyzer(CAMERA, config);
        List<PetEvent> allEvents = new java.util.ArrayList<>();

        // three ~10s visits within the 30 min window
        for (int visitIndex = 0; visitIndex < 3; visitIndex++) {
            Instant visitStart = T0.plusSeconds(visitIndex * 300L);
            TrackedObject cat = cat(visitIndex + 1, 300, 300, visitStart);
            analyzer.update(List.of(cat), FRAME_WIDTH, visitStart);
            for (int second = 1; second <= 10; second++) {
                Instant at = visitStart.plusSeconds(second);
                observe(cat, 300, 300, at);
                analyzer.update(List.of(cat), FRAME_WIDTH, at);
            }
            allEvents.addAll(analyzer.update(List.of(), FRAME_WIDTH, visitStart.plusSeconds(20)));
        }

        assertEquals(3, analyzer.visits().size());
        assertEquals(1, allEvents.size(), "expected one frequency alert");
        assertEquals(PetEventType.LITTER_BOX_FREQUENCY, allEvents.get(0).type());
    }

    /** Real sand outline from a litter-box camera; the mat is to the left (x ~140-345). */
    private final LitterBoxConfig withSand = new LitterBoxConfig(ObjectClass.CAT, 5, 5, 3, 30, List.of(
            new Point2D(418, 113), new Point2D(702, 134), new Point2D(733, 350), new Point2D(430, 356)), null, null, null);

    @Test
    void catOnSandCountsEvenWhenDetectedAsDog() {
        LitterBoxAnalyzer analyzer = new LitterBoxAnalyzer(CAMERA, withSand);
        TrackedObject pet = new TrackedObject(1, CAMERA, ObjectClass.DOG, new Point2D(560, 240),
                new BoundingBox(530, 210, 60, 60), T0);
        for (int second = 0; second <= 8; second++) {
            analyzer.update(List.of(pet), 960, T0.plusSeconds(second));
        }
        analyzer.update(List.of(), 960, T0.plusSeconds(15));

        assertEquals(1, analyzer.visits().size());
        assertTrue(analyzer.pendingSandAnalysis().isPresent(), "visit awaits the sand analysis");
    }

    @Test
    void dailyCountsComeFromSandVerdicts() {
        LitterBoxAnalyzer analyzer = new LitterBoxAnalyzer(CAMERA, withSand);
        Instant day = Instant.parse("2026-12-11T15:00:00Z");
        SandAnalysis.Verdict[] verdicts = {SandAnalysis.Verdict.URINE_LIKELY,
                SandAnalysis.Verdict.URINE_AND_FECES_LIKELY, SandAnalysis.Verdict.COVERED_NOT_VISIBLE};
        for (int v = 0; v < verdicts.length; v++) {
            Instant start = day.plusSeconds(v * 600L);
            TrackedObject pet = new TrackedObject(v + 1, CAMERA, ObjectClass.CAT, new Point2D(560, 240),
                    new BoundingBox(530, 210, 60, 60), start);
            for (int second = 0; second <= 8; second++) {
                analyzer.update(List.of(pet), 960, start.plusSeconds(second));
            }
            analyzer.update(List.of(), 960, start.plusSeconds(15));
            LitterBoxVisit visit = analyzer.pendingSandAnalysis().orElseThrow();
            analyzer.attachSandAnalysis(visit.start(), new SandAnalysis(verdicts[v], 0, 0, 0, 0, 0, "", null, null, null));
        }

        LitterBoxAnalyzer.DailyCounts counts = analyzer.todayCounts(day.plusSeconds(3600));
        assertEquals(3, counts.visits());
        assertEquals(2, counts.urine());
        assertEquals(1, counts.feces());
        assertEquals(1, counts.coveredNotVisible());
    }

    @Test
    void trackIdChangesDuringDiggingKeepOneVisit() {
        LitterBoxAnalyzer analyzer = new LitterBoxAnalyzer(CAMERA, withSand);
        // Observed in practice: the tracker recreated the cat 4 times in an 80s visit.
        long[] trackIds = {3, 3, 4, 4, 4, 8, 9, 9, 9, 9};
        for (int second = 0; second < trackIds.length * 8; second++) {
            long id = trackIds[second / 8];
            TrackedObject pet = new TrackedObject(id, CAMERA, ObjectClass.CAT, new Point2D(560, 240),
                    new BoundingBox(530, 210, 60, 60), T0.plusSeconds(second));
            analyzer.update(List.of(pet), 960, T0.plusSeconds(second));
        }
        analyzer.update(List.of(), 960, T0.plusSeconds(90));

        assertEquals(1, analyzer.visits().size());
        assertTrue(analyzer.visits().getFirst().totalSeconds() >= 75);
    }

    @Test
    void catOnTheMatBesideTheBoxIsNotAVisit() {
        LitterBoxAnalyzer analyzer = new LitterBoxAnalyzer(CAMERA, withSand);
        TrackedObject pet = new TrackedObject(1, CAMERA, ObjectClass.CAT, new Point2D(240, 240),
                new BoundingBox(210, 210, 60, 60), T0);
        for (int second = 0; second <= 8; second++) {
            analyzer.update(List.of(pet), 960, T0.plusSeconds(second));
        }
        analyzer.update(List.of(), 960, T0.plusSeconds(15));

        assertTrue(analyzer.visits().isEmpty());
    }

    @Test
    void confirmedVisitLogsOneVisitEventWhileTheCatIsStillThere() {
        LitterBoxAnalyzer analyzer = new LitterBoxAnalyzer(CAMERA, withSand);
        TrackedObject pet = new TrackedObject(1, CAMERA, ObjectClass.CAT, new Point2D(560, 240),
                new BoundingBox(530, 210, 60, 60), T0);
        List<com.catwatcher.domain.entity.PetEvent> events = new java.util.ArrayList<>();
        for (int second = 0; second <= 30; second++) {
            events.addAll(analyzer.update(List.of(pet), 960, T0.plusSeconds(second)));
        }
        assertEquals(1, events.size());
        assertEquals(PetEventType.LITTER_BOX_VISIT, events.getFirst().type());
        assertEquals(T0.plusSeconds(5), events.getFirst().timestamp(), "once minVisitSeconds is reached");
    }
}
