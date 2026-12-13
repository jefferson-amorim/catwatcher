package com.catwatcher.application.service;

import com.catwatcher.domain.entity.BoundingBox;
import com.catwatcher.domain.entity.Point2D;
import com.catwatcher.domain.entity.SandAnalysis;
import com.catwatcher.domain.entity.SandAnalysis.Verdict;
import com.catwatcher.domain.entity.SurfacePolygon;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Compares the sand before and after (or during) a visit and estimates whether
 * there was pee and/or poop.
 *
 * Why this way: the camera does not see the act, it sees the result. Wet sand
 * darkens but stays yellow (pee clump: larger, rounded spot, moderate
 * darkening); feces are much darker and lean brown (small, elongated spot).
 * Digging churns the sand and, where it is shallow, exposes the gray floor of
 * the box, which is also "darker than the sand" but without its color. That was
 * the mistake of the first version, which only looked at brightness: it called
 * the hole pee.
 *
 * Color (hue/saturation) is only used when the reference sand has color, i.e.
 * by day. At night, in infrared, the image is gray and only brightness counts.
 *
 * The thresholds are a starting point; the metrics are in the result and the
 * images are saved by LitterSandMonitor for recalibration.
 */
public class SandChangeAnalyzer {

    /** Grayscale image, row by row. */
    public record GrayImage(int width, int height, byte[] pixels) {
        public int at(int x, int y) {
            return pixels[y * width + x] & 0xFF;
        }
    }

    /** Hue (0-179, OpenCV scale) and saturation (0-255), same size as the GrayImage. */
    public record ColorImage(byte[] hue, byte[] saturation) {
    }

    /** A dark spot found, to be drawn on the diff image. */
    public record Blob(BoundingBox box, int area, double meanDarkening, Kind kind) {
        public enum Kind { FECES, URINE, EXPOSED_FLOOR, OTHER }
    }

    /** @param colorUsed the reference sand had color (day); false = brightness only (infrared). */
    public record Result(SandAnalysis analysis, List<Blob> blobs, boolean colorUsed) {
        public long count(Blob.Kind kind) {
            return blobs.stream().filter(b -> b.kind() == kind).count();
        }
    }

    /** Ignores a strip along the outline edge: shadow of the box wall. */
    private static final double EDGE_MARGIN_PX = 4;
    /** Global brightness change above this: the light changed too much to compare. */
    private static final double MAX_ILLUMINATION_SHIFT = 40;
    /** Darkened at least this much (0-255, light change discounted): spot candidate. */
    private static final int DARK_THRESHOLD = 28;
    /** Changed at least this much either way: disturbed sand. */
    private static final int DISTURB_THRESHOLD = 18;
    /** Typical mean darkening of feces on light sand. */
    private static final double FECES_MIN_DARKENING = 55;
    private static final double FECES_VERY_DARK = 75;
    private static final double FECES_MIN_ELONGATION = 1.6;
    /** Area limits as a fraction of the visible sand (resolution independent). */
    private static final double MIN_BLOB_FRACTION = 0.0015;
    private static final double FECES_MAX_FRACTION = 0.04;
    private static final double URINE_MIN_FRACTION = 0.003;
    /** A spot larger than this is not elimination: shadow, reflection, light. */
    private static final double MAX_BLOB_FRACTION = 0.25;
    /** Fraction of disturbed sand that indicates digging/covering. */
    private static final double DISTURBED_MIN_FRACTION = 0.03;
    /** Reference sand with saturation below this: no color (infrared). */
    private static final int MIN_SAND_SATURATION_FOR_COLOR = 40;
    /**
     * A spot with saturation below this fraction of the sand's lost the sand
     * color: it is the exposed box floor (measured: sand S~103, floor S~22).
     */
    private static final double EXPOSED_FLOOR_SATURATION_RATIO = 0.75;
    /** Feces lean brown: hue at least this much below the sand (0-179 scale). */
    private static final int FECES_HUE_SHIFT = 4;

    /**
     * Without color (IR) wet sand barely darkens: water poured on the sand at
     * night darkened it by only 11 levels (~9%). IR noise is low (99% of pixels
     * vary by up to 4 levels with frame averaging), so the threshold goes down.
     */
    private static final int IR_DARK_THRESHOLD = 7;
    /**
     * In IR the water spot (~50 ml) had ~275 px and shrank to ~190 px in 5 min
     * (it drains to the bottom). Lower minimum at night, still above a
     * footprint (~60 px).
     */
    private static final double IR_URINE_MIN_FRACTION = 0.0015;
    /** Without color: less than this of the expected brightness = almost black (exposed steel or poop). */
    private static final double IR_VERY_DARK_RATIO = 0.5;
    /** Minimum almost-black fraction of a spot for it not to be pee (the hole has a sand rim). */
    private static final double IR_VERY_DARK_MIN_FRACTION = 0.15;
    /** A pee clump is rounded; a long thin strip is a wall shadow or a trail. */
    private static final double URINE_MAX_ELONGATION = 3.0;
    /** Maximum amplification in dark areas: 1/0.67 = 1.5x. */
    private static final double MIN_RELATIVE_BRIGHTNESS = 0.67;
    /** Histogram of the after/before ratio: 0..4 in steps of 0.005. */
    private static final int RATIO_SCALE = 200;
    private static final int RATIO_BINS = 4 * RATIO_SCALE + 1;

    private int[] cachedMaskKey;
    private boolean[] cachedMask;
    private int cachedMaskArea;

    public Result analyze(GrayImage before, GrayImage after, SurfacePolygon sand) {
        return analyze(before, after, sand, null, null, List.of());
    }

    /**
     * @param colorBefore/colorAfter hue/saturation (may be null: brightness only)
     * @param exclusions  areas to ignore (the cat and its shadow, during the visit)
     */
    public Result analyze(GrayImage before, GrayImage after, SurfacePolygon sand,
                          ColorImage colorBefore, ColorImage colorAfter, List<BoundingBox> exclusions) {
        if (before.width() != after.width() || before.height() != after.height()) {
            return inconclusive("resolution changed between before and after", 0);
        }
        int width = before.width();
        BoundingBox bounds = sand.bounds();
        int x0 = Math.max(0, (int) Math.floor(bounds.x()));
        int y0 = Math.max(0, (int) Math.floor(bounds.y()));
        int x1 = Math.min(width - 1, (int) Math.ceil(bounds.right()));
        int y1 = Math.min(before.height() - 1, (int) Math.ceil(bounds.bottom()));
        int w = x1 - x0 + 1;
        int h = y1 - y0 + 1;
        if (w <= 0 || h <= 0) {
            return inconclusive("sand outline outside the frame", 0);
        }

        boolean[] sandMask = sandMask(sand, x0, y0, w, h);
        boolean[] mask = sandMask.clone();
        for (BoundingBox excluded : exclusions) {
            for (int y = Math.max(0, (int) excluded.y() - y0); y < Math.min(h, (int) excluded.bottom() - y0 + 1); y++) {
                for (int x = Math.max(0, (int) excluded.x() - x0); x < Math.min(w, (int) excluded.right() - x0 + 1); x++) {
                    mask[y * w + x] = false;
                }
            }
        }

        // Compare by RATIO (after/before), not by subtraction: the camera's own
        // infrared light is uneven (bright spot in the center, dark corners) and
        // changes exposure multiplicatively: a dark corner darkens less in
        // absolute levels than the center, but by the same ratio. The median
        // ratio measures the global light change.
        int[] beforeHistogram = new int[256];
        int[] ratioHistogram = new int[RATIO_BINS];
        int maskArea = 0;
        for (int i = 0; i < mask.length; i++) {
            if (!mask[i]) {
                continue;
            }
            int fx = x0 + i % w;
            int fy = y0 + i / w;
            int b = before.at(fx, fy);
            double ratio = after.at(fx, fy) / (double) Math.max(1, b);
            beforeHistogram[b]++;
            ratioHistogram[(int) Math.min(RATIO_BINS - 1, Math.round(ratio * RATIO_SCALE))]++;
            maskArea++;
        }
        // Sand almost entirely covered by the cat: nothing to compare.
        if (maskArea < cachedMaskArea * 0.25) {
            return inconclusive("not enough visible sand", 0);
        }

        // Differences converted to gray levels at the typical sand brightness,
        // so the thresholds stay in "levels" (0-255).
        double sandLevel = Math.max(1, medianPositive(beforeHistogram, maskArea));
        double gain = Math.max(1.0 / RATIO_SCALE, medianPositive(ratioHistogram, maskArea) / RATIO_SCALE);
        double shift = (1 - gain) * sandLevel; // > 0: after is darker overall
        if (Math.abs(shift) > MAX_ILLUMINATION_SHIFT) {
            return inconclusive("light changed too much between before and after (%.0f levels)".formatted(-shift), -shift);
        }

        // Reference sand color (median over the before sand).
        boolean useColor = colorBefore != null && colorAfter != null;
        int sandHue = 0;
        int sandSaturation = 0;
        if (useColor) {
            int[] hueHist = new int[256];
            int[] satHist = new int[256];
            for (int i = 0; i < mask.length; i++) {
                if (mask[i]) {
                    int idx = (y0 + i / w) * width + x0 + i % w;
                    hueHist[colorBefore.hue()[idx] & 0xFF]++;
                    satHist[colorBefore.saturation()[idx] & 0xFF]++;
                }
            }
            sandHue = (int) medianPositive(hueHist, maskArea);
            sandSaturation = (int) medianPositive(satHist, maskArea);
            useColor = sandSaturation >= MIN_SAND_SATURATION_FOR_COLOR;
        }

        int[] diff = new int[w * h];
        boolean[] dark = new boolean[w * h];
        // Without color (IR): pixels below half the expected brightness. Wet sand
        // does not get that dark; exposed steel does (measured: 37% of the sand).
        boolean[] veryDark = new boolean[w * h];
        int darkened = 0;
        int disturbed = 0;
        for (int i = 0; i < diff.length; i++) {
            if (!mask[i]) {
                continue;
            }
            // Darkening relative to the expected value (before x global gain), in
            // typical-sand levels. Amplification in dark areas is capped: there the
            // shadow (box wall) and noise weigh more; uncapped, the shadow strip
            // along the wall became a "pee clump".
            int fx = x0 + i % w;
            int fy = y0 + i / w;
            double expected = before.at(fx, fy) * gain;
            double scale = sandLevel / Math.max(expected, sandLevel * MIN_RELATIVE_BRIGHTNESS);
            int d = (int) Math.round((expected - after.at(fx, fy)) * scale);
            if (!useColor && after.at(fx, fy) <= expected * IR_VERY_DARK_RATIO) {
                veryDark[i] = true;
            }
            diff[i] = d;
            if (Math.abs(d) >= DISTURB_THRESHOLD) {
                disturbed++;
            }
            if (d >= (useColor ? DARK_THRESHOLD : IR_DARK_THRESHOLD)) {
                dark[i] = true;
                darkened++;
            }
        }

        List<Blob> blobs = new ArrayList<>();
        int minBlob = (int) Math.max(30, MIN_BLOB_FRACTION * maskArea);
        boolean[] visited = new boolean[w * h];
        ArrayDeque<Integer> queue = new ArrayDeque<>();
        for (int start = 0; start < dark.length; start++) {
            if (!dark[start] || visited[start]) {
                continue;
            }
            int area = 0;
            long sum = 0;
            long hueSum = 0;
            long satSum = 0;
            int veryDarkPixels = 0;
            int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, maxX = -1, maxY = -1;
            visited[start] = true;
            queue.add(start);
            while (!queue.isEmpty()) {
                int i = queue.poll();
                int x = i % w;
                int y = i / w;
                area++;
                sum += diff[i];
                if (veryDark[i]) {
                    veryDarkPixels++;
                }
                if (useColor) {
                    int idx = (y0 + y) * width + x0 + x;
                    hueSum += colorAfter.hue()[idx] & 0xFF;
                    satSum += colorAfter.saturation()[idx] & 0xFF;
                }
                minX = Math.min(minX, x);
                maxX = Math.max(maxX, x);
                minY = Math.min(minY, y);
                maxY = Math.max(maxY, y);
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        int nx = x + dx;
                        int ny = y + dy;
                        if (nx < 0 || ny < 0 || nx >= w || ny >= h) {
                            continue;
                        }
                        int n = ny * w + nx;
                        if (dark[n] && !visited[n]) {
                            visited[n] = true;
                            queue.add(n);
                        }
                    }
                }
            }
            if (area < minBlob) {
                continue;
            }
            double mean = (double) sum / area;
            int bw = maxX - minX + 1;
            int bh = maxY - minY + 1;
            double elongation = (double) Math.max(bw, bh) / Math.min(bw, bh);
            double fraction = (double) area / maskArea;
            double blobHue = useColor ? (double) hueSum / area : 0;
            double blobSat = useColor ? (double) satSum / area : 0;

            Blob.Kind kind;
            if (fraction > MAX_BLOB_FRACTION) {
                kind = Blob.Kind.OTHER;
            } else if (useColor && blobSat < sandSaturation * EXPOSED_FLOOR_SATURATION_RATIO) {
                kind = Blob.Kind.EXPOSED_FLOOR;
            } else if (!useColor && veryDarkPixels >= Math.max(30, area * IR_VERY_DARK_MIN_FRACTION)) {
                // Night: exposed steel goes almost black, and so does poop; without
                // color the two cannot be told apart. Counted as exposed floor; with
                // the digToFloorMeansFeces habit, both cases become poop.
                kind = Blob.Kind.EXPOSED_FLOOR;
            } else if (mean >= FECES_MIN_DARKENING && fraction <= FECES_MAX_FRACTION
                    && (elongation >= FECES_MIN_ELONGATION || mean >= FECES_VERY_DARK)
                    && (!useColor || blobHue <= sandHue - FECES_HUE_SHIFT || mean >= FECES_VERY_DARK)) {
                kind = Blob.Kind.FECES;
            } else if (fraction >= (useColor ? URINE_MIN_FRACTION : IR_URINE_MIN_FRACTION) && mean < FECES_VERY_DARK
                    && elongation <= URINE_MAX_ELONGATION) {
                kind = Blob.Kind.URINE;
            } else {
                kind = Blob.Kind.OTHER;
            }
            blobs.add(new Blob(new BoundingBox(x0 + minX, y0 + minY, bw, bh), area, mean, kind));
        }

        int feces = (int) blobs.stream().filter(b -> b.kind() == Blob.Kind.FECES).count();
        int urine = (int) blobs.stream().filter(b -> b.kind() == Blob.Kind.URINE).count();
        int exposed = (int) blobs.stream().filter(b -> b.kind() == Blob.Kind.EXPOSED_FLOOR).count();
        double disturbedFraction = (double) disturbed / maskArea;

        Verdict verdict;
        if (feces > 0 && urine > 0) {
            verdict = Verdict.URINE_AND_FECES_LIKELY;
        } else if (feces > 0) {
            verdict = Verdict.FECES_LIKELY;
        } else if (urine > 0) {
            verdict = Verdict.URINE_LIKELY;
        } else if (disturbedFraction >= DISTURBED_MIN_FRACTION || exposed > 0) {
            verdict = Verdict.COVERED_NOT_VISIBLE;
        } else {
            verdict = Verdict.NO_CHANGE;
        }

        String note = String.format(Locale.ROOT,
                "%d poop-like spot(s), %d pee-like, %d exposed floor; %.1f%% of the sand disturbed; "
                        + "%d px darkened; light %+.0f; color %s",
                feces, urine, exposed, disturbedFraction * 100, darkened, -shift,
                useColor ? "H%d S%d".formatted(sandHue, sandSaturation)
                        : exposed > 0 ? "unavailable (IR): exposed floor and poop look the same"
                        : "unavailable (IR)");
        SandAnalysis analysis = new SandAnalysis(verdict, darkened, round(disturbedFraction), feces, urine,
                round(-shift), note, null, null, null);
        return new Result(analysis, List.copyOf(blobs), useColor);
    }

    /** Sand mask (without the edge strip), recomputed only when the crop changes. */
    private boolean[] sandMask(SurfacePolygon sand, int x0, int y0, int w, int h) {
        int[] key = {System.identityHashCode(sand), x0, y0, w, h};
        if (cachedMask != null && java.util.Arrays.equals(key, cachedMaskKey)) {
            return cachedMask;
        }
        boolean[] mask = new boolean[w * h];
        int area = 0;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                Point2D p = new Point2D(x0 + x, y0 + y);
                if (sand.contains(p) && sand.distanceToEdge(p) >= EDGE_MARGIN_PX) {
                    mask[y * w + x] = true;
                    area++;
                }
            }
        }
        cachedMaskKey = key;
        cachedMask = mask;
        cachedMaskArea = area;
        return mask;
    }

    private static Result inconclusive(String note, double shift) {
        return new Result(new SandAnalysis(Verdict.INCONCLUSIVE, 0, 0, 0, 0, round(shift), note,
                null, null, null), List.of(), false);
    }

    /** Median (index) of a histogram. */
    private static double medianPositive(int[] histogram, int total) {
        int half = total / 2;
        int seen = 0;
        for (int v = 0; v < histogram.length; v++) {
            seen += histogram[v];
            if (seen > half) {
                return v;
            }
        }
        return 0;
    }

    private static double round(double value) {
        return Math.round(value * 1000.0) / 1000.0;
    }
}
