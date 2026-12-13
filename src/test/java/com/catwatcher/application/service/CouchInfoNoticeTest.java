package com.catwatcher.application.service;

import com.catwatcher.domain.entity.DetectedObject;
import com.catwatcher.domain.entity.FixedSurface;
import com.catwatcher.domain.entity.ObjectClass;
import com.catwatcher.domain.entity.Point2D;
import com.catwatcher.domain.entity.PetEvent;
import com.catwatcher.domain.entity.SurfaceRule;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Living room couch: seat and backrest marked by hand, informational notice. */
class CouchInfoNoticeTest {

    private static final String CAMERA = "cam-living-room";
    private static final Instant T0 = Instant.EPOCH;

    private static final FixedSurface SEAT = new FixedSurface(ObjectClass.COUCH, null, List.of(
            new Point2D(100, 242), new Point2D(200, 240), new Point2D(208, 287), new Point2D(82, 287)));
    private static final FixedSurface BACKREST = new FixedSurface(ObjectClass.COUCH_BACKREST, null, List.of(
            new Point2D(63, 162), new Point2D(233, 162), new Point2D(231, 187), new Point2D(63, 188)));

    private final SceneMap scene = new SceneMap(CAMERA, List.of(), List.of(SEAT, BACKREST));

    private BehaviorAnalyzer analyzer() {
        return new BehaviorAnalyzer(CAMERA,
                List.of(new SurfaceRule(ObjectClass.CAT, ObjectClass.DINING_TABLE, 2)),
                List.of(new SurfaceRule(ObjectClass.CAT, ObjectClass.COUCH, 2),
                        new SurfaceRule(ObjectClass.CAT, ObjectClass.COUCH_BACKREST, 2)));
    }

    /** Runs 4s with the pet still, bottom of the box at (cx, bottom). */
    private List<PetEvent> run(BehaviorAnalyzer analyzer, double cx, double bottom, ObjectClass label) {
        CentroidTracker tracker = new CentroidTracker(CAMERA);
        List<PetEvent> events = new ArrayList<>();
        for (int second = 0; second <= 4; second++) {
            Instant now = T0.plusSeconds(second);
            DetectedObject pet = new DetectedObject(label, 0.6, cx - 25, bottom - 40, 50, 40);
            events.addAll(analyzer.update(tracker.update(List.of(pet), now), scene, 960, now));
        }
        return events;
    }

    @Test
    void catOnSeatShowsInfoNoticeAndLogsOneInfoEvent() {
        BehaviorAnalyzer analyzer = analyzer();
        List<PetEvent> events = run(analyzer, 150, 270, ObjectClass.CAT);

        assertEquals(1, events.size(), "one notice event at the start of the episode, for the log");
        assertEquals(com.catwatcher.domain.entity.PetEventType.PET_ON_SURFACE, events.getFirst().type());
        assertEquals("CAT ON THE COUCH", events.getFirst().details());
        assertEquals(1, analyzer.activeAlerts().size());
        BehaviorAnalyzer.ActiveAlert notice = analyzer.activeAlerts().getFirst();
        assertEquals(BehaviorAnalyzer.AlertLevel.INFO, notice.level());
        assertTrue(notice.message().startsWith("CAT ON THE COUCH ("), notice.message());
    }

    @Test
    void catOnBackrestAlsoCountsAsOnTheCouch() {
        BehaviorAnalyzer analyzer = analyzer();
        run(analyzer, 150, 178, ObjectClass.DOG);

        assertEquals(1, analyzer.activeAlerts().size());
        BehaviorAnalyzer.ActiveAlert notice = analyzer.activeAlerts().getFirst();
        assertEquals(BehaviorAnalyzer.AlertLevel.INFO, notice.level());
        assertTrue(notice.message().startsWith("CAT ON THE COUCH (BACKREST)"), notice.message());
    }

    @Test
    void catOnFloorInFrontOfCouchIsNotOnIt() {
        BehaviorAnalyzer analyzer = analyzer();
        run(analyzer, 150, 345, ObjectClass.CAT);

        assertTrue(analyzer.activeAlerts().isEmpty());
    }
}
