package com.catwatcher.application.service;

import com.catwatcher.domain.entity.Point2D;
import com.catwatcher.domain.entity.SandAnalysis.Verdict;
import com.catwatcher.domain.entity.SurfacePolygon;
import org.bytedeco.opencv.opencv_core.Mat;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.bytedeco.opencv.global.opencv_imgcodecs.imread;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Real visit: the cat pooped and dug down to the stainless steel floor. The
 * first version called the hole pee. The images live in data/ (outside git):
 * without them the test is skipped.
 */
class LitterRealVisitTest {

    private static final Path BEFORE = Path.of("data/litterbox/cam-03/20261211-213729-before.jpg");
    private static final Path AFTER = Path.of("data/litterbox/cam-03/20261211-213729-after.jpg");
    private static final SurfacePolygon SAND = new SurfacePolygon(List.of(
            new Point2D(418, 113), new Point2D(702, 134), new Point2D(733, 350), new Point2D(430, 356)));

    @Test
    void holeToTheStainlessFloorIsNotUrine() {
        assumeTrue(Files.exists(BEFORE) && Files.exists(AFTER), "real visit images missing");
        Mat before = imread(BEFORE.toString());
        Mat after = imread(AFTER.toString());

        SandChangeAnalyzer.Result result = new SandChangeAnalyzer().analyze(
                LitterSandMonitor.toGray(before), LitterSandMonitor.toGray(after), SAND,
                LitterSandMonitor.toHueSaturation(before), LitterSandMonitor.toHueSaturation(after), List.of());
        System.out.println("real visit -> " + result.analysis().verdict() + " | " + result.analysis().note());

        assertEquals(0, result.count(SandChangeAnalyzer.Blob.Kind.URINE), "the hole is not pee");
        assertTrue(result.count(SandChangeAnalyzer.Blob.Kind.EXPOSED_FLOOR) > 0, "stainless floor exposed");
        assertEquals(Verdict.COVERED_NOT_VISIBLE, result.analysis().verdict());
    }
}
