package com.catwatcher.application.service;

import com.catwatcher.domain.entity.BoundingBox;
import com.catwatcher.domain.entity.DetectedObject;
import com.catwatcher.domain.entity.FixedSurface;
import com.catwatcher.domain.entity.ObjectClass;
import com.catwatcher.domain.entity.PetEvent;
import com.catwatcher.domain.entity.SurfaceRule;
import com.catwatcher.domain.entity.TrackedObject;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cat on the table, with the detector flipping the label between CAT and DOG
 * every frame (YOLO behavior observed on a living room camera).
 */
class ForbiddenSurfaceAlertTest {

    private static final String CAMERA = "cam-living-room";
    private static final Instant T0 = Instant.EPOCH;
    private static final int FRAME_WIDTH = 960;

    /** Table in the middle of the frame; the top is at y=300. */
    private static final DetectedObject TABLE = new DetectedObject(ObjectClass.DINING_TABLE, 0.9, 300, 300, 360, 160);

    /** Cat on the tabletop: bottom of the box (contact point) inside the table. */
    private static DetectedObject petOnTable(ObjectClass label) {
        return new DetectedObject(label, 0.7, 440, 260, 80, 60);
    }

    private SceneMap stableSceneWithTable() {
        SceneMap scene = new SceneMap(CAMERA, List.of(ObjectClass.DINING_TABLE));
        for (int i = 0; i < 20; i++) {
            scene.update(List.of(TABLE), T0);
        }
        return scene;
    }

    @Test
    void alertsWhenCatOnTableEvenIfDetectorKeepsCallingItDog() {
        SceneMap scene = stableSceneWithTable();
        CentroidTracker tracker = new CentroidTracker(CAMERA);
        BehaviorAnalyzer analyzer = new BehaviorAnalyzer(CAMERA,
                List.of(new SurfaceRule(ObjectClass.CAT, ObjectClass.DINING_TABLE, 5)));

        List<PetEvent> events = new ArrayList<>();
        List<TrackedObject> tracks = List.of();
        for (int second = 0; second <= 6; second++) {
            ObjectClass label = second % 2 == 0 ? ObjectClass.CAT : ObjectClass.DOG;
            Instant now = T0.plusSeconds(second);
            tracks = tracker.update(List.of(petOnTable(label)), now);
            events.addAll(analyzer.update(tracks, scene, FRAME_WIDTH, now));
        }

        assertEquals(1, tracks.size(), "a CAT/DOG flip must not open a new track");
        assertEquals(1, events.size(), "forbidden surface event after 5s");
        assertEquals(1, analyzer.activeAlerts().size());
        assertTrue(analyzer.activeAlerts().getFirst().message().startsWith("ALERT: CAT ON THE TABLE"),
                analyzer.activeAlerts().getFirst().message());
    }

    @Test
    void fixedSurfaceWorksWithoutAnyTableDetection() {
        // Table marked by hand; the detector never recognizes it (a real night case).
        SceneMap scene = new SceneMap(CAMERA, List.of(ObjectClass.DINING_TABLE),
                List.of(new FixedSurface(ObjectClass.DINING_TABLE, new BoundingBox(300, 250, 360, 80), null)));
        // A table detection with another box is ignored: the fixed one wins.
        scene.update(List.of(new DetectedObject(ObjectClass.DINING_TABLE, 0.9, 0, 0, 100, 100)), T0);
        assertEquals(1, scene.stableObjects().size());

        CentroidTracker tracker = new CentroidTracker(CAMERA);
        BehaviorAnalyzer analyzer = new BehaviorAnalyzer(CAMERA,
                List.of(new SurfaceRule(ObjectClass.CAT, ObjectClass.DINING_TABLE, 2)));
        for (int second = 0; second <= 3; second++) {
            Instant now = T0.plusSeconds(second);
            analyzer.update(tracker.update(List.of(petOnTable(ObjectClass.CAT)), now), scene, FRAME_WIDTH, now);
        }
        assertEquals(1, analyzer.activeAlerts().size());

        // Cat on the floor, in front of the table: outside the marked top.
        CentroidTracker floorTracker = new CentroidTracker(CAMERA);
        BehaviorAnalyzer floorAnalyzer = new BehaviorAnalyzer(CAMERA,
                List.of(new SurfaceRule(ObjectClass.CAT, ObjectClass.DINING_TABLE, 2)));
        for (int second = 0; second <= 3; second++) {
            Instant now = T0.plusSeconds(second);
            DetectedObject onFloor = new DetectedObject(ObjectClass.CAT, 0.7, 440, 400, 80, 60);
            floorAnalyzer.update(floorTracker.update(List.of(onFloor), now), scene, FRAME_WIDTH, now);
        }
        assertTrue(floorAnalyzer.activeAlerts().isEmpty());
    }

    @Test
    void noAlertBeforeRuleTime() {
        SceneMap scene = stableSceneWithTable();
        CentroidTracker tracker = new CentroidTracker(CAMERA);
        BehaviorAnalyzer analyzer = new BehaviorAnalyzer(CAMERA,
                List.of(new SurfaceRule(ObjectClass.CAT, ObjectClass.DINING_TABLE, 5)));

        for (int second = 0; second <= 3; second++) {
            Instant now = T0.plusSeconds(second);
            analyzer.update(tracker.update(List.of(petOnTable(ObjectClass.DOG)), now), scene, FRAME_WIDTH, now);
        }

        assertTrue(analyzer.activeAlerts().isEmpty());
    }

    @Test
    void alertClearsWhenPetLeavesTable() {
        SceneMap scene = stableSceneWithTable();
        CentroidTracker tracker = new CentroidTracker(CAMERA);
        BehaviorAnalyzer analyzer = new BehaviorAnalyzer(CAMERA,
                List.of(new SurfaceRule(ObjectClass.CAT, ObjectClass.DINING_TABLE, 5)));

        for (int second = 0; second <= 6; second++) {
            Instant now = T0.plusSeconds(second);
            analyzer.update(tracker.update(List.of(petOnTable(ObjectClass.CAT)), now), scene, FRAME_WIDTH, now);
        }
        assertEquals(1, analyzer.activeAlerts().size());

        // Goes down to the floor, in front of the table, in ~50px steps per reading
        // (as in the real video, where the track follows the motion).
        Instant now = T0.plusSeconds(6);
        for (int y = 310; y <= 560; y += 50) {
            now = now.plusMillis(200);
            DetectedObject moving = new DetectedObject(ObjectClass.CAT, 0.7, 440, y, 80, 60);
            analyzer.update(tracker.update(List.of(moving), now), scene, FRAME_WIDTH, now);
        }

        // Off the table, the alert stays on screen (without a box) for ALERT_HOLD...
        assertEquals(1, analyzer.activeAlerts().size());
        assertTrue(analyzer.activeAlerts().getFirst().subjectBox() == null);
        assertTrue(analyzer.activeAlerts().getFirst().message().contains("seen "),
                analyzer.activeAlerts().getFirst().message());

        // ...and goes away after it.
        Instant later = now.plusSeconds(25);
        analyzer.update(tracker.update(List.of(), later), scene, FRAME_WIDTH, later);
        assertTrue(analyzer.activeAlerts().isEmpty());
    }

    @Test
    void alertStaysVisibleThroughDetectionGaps() {
        SceneMap scene = stableSceneWithTable();
        CentroidTracker tracker = new CentroidTracker(CAMERA);
        BehaviorAnalyzer analyzer = new BehaviorAnalyzer(CAMERA,
                List.of(new SurfaceRule(ObjectClass.CAT, ObjectClass.DINING_TABLE, 2)));

        for (int second = 0; second <= 3; second++) {
            Instant now = T0.plusSeconds(second);
            analyzer.update(tracker.update(List.of(petOnTable(ObjectClass.DOG)), now), scene, FRAME_WIDTH, now);
        }
        // The detector loses the cat for 8s (infrared): the alert must not vanish.
        for (int second = 4; second <= 11; second++) {
            Instant now = T0.plusSeconds(second);
            analyzer.update(tracker.update(List.of(), now), scene, FRAME_WIDTH, now);
            assertEquals(1, analyzer.activeAlerts().size(), "alert vanished at second " + second);
        }
    }

    @Test
    void longStayOnTheTableIsOneEventPerEpisode() {
        BehaviorAnalyzer analyzer = new BehaviorAnalyzer(CAMERA,
                List.of(new SurfaceRule(ObjectClass.CAT, ObjectClass.DINING_TABLE, 2)));
        CentroidTracker tracker = new CentroidTracker(CAMERA);
        SceneMap scene = stableSceneWithTable();
        List<PetEvent> events = new ArrayList<>();
        for (int second = 0; second <= 180; second++) {
            Instant now = T0.plusSeconds(second);
            events.addAll(analyzer.update(tracker.update(List.of(petOnTable(ObjectClass.CAT)), now), scene, FRAME_WIDTH, now));
        }
        assertEquals(1, events.size(), "3 min on the table: one event, not one per minute");

        // Left (alert expires) and came back: new episode.
        for (int second = 181; second <= 215; second++) {
            Instant now = T0.plusSeconds(second);
            analyzer.update(tracker.update(List.of(), now), scene, FRAME_WIDTH, now);
        }
        for (int second = 216; second <= 222; second++) {
            Instant now = T0.plusSeconds(second);
            events.addAll(analyzer.update(tracker.update(List.of(petOnTable(ObjectClass.CAT)), now), scene, FRAME_WIDTH, now));
        }
        assertEquals(2, events.size());
    }
}
