package com.catwatcher.application.service;

import com.catwatcher.application.service.SandChangeAnalyzer.GrayImage;
import com.catwatcher.domain.entity.BoundingBox;
import com.catwatcher.domain.entity.Point2D;
import com.catwatcher.domain.entity.SandAnalysis;
import com.catwatcher.domain.entity.SurfacePolygon;

import java.time.Duration;
import java.time.Instant;

/**
 * Tells, from the image alone, whether something is still on the sand when
 * the detector sees no one.
 *
 * <p>In a real case the cat stayed curled up in the box for about 3 minutes
 * and the detector kept losing it. The visit was closed and reopened (1 trip
 * became 3 and raised the frequency alert), and the "before" and "after"
 * photos came out with the cat in them - its body became a "pee spot" (33.6%
 * and 64.9% of the sand "disturbed"; a real visit digging down to the floor
 * disturbed 9.3%).
 *
 * <p>Two signals:
 * <ul>
 *   <li><b>Motion</b>: the sand changed between two consecutive readings. Dug
 *       sand stays still; a moving cat does not.</li>
 *   <li><b>Big change</b>: more than {@link #BIG_CHANGE_FRACTION} of the sand
 *       differs from the reference (photo of the empty box). Covers the still
 *       cat. If the big change stays still for {@link #ACCEPT_STATIC_BIG_CHANGE},
 *       it is accepted as really disturbed sand (sand replaced, huge digging) -
 *       otherwise the box would stay "occupied" forever.</li>
 * </ul>
 */
final class SandOccupancy {

    enum Reason { NONE, MOTION, BIG_CHANGE }

    /** Difference between consecutive readings that counts as a moving pixel (noise: ~2.5 by day, ~1 in IR). */
    static final int MOTION_DELTA = 10;
    /** Fraction of the sand moving between two readings to call it motion. */
    static final double MOTION_MIN_FRACTION = 0.02;
    /** Fraction of the sand different from the reference that means something is on it. */
    static final double BIG_CHANGE_FRACTION = 0.25;
    static final Duration ACCEPT_STATIC_BIG_CHANGE = Duration.ofMinutes(5);
    /** Samples 1 every STEP pixels in x and y: enough for area fractions and cuts the cost. */
    private static final int STEP = 2;

    private final SurfacePolygon sand;
    private final SandChangeAnalyzer analyzer = new SandChangeAnalyzer();
    private int[] sandPixels;
    private int maskWidth = -1;
    private int maskHeight = -1;
    private GrayImage previous;
    private Instant bigChangeSince;
    private double lastChangedFraction;

    SandOccupancy(SurfacePolygon sand) {
        this.sand = sand;
    }

    /**
     * @param reference photo of the empty sand (may be null: motion only)
     */
    Reason observe(GrayImage current, GrayImage reference, Instant now) {
        boolean motion = moving(current);
        previous = current;
        if (motion) {
            bigChangeSince = null; // not still
            return Reason.MOTION;
        }
        if (!bigChange(current, reference)) {
            bigChangeSince = null;
            return Reason.NONE;
        }
        if (bigChangeSince == null) {
            bigChangeSince = now;
        }
        return Duration.between(bigChangeSince, now).compareTo(ACCEPT_STATIC_BIG_CHANGE) >= 0
                ? Reason.NONE
                : Reason.BIG_CHANGE;
    }

    /** Fraction of the sand different from the reference on the last reading (for logging). */
    double lastChangedFraction() {
        return lastChangedFraction;
    }

    private boolean moving(GrayImage current) {
        if (previous == null || previous.width() != current.width() || previous.height() != current.height()) {
            return false;
        }
        int[] pixels = sandPixels(current.width(), current.height());
        if (pixels.length == 0) {
            return false;
        }
        byte[] now = current.pixels();
        byte[] before = previous.pixels();
        // Discounts the global change (auto exposure) by the median of the difference.
        int[] histogram = new int[511];
        for (int i : pixels) {
            histogram[(now[i] & 0xFF) - (before[i] & 0xFF) + 255]++;
        }
        int shift = median(histogram, pixels.length) - 255;
        int changed = 0;
        for (int i : pixels) {
            if (Math.abs((now[i] & 0xFF) - (before[i] & 0xFF) - shift) > MOTION_DELTA) {
                changed++;
            }
        }
        return (double) changed / pixels.length >= MOTION_MIN_FRACTION;
    }

    private boolean bigChange(GrayImage current, GrayImage reference) {
        if (reference == null) {
            lastChangedFraction = 0;
            return false;
        }
        SandAnalysis analysis = analyzer.analyze(reference, current, sand).analysis();
        if (analysis.verdict() == SandAnalysis.Verdict.INCONCLUSIVE) {
            lastChangedFraction = 0; // e.g. the light went on/off - cannot tell
            return false;
        }
        lastChangedFraction = analysis.disturbedFraction();
        return lastChangedFraction >= BIG_CHANGE_FRACTION;
    }

    private int[] sandPixels(int width, int height) {
        if (sandPixels != null && width == maskWidth && height == maskHeight) {
            return sandPixels;
        }
        BoundingBox bounds = sand.bounds();
        int x0 = Math.max(0, (int) bounds.x());
        int y0 = Math.max(0, (int) bounds.y());
        int x1 = Math.min(width - 1, (int) Math.ceil(bounds.right()));
        int y1 = Math.min(height - 1, (int) Math.ceil(bounds.bottom()));
        java.util.stream.IntStream.Builder inside = java.util.stream.IntStream.builder();
        for (int y = y0; y <= y1; y += STEP) {
            for (int x = x0; x <= x1; x += STEP) {
                if (sand.contains(new Point2D(x, y))) {
                    inside.add(y * width + x);
                }
            }
        }
        sandPixels = inside.build().toArray();
        maskWidth = width;
        maskHeight = height;
        return sandPixels;
    }

    private static int median(int[] histogram, int total) {
        int half = total / 2;
        int seen = 0;
        for (int i = 0; i < histogram.length; i++) {
            seen += histogram[i];
            if (seen > half) {
                return i;
            }
        }
        return histogram.length / 2;
    }
}
