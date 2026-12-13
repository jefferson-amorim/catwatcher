package com.catwatcher.application.service;

import com.catwatcher.domain.entity.Point2D;
import com.catwatcher.domain.entity.SurfacePolygon;
import org.bytedeco.opencv.opencv_core.Mat;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.bytedeco.opencv.global.opencv_imgcodecs.imread;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Real night calibration (infrared, lights off): sand dug by hand until the
 * stainless steel floor showed. Without color the steel looks almost black
 * (~37% of the sand brightness) and came out as "pee". Images in data/
 * (outside git): without them the test is skipped.
 */
class LitterNightInoxTest {
    // Two real night calibrations: exposed stainless floor and water (simulates pee).

    private static final Path BEFORE = Path.of("data/litterbox/cam-03/20261212-002105-night-steel-before.jpg");
    private static final Path AFTER = Path.of("data/litterbox/cam-03/20261212-002105-night-steel-after.jpg");
    private static final SurfacePolygon SAND = new SurfacePolygon(List.of(
            new Point2D(418, 113), new Point2D(702, 134), new Point2D(733, 350), new Point2D(430, 356)));

    @Test
    void holeToTheStainlessFloorAtNightIsNotUrine() {
        assumeTrue(Files.exists(BEFORE) && Files.exists(AFTER), "night calibration images missing");
        Mat before = imread(BEFORE.toString());
        Mat after = imread(AFTER.toString());
        SandChangeAnalyzer.Result result = new SandChangeAnalyzer().analyze(
                LitterSandMonitor.toGray(before), LitterSandMonitor.toGray(after), SAND,
                LitterSandMonitor.toHueSaturation(before), LitterSandMonitor.toHueSaturation(after), List.of());
        System.out.println("NIGHT -> " + result.analysis().verdict() + " | " + result.analysis().note());

        assertEquals(0, result.count(SandChangeAnalyzer.Blob.Kind.URINE), "the hole is not pee");
        assertEquals(1, result.count(SandChangeAnalyzer.Blob.Kind.EXPOSED_FLOOR), "stainless floor exposed");
    }

    private static final Path WATER_BEFORE = Path.of("data/litterbox/cam-03/20261212-003446-night-water-before.jpg");
    private static final Path WATER_AFTER = Path.of("data/litterbox/cam-03/20261212-003446-night-water-after.jpg");

    /** Real calibration: water poured on the sand at night (simulates pee). */
    @Test
    void waterOnSandAtNightIsUrine() {
        assumeTrue(Files.exists(WATER_BEFORE) && Files.exists(WATER_AFTER), "water calibration images missing");
        Mat before = imread(WATER_BEFORE.toString());
        Mat after = imread(WATER_AFTER.toString());
        SandChangeAnalyzer.Result result = new SandChangeAnalyzer().analyze(
                LitterSandMonitor.toGray(before), LitterSandMonitor.toGray(after), SAND,
                LitterSandMonitor.toHueSaturation(before), LitterSandMonitor.toHueSaturation(after), List.of());
        System.out.println("WATER -> " + result.analysis().verdict() + " | " + result.analysis().note());

        // Only ~11 levels darker in IR: with the daytime threshold (28) it went unnoticed.
        assertEquals(com.catwatcher.domain.entity.SandAnalysis.Verdict.URINE_LIKELY, result.analysis().verdict());
        assertEquals(1, result.blobs().size(), "only the water spot");
    }

    /** The same water 5 min later: the spot shrank (it drains to the floor) and still counts. */
    @Test
    void waterFiveMinutesLaterIsStillUrine() {
        Path later = Path.of("data/litterbox/cam-03/20261212-003446-night-water-after-5min.jpg");
        assumeTrue(Files.exists(WATER_BEFORE) && Files.exists(later), "water calibration images missing");
        Mat before = imread(WATER_BEFORE.toString());
        Mat after = imread(later.toString());
        SandChangeAnalyzer.Result result = new SandChangeAnalyzer().analyze(
                LitterSandMonitor.toGray(before), LitterSandMonitor.toGray(after), SAND,
                LitterSandMonitor.toHueSaturation(before), LitterSandMonitor.toHueSaturation(after), List.of());
        System.out.println("WATER 5MIN -> " + result.analysis().verdict() + " | " + result.analysis().note());
        assertEquals(com.catwatcher.domain.entity.SandAnalysis.Verdict.URINE_LIKELY, result.analysis().verdict());
    }
}
