package com.catwatcher.application.service;

import com.catwatcher.application.service.SandChangeAnalyzer.GrayImage;
import com.catwatcher.domain.entity.BoundingBox;
import com.catwatcher.domain.entity.Point2D;
import com.catwatcher.domain.entity.SurfacePolygon;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Synthetic gray images (like at night: no color, needs 3 readings) over a
 * real litter box sand outline.
 */
class LitterDuringVisitWatcherTest {

    private static final int W = 960;
    private static final int H = 540;
    private static final SurfacePolygon SAND = new SurfacePolygon(List.of(
            new Point2D(418, 113), new Point2D(702, 134), new Point2D(733, 350), new Point2D(430, 356)));
    private static final BoundingBox CAT = new BoundingBox(560, 180, 90, 90);
    private static final Instant T0 = Instant.parse("2026-12-12T10:00:00Z");

    private static byte[] sand(long seed) {
        Random random = new Random(seed);
        byte[] px = new byte[W * H];
        for (int i = 0; i < px.length; i++) {
            px[i] = (byte) (170 + random.nextInt(7) - 3);
        }
        return px;
    }

    private static void paintEllipse(byte[] px, int cx, int cy, int rx, int ry, int value) {
        for (int y = cy - ry; y <= cy + ry; y++) {
            for (int x = cx - rx; x <= cx + rx; x++) {
                double nx = (x - cx) / (double) rx;
                double ny = (y - cy) / (double) ry;
                if (nx * nx + ny * ny <= 1) {
                    px[y * W + x] = (byte) value;
                }
            }
        }
    }

    /** A (dark) cat on the sand, plus whatever {@code extra} paints. */
    private static GrayImage withCat(long seed, java.util.function.Consumer<byte[]> extra) {
        byte[] px = sand(seed);
        paintEllipse(px, 605, 225, 40, 40, 90);
        extra.accept(px);
        return new GrayImage(W, H, px);
    }

    private static List<LitterDuringVisitWatcher.Sighting> observe(LitterDuringVisitWatcher watcher, GrayImage now,
                                                                   int second) {
        return watcher.observe(new GrayImage(W, H, sand(1)), null, now, null, SAND, List.of(CAT),
                T0.plusSeconds(second));
    }

    @Test
    void fecesNextToCatIsConfirmedAfterConsecutiveReadings() {
        LitterDuringVisitWatcher watcher = new LitterDuringVisitWatcher();
        assertTrue(observe(watcher, withCat(2, px -> paintEllipse(px, 688, 240, 16, 7, 60)), 0).isEmpty());
        assertTrue(observe(watcher, withCat(3, px -> paintEllipse(px, 688, 240, 16, 7, 60)), 1).isEmpty());
        List<LitterDuringVisitWatcher.Sighting> third =
                observe(watcher, withCat(4, px -> paintEllipse(px, 689, 241, 16, 7, 60)), 2);
        assertEquals(1, third.size(), "without color (night) it confirms on the 3rd reading");
        assertEquals(1, watcher.confirmedBoxes().size());
        // Already confirmed: no new notice in the same visit.
        assertTrue(observe(watcher, withCat(5, px -> paintEllipse(px, 688, 240, 16, 7, 60)), 3).isEmpty());
    }

    @Test
    void briefDarkSpotIsIgnored() {
        LitterDuringVisitWatcher watcher = new LitterDuringVisitWatcher();
        observe(watcher, withCat(2, px -> paintEllipse(px, 688, 240, 16, 7, 60)), 0); // a momentary shadow
        for (int second = 1; second <= 5; second++) {
            assertTrue(observe(watcher, withCat(2 + second, px -> { }), second).isEmpty());
        }
        assertTrue(watcher.confirmedBoxes().isEmpty());
    }

    @Test
    void darkSpotFarFromTheCatIsIgnored() {
        LitterDuringVisitWatcher watcher = new LitterDuringVisitWatcher();
        for (int second = 0; second < 5; second++) {
            assertTrue(observe(watcher, withCat(2 + second, px -> paintEllipse(px, 458, 330, 16, 7, 60)), second)
                    .isEmpty());
        }
    }

    @Test
    void theCatItselfIsNotFeces() {
        LitterDuringVisitWatcher watcher = new LitterDuringVisitWatcher();
        for (int second = 0; second < 5; second++) {
            assertTrue(observe(watcher, withCat(2 + second, px -> { }), second).isEmpty());
        }
    }

    @Test
    void resetForgetsThePreviousVisit() {
        LitterDuringVisitWatcher watcher = new LitterDuringVisitWatcher();
        for (int second = 0; second < 3; second++) {
            observe(watcher, withCat(2 + second, px -> paintEllipse(px, 688, 240, 16, 7, 60)), second);
        }
        assertEquals(1, watcher.confirmedBoxes().size());
        watcher.reset();
        assertTrue(watcher.confirmedBoxes().isEmpty());
    }
}
