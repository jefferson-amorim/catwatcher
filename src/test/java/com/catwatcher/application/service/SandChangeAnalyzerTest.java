package com.catwatcher.application.service;

import com.catwatcher.application.service.SandChangeAnalyzer.GrayImage;
import com.catwatcher.domain.entity.Point2D;
import com.catwatcher.domain.entity.SandAnalysis.Verdict;
import com.catwatcher.domain.entity.SurfacePolygon;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Synthetic images at the real size (960x540) with the sand at a real
 * camera's outline. Light sand (~170) with slight grain.
 */
class SandChangeAnalyzerTest {

    private static final int W = 960;
    private static final int H = 540;
    private static final SurfacePolygon SAND = new SurfacePolygon(List.of(
            new Point2D(418, 113), new Point2D(702, 134), new Point2D(733, 350), new Point2D(430, 356)));

    private final SandChangeAnalyzer analyzer = new SandChangeAnalyzer();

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

    private Verdict verdict(byte[] before, byte[] after) {
        return analyzer.analyze(new GrayImage(W, H, before), new GrayImage(W, H, after), SAND).analysis().verdict();
    }

    @Test
    void unchangedSandIsNoChange() {
        assertEquals(Verdict.NO_CHANGE, verdict(sand(1), sand(2)));
    }

    /** Yellow sand with a brown ellipse (lower hue), like poop by day. */
    private static SandChangeAnalyzer.ColorImage yellowSandWithBrown(int cx, int cy, int rx, int ry) {
        SandChangeAnalyzer.ColorImage color = yellowSand();
        for (int y = cy - ry; y <= cy + ry; y++) {
            for (int x = cx - rx; x <= cx + rx; x++) {
                double nx = (x - cx) / (double) rx;
                double ny = (y - cy) / (double) ry;
                if (nx * nx + ny * ny <= 1) {
                    color.hue()[y * W + x] = (byte) 14;
                }
            }
        }
        return color;
    }

    @Test
    void smallElongatedVeryDarkBrownBlobIsFecesByDay() {
        byte[] after = sand(2);
        paintEllipse(after, 560, 230, 30, 9, 60); // ~ poop: elongated, very dark, brown
        SandChangeAnalyzer.Result result = analyzer.analyze(new GrayImage(W, H, sand(1)), new GrayImage(W, H, after),
                SAND, yellowSand(), yellowSandWithBrown(560, 230, 30, 9), List.of());
        assertEquals(Verdict.FECES_LIKELY, result.analysis().verdict());
    }

    @Test
    void atNightVeryDarkBlobIsExposedFloorOrFecesNeverUrine() {
        // Without color (IR): poop and exposed steel are almost black and look the
        // same (measured: steel at 37% of the sand brightness). Never pee.
        byte[] after = sand(2);
        paintEllipse(after, 560, 230, 30, 9, 60);
        SandChangeAnalyzer.Result result = analyzer.analyze(new GrayImage(W, H, sand(1)), new GrayImage(W, H, after), SAND);
        assertEquals(Verdict.COVERED_NOT_VISIBLE, result.analysis().verdict());
        assertEquals(1, result.count(SandChangeAnalyzer.Blob.Kind.EXPOSED_FLOOR));
    }

    @Test
    void atNightRoundHoleToTheFloorIsNotUrine() {
        // The real hole down to the steel: rounded, ~50x50 px, at 37% brightness.
        byte[] after = sand(2);
        paintEllipse(after, 515, 315, 24, 24, 63);
        SandChangeAnalyzer.Result result = analyzer.analyze(new GrayImage(W, H, sand(1)), new GrayImage(W, H, after), SAND);
        assertEquals(0, result.count(SandChangeAnalyzer.Blob.Kind.URINE));
        assertEquals(1, result.count(SandChangeAnalyzer.Blob.Kind.EXPOSED_FLOOR));
    }

    @Test
    void roundModeratelyDarkerClumpIsUrine() {
        byte[] after = sand(2);
        paintEllipse(after, 600, 260, 26, 24, 130); // ~ wet clump: round, moderate darkening
        assertEquals(Verdict.URINE_LIKELY, verdict(sand(1), after));
    }

    @Test
    void bothSignsTogether() {
        byte[] after = sand(2);
        paintEllipse(after, 500, 200, 30, 9, 60);
        paintEllipse(after, 640, 290, 26, 24, 130);
        SandChangeAnalyzer.Result result = analyzer.analyze(new GrayImage(W, H, sand(1)), new GrayImage(W, H, after),
                SAND, yellowSand(), yellowSandWithBrown(500, 200, 30, 9), List.of());
        assertEquals(Verdict.URINE_AND_FECES_LIKELY, result.analysis().verdict());
    }

    @Test
    void scatteredDisturbanceWithoutDarkBlobIsCovered() {
        byte[] after = sand(2);
        Random random = new Random(7);
        // Churned sand: scattered lighter and darker dots, no spot.
        for (int i = 0; i < 4000; i++) {
            int x = 440 + random.nextInt(270);
            int y = 140 + random.nextInt(200);
            after[y * W + x] = (byte) (random.nextBoolean() ? 200 : 147);
        }
        assertEquals(Verdict.COVERED_NOT_VISIBLE, verdict(sand(1), after));
    }

    /** Uniform HSV: yellow sand (H 25, S 100), as measured on a real camera by day. */
    private static SandChangeAnalyzer.ColorImage yellowSand() {
        byte[] hue = new byte[W * H];
        byte[] sat = new byte[W * H];
        java.util.Arrays.fill(hue, (byte) 25);
        java.util.Arrays.fill(sat, (byte) 100);
        return new SandChangeAnalyzer.ColorImage(hue, sat);
    }

    @Test
    void grayHoleDownToTheBoxFloorIsExposedFloorNotUrine() {
        byte[] after = sand(2);
        paintEllipse(after, 600, 200, 26, 20, 100); // darkened like a pee clump...
        SandChangeAnalyzer.ColorImage afterColor = yellowSand();
        for (int y = 180; y <= 220; y++) {           // ...but without the sand color: steel (S ~22)
            for (int x = 574; x <= 626; x++) {
                afterColor.saturation()[y * W + x] = (byte) 22;
            }
        }
        SandChangeAnalyzer.Result result = analyzer.analyze(new GrayImage(W, H, sand(1)), new GrayImage(W, H, after),
                SAND, yellowSand(), afterColor, List.of());

        assertEquals(Verdict.COVERED_NOT_VISIBLE, result.analysis().verdict());
        assertEquals(1, result.count(SandChangeAnalyzer.Blob.Kind.EXPOSED_FLOOR));
    }

    @Test
    void wetClumpKeepsSandColorAndStaysUrine() {
        byte[] after = sand(2);
        paintEllipse(after, 600, 260, 26, 24, 130);
        SandChangeAnalyzer.Result result = analyzer.analyze(new GrayImage(W, H, sand(1)), new GrayImage(W, H, after),
                SAND, yellowSand(), yellowSand(), List.of());

        assertEquals(Verdict.URINE_LIKELY, result.analysis().verdict());
    }

    @Test
    void uniformLightingChangeIsCompensated() {
        byte[] after = sand(2);
        for (int i = 0; i < after.length; i++) {
            after[i] = (byte) ((after[i] & 0xFF) - 25); // exposure: everything 25 darker
        }
        assertEquals(Verdict.NO_CHANGE, verdict(sand(1), after));
    }

    /** Uneven infrared light: sand from 50 (left) to 230 (right), with grain. */
    private static byte[] unevenSand(long seed, double gain) {
        Random random = new Random(seed);
        byte[] px = new byte[W * H];
        for (int y = 0; y < H; y++) {
            for (int x = 0; x < W; x++) {
                double base = 50 + Math.max(0, Math.min(1, (x - 418) / 315.0)) * 180;
                px[y * W + x] = (byte) Math.round((base + random.nextInt(5) - 2) * gain);
            }
        }
        return px;
    }

    @Test
    void exposureChangeUnderUnevenInfraredLightIsCompensated() {
        // Exposure dropped 25%: in absolute levels the bright side darkens by 57 and
        // the dark side by 12; subtracting the median would leave a "spot" on each side.
        assertEquals(Verdict.NO_CHANGE, verdict(unevenSand(1, 1.0), unevenSand(2, 0.75)));
    }

    @Test
    void darkSpotStillFoundUnderUnevenInfraredLight() {
        byte[] after = unevenSand(2, 0.75);
        paintEllipse(after, 650, 230, 30, 9, 40);
        SandChangeAnalyzer.Result result = analyzer.analyze(new GrayImage(W, H, unevenSand(1, 1.0)),
                new GrayImage(W, H, after), SAND);
        assertEquals(1, result.blobs().size(), "only the spot, nothing from the uneven light");
        assertEquals(1, result.count(SandChangeAnalyzer.Blob.Kind.EXPOSED_FLOOR), "at night: poop or exposed floor");
    }

    @Test
    void hugeLightingChangeIsInconclusive() {
        byte[] after = sand(2);
        for (int i = 0; i < after.length; i++) {
            after[i] = (byte) ((after[i] & 0xFF) - 90);
        }
        assertEquals(Verdict.INCONCLUSIVE, verdict(sand(1), after));
    }
}
