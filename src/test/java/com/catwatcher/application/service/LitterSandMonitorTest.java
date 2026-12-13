package com.catwatcher.application.service;

import com.catwatcher.application.service.SandChangeAnalyzer.GrayImage;
import com.catwatcher.domain.entity.BoundingBox;
import com.catwatcher.domain.entity.LitterBoxConfig;
import com.catwatcher.domain.entity.LitterBoxVisit;
import com.catwatcher.domain.entity.ObjectClass;
import com.catwatcher.domain.entity.Point2D;
import com.catwatcher.domain.entity.SandAnalysis;
import com.catwatcher.domain.entity.SurfacePolygon;
import com.catwatcher.domain.entity.TrackedObject;
import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.Point;
import org.bytedeco.opencv.opencv_core.Scalar;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.bytedeco.opencv.global.opencv_core.CV_8UC3;
import static org.bytedeco.opencv.global.opencv_imgproc.rectangle;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LitterSandMonitorTest {

    @Test
    void averageOfEmptyFramesSmoothsSensorNoise() {
        GrayImage a = new GrayImage(2, 1, new byte[]{(byte) 100, (byte) 200});
        GrayImage b = new GrayImage(2, 1, new byte[]{(byte) 104, (byte) 210});
        GrayImage c = new GrayImage(2, 1, new byte[]{(byte) 96, (byte) 205});

        GrayImage mean = LitterSandMonitor.average(List.of(a, b, c));

        assertEquals(100, mean.at(0, 0));
        assertEquals(205, mean.at(1, 0));
    }

    private static final List<Point2D> SAND_POINTS = List.of(
            new Point2D(418, 113), new Point2D(702, 134), new Point2D(733, 350), new Point2D(430, 356));
    private static final Instant T0 = Instant.parse("2026-12-12T21:00:00Z");

    /** Empty box (yellowish sand); with {@code catX >= 0}, a dark orange cat on it. */
    private static Mat frame(int catX) {
        Mat mat = new Mat(540, 960, CV_8UC3, new Scalar(110, 175, 200, 0));
        if (catX >= 0) {
            rectangle(mat, new Point(catX, 150), new Point(catX + 200, 300), new Scalar(40, 90, 170, 0), -1, 8, 0);
        }
        return mat;
    }

    private static TrackedObject cat(Instant at) {
        return new TrackedObject(1, "cam-03", ObjectClass.CAT, new Point2D(560, 230),
                new BoundingBox(460, 150, 200, 150), at);
    }

    /** One reading, in FrameIngestionService order. */
    private static Optional<SandAnalysis> reading(LitterSandMonitor monitor, LitterBoxAnalyzer visits,
                                                  Mat frame, List<TrackedObject> tracks, Instant at) {
        boolean occupied = monitor.observeSand(frame, tracks, at);
        visits.update(tracks, 960, at, occupied);
        return monitor.update(frame, tracks, visits, at);
    }

    /**
     * Real case: the detector lost the cat curled up in the box for far longer
     * than the grace period. The visit must not close, and the "after" photo
     * must not include the cat (its body became a "pee spot").
     */
    @Test
    void catTheDetectorLosesInTheBoxNeitherSplitsTheVisitNorEntersTheAfterPhoto(@TempDir Path dir) {
        LitterBoxAnalyzer visits = new LitterBoxAnalyzer("cam-03",
                new LitterBoxConfig(ObjectClass.CAT, 5, 5, 3, 30, SAND_POINTS, null, null, null));
        LitterSandMonitor monitor = new LitterSandMonitor(new SurfacePolygon(SAND_POINTS), dir, false);

        int second = 0;
        for (; second < 40; second++) { // empty box: reference
            reading(monitor, visits, frame(-1), List.of(), T0.plusSeconds(second));
        }
        for (; second < 50; second++) { // cat seen
            reading(monitor, visits, frame(460), List.of(cat(T0.plusSeconds(second))), T0.plusSeconds(second));
        }
        for (; second < 170; second++) { // detector loses it for 2 min; it stays, moving now and then
            int x = second % 20 < 10 ? 460 : 470;
            Optional<SandAnalysis> analysis = reading(monitor, visits, frame(x), List.of(), T0.plusSeconds(second));
            assertTrue(analysis.isEmpty(), "must not analyze with the cat on the sand (second " + second + ")");
        }
        assertEquals(0, visits.visits().size(), "the visit stays open while the sand shows the cat");

        Optional<SandAnalysis> result = Optional.empty();
        for (; second < 260 && result.isEmpty(); second++) { // it left
            result = reading(monitor, visits, frame(-1), List.of(), T0.plusSeconds(second));
        }
        assertEquals(1, visits.visits().size(), "one trip to the box, one visit");
        LitterBoxVisit visit = visits.visits().getFirst();
        assertTrue(visit.totalSeconds() >= 120, "lasted from the first to the last sign: " + visit.totalSeconds());
        assertTrue(result.isPresent(), "analysis done after it left");
        assertEquals(0, result.get().urineLikeBlobs(), "the cat did not get into the photo: " + result.get().note());
    }
}
