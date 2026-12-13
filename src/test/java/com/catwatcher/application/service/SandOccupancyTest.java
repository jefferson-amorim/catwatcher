package com.catwatcher.application.service;

import com.catwatcher.application.service.SandChangeAnalyzer.GrayImage;
import com.catwatcher.domain.entity.Point2D;
import com.catwatcher.domain.entity.SurfacePolygon;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Random;

import static org.bytedeco.opencv.global.opencv_imgcodecs.imread;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class SandOccupancyTest {

    private static final SurfacePolygon SAND = new SurfacePolygon(List.of(
            new Point2D(418, 113), new Point2D(702, 134), new Point2D(733, 350), new Point2D(430, 356)));
    private static final int W = 960;
    private static final int H = 540;
    private static final Instant T0 = Instant.parse("2026-12-12T21:00:00Z");

    /** Smooth sand with sensor noise; {@code patches} = {x, y, w, h, brightness}. */
    private static GrayImage sand(long seed, int offset, int[]... patches) {
        Random random = new Random(seed);
        byte[] px = new byte[W * H];
        for (int i = 0; i < px.length; i++) {
            px[i] = (byte) Math.clamp(150 + offset + Math.round(random.nextGaussian() * 2.5), 0, 255);
        }
        for (int[] p : patches) {
            for (int y = p[1]; y < p[1] + p[3]; y++) {
                for (int x = p[0]; x < p[0] + p[2]; x++) {
                    px[y * W + x] = (byte) Math.clamp(p[4] + Math.round(random.nextGaussian() * 2.5), 0, 255);
                }
            }
        }
        return new GrayImage(W, H, px);
    }

    @Test
    void emptySandIsFree() {
        SandOccupancy occupancy = new SandOccupancy(SAND);
        GrayImage reference = sand(1, 0);
        occupancy.observe(sand(2, 0), reference, T0);
        assertEquals(SandOccupancy.Reason.NONE, occupancy.observe(sand(3, 0), reference, T0.plusSeconds(1)));
    }

    @Test
    void catMovingUndetectedIsMotion() {
        SandOccupancy occupancy = new SandOccupancy(SAND);
        GrayImage reference = sand(1, 0);
        occupancy.observe(sand(2, 0, new int[]{450, 150, 80, 80, 90}), reference, T0);
        assertEquals(SandOccupancy.Reason.MOTION,
                occupancy.observe(sand(3, 0, new int[]{520, 180, 80, 80, 90}), reference, T0.plusMillis(300)));
    }

    @Test
    void exposureChangeIsNotMotion() {
        SandOccupancy occupancy = new SandOccupancy(SAND);
        GrayImage reference = sand(1, 0);
        occupancy.observe(sand(2, 0), reference, T0);
        assertEquals(SandOccupancy.Reason.NONE, occupancy.observe(sand(3, 12), reference, T0.plusMillis(300)),
                "the camera brightened the whole image: not the cat");
    }

    /** A still cat covering ~40% of the sand: holds for up to 5 min, then accepted as dug sand. */
    @Test
    void stillCatCoveringTheSandHoldsUntilAcceptedAsDigging() {
        SandOccupancy occupancy = new SandOccupancy(SAND);
        GrayImage reference = sand(1, 0);
        int[] cat = {440, 140, 200, 140, 80};
        occupancy.observe(sand(2, 0, cat), reference, T0);
        assertEquals(SandOccupancy.Reason.BIG_CHANGE, occupancy.observe(sand(3, 0, cat), reference, T0.plusSeconds(1)));
        assertEquals(SandOccupancy.Reason.BIG_CHANGE,
                occupancy.observe(sand(4, 0, cat), reference, T0.plusSeconds(4 * 60)));
        assertEquals(SandOccupancy.Reason.NONE, occupancy.observe(sand(5, 0, cat), reference, T0.plusSeconds(5 * 60 + 1)));
    }

    @Test
    void ordinaryDiggingIsNotOccupied() {
        SandOccupancy occupancy = new SandOccupancy(SAND);
        GrayImage reference = sand(1, 0);
        int[] hole = {500, 200, 60, 50, 100};
        occupancy.observe(sand(2, 0, hole), reference, T0);
        assertEquals(SandOccupancy.Reason.NONE, occupancy.observe(sand(3, 0, hole), reference, T0.plusSeconds(1)));
    }

    private static final Path DIR = Path.of("data/litterbox/cam-03");

    private static GrayImage real(String name) {
        return LitterSandMonitor.toGray(imread(DIR.resolve(name + ".jpg").toString()));
    }

    /**
     * Real photos (outside git; without them the test is skipped): in one, the
     * "after" photo came out with the cat curled up in the box. The other is a
     * clean real visit (dug down to the floor, 9.3% of the sand disturbed).
     */
    @Test
    void realPhotosCatInTheBoxVersusRealDigging() {
        assumeTrue(Files.exists(DIR.resolve("20261212-210114-after.jpg"))
                && Files.exists(DIR.resolve("20261211-213729-after.jpg")), "real photos missing");

        SandOccupancy withCat = new SandOccupancy(SAND);
        GrayImage catAfter = real("20261212-210114-after");
        withCat.observe(catAfter, real("20261212-210114-before"), T0);
        assertEquals(SandOccupancy.Reason.BIG_CHANGE,
                withCat.observe(catAfter, real("20261212-210114-before"), T0.plusSeconds(1)));

        SandOccupancy digging = new SandOccupancy(SAND);
        GrayImage dugAfter = real("20261211-213729-after");
        digging.observe(dugAfter, real("20261211-213729-before"), T0);
        assertEquals(SandOccupancy.Reason.NONE,
                digging.observe(dugAfter, real("20261211-213729-before"), T0.plusSeconds(1)));
    }
}
