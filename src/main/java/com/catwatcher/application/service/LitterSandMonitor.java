package com.catwatcher.application.service;

import com.catwatcher.application.service.SandChangeAnalyzer.Blob;
import com.catwatcher.application.service.SandChangeAnalyzer.GrayImage;
import com.catwatcher.domain.entity.BoundingBox;
import com.catwatcher.domain.entity.LitterBoxVisit;
import com.catwatcher.domain.entity.ObjectClass;
import com.catwatcher.domain.entity.Point2D;
import com.catwatcher.domain.entity.SandAnalysis;
import com.catwatcher.domain.entity.SurfacePolygon;
import com.catwatcher.domain.entity.TrackedObject;
import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.Point;
import org.bytedeco.opencv.opencv_core.Scalar;
import org.bytedeco.opencv.opencv_core.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;

import static org.bytedeco.opencv.global.opencv_imgcodecs.imwrite;
import static org.bytedeco.opencv.global.opencv_imgproc.COLOR_BGR2GRAY;
import static org.bytedeco.opencv.global.opencv_imgproc.COLOR_BGR2HSV;
import static org.bytedeco.opencv.global.opencv_imgproc.FONT_HERSHEY_SIMPLEX;
import static org.bytedeco.opencv.global.opencv_imgproc.GaussianBlur;
import static org.bytedeco.opencv.global.opencv_imgproc.cvtColor;
import static org.bytedeco.opencv.global.opencv_imgproc.line;
import static org.bytedeco.opencv.global.opencv_imgproc.putText;
import static org.bytedeco.opencv.global.opencv_imgproc.rectangle;

/**
 * Connects LitterBoxAnalyzer (visits) to SandChangeAnalyzer (sand): keeps a
 * reference photo of the sand while the box is empty, freezes that reference
 * during the visit and, after the cat leaves and the dust settles, takes the
 * "after" photo, compares and attaches the result to the visit.
 *
 * Saves before/after/diff to disk (data/litterbox): that is what lets you check
 * the verdict and recalibrate the thresholds with real visits.
 */
public class LitterSandMonitor {

    private static final Logger log = LoggerFactory.getLogger(LitterSandMonitor.class);

    /** Nobody in the image for this long: the dust settled, safe to take the photo. */
    private static final Duration SETTLE = Duration.ofSeconds(15);
    /** Interval between reference refreshes while the box is empty. */
    private static final Duration REFERENCE_REFRESH = Duration.ofSeconds(30);
    private static final DateTimeFormatter FILE_STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault());

    private static final Scalar FECES_COLOR = new Scalar(0, 0, 255, 0);
    private static final Scalar URINE_COLOR = new Scalar(0, 200, 255, 0);
    private static final Scalar OTHER_COLOR = new Scalar(200, 200, 200, 0);
    private static final Scalar FLOOR_COLOR = new Scalar(255, 120, 0, 0);
    private static final Scalar SAND_COLOR = new Scalar(255, 0, 255, 0);

    private final SurfacePolygon sand;
    private final Path outputDir;
    /** Cat habit: digging down to the floor = poop (see LitterBoxConfig.digToFloorMeansFeces). */
    private final boolean digToFloorMeansFeces;
    private final SandChangeAnalyzer analyzer = new SandChangeAnalyzer();
    /** EXPERIMENTAL; null when disabled (watchDuringVisit). */
    private final LitterDuringVisitWatcher duringVisit;
    /** Visit that duringVisit is following. */
    private Instant watchedVisitStart;
    private int duringSnapshots;
    /** Maximum "during" frames saved per visit. */
    private static final int MAX_DURING_SNAPSHOTS = 3;

    /**
     * Latest readings with the box empty, to be averaged: reduces sensor noise
     * (higher in infrared) in the before and after photos. Cleared when someone
     * shows up; only frames with nobody in them go in.
     */
    private static final int AVERAGE_FRAMES = 5;
    private final java.util.ArrayDeque<GrayImage> emptyFrames = new java.util.ArrayDeque<>();

    /** Cat on the sand without the detector seeing it (see SandOccupancy). */
    private final SandOccupancy occupancy;
    private SandOccupancy.Reason occupiedByImage = SandOccupancy.Reason.NONE;

    private GrayImage reference;
    private SandChangeAnalyzer.ColorImage referenceHsv;
    private Mat referenceColor;
    private Instant referenceAt;
    private Instant lastPresenceAt;

    public LitterSandMonitor(SurfacePolygon sand, Path outputDir, boolean digToFloorMeansFeces) {
        this(sand, outputDir, digToFloorMeansFeces, false);
    }

    public LitterSandMonitor(SurfacePolygon sand, Path outputDir, boolean digToFloorMeansFeces,
                             boolean watchDuringVisit) {
        this.sand = sand;
        this.outputDir = outputDir;
        this.digToFloorMeansFeces = digToFloorMeansFeces;
        this.duringVisit = watchDuringVisit ? new LitterDuringVisitWatcher() : null;
        this.occupancy = new SandOccupancy(sand);
    }

    /**
     * Call on every inference, BEFORE LitterBoxAnalyzer: tells whether the image
     * shows something on the sand (motion or a large change) even without a
     * detection. While true, the visit does not close and no sand photo
     * ("before" or "after") is taken, so a cat curled up in the box stays out of them.
     */
    public boolean observeSand(Mat frame, List<TrackedObject> tracks, Instant now) {
        SandOccupancy.Reason reason = occupancy.observe(toGray(frame), reference, now);
        boolean detected = someonePresent(tracks);
        if (reason != occupiedByImage && !detected) {
            switch (reason) {
                case MOTION -> log.info("Litter box: detector sees nobody, but the sand is moving "
                        + "- holding visit and photos");
                case BIG_CHANGE -> log.info("Litter box: detector sees nobody, but {}% of the sand differs "
                        + "from the empty box - holding visit and photos",
                        Math.round(occupancy.lastChangedFraction() * 100));
                case NONE -> {
                    if (occupancy.lastChangedFraction() >= SandOccupancy.BIG_CHANGE_FRACTION) {
                        log.info("Litter box: large change static for {} min - accepting it as disturbed sand",
                                SandOccupancy.ACCEPT_STATIC_BIG_CHANGE.toMinutes());
                    } else {
                        log.info("Litter box: sand is still and looks like the empty box again");
                    }
                }
            }
        }
        occupiedByImage = reason;
        return reason != SandOccupancy.Reason.NONE;
    }

    /** EXPERIMENTAL: poop spots confirmed in the ongoing visit, to draw on the video. */
    public List<BoundingBox> duringVisitSightings() {
        return duringVisit == null || watchedVisitStart == null ? List.of() : duringVisit.confirmedBoxes();
    }

    /** A person or animal anywhere in the image: do not photograph the sand now. */
    static boolean someonePresent(List<TrackedObject> tracks) {
        return tracks.stream().anyMatch(t -> t.objectClass().isAnimal() || t.objectClass() == ObjectClass.PERSON);
    }

    /**
     * Call on every inference. Returns the analysis when one has just been
     * completed (already attached to the visit in LitterBoxAnalyzer).
     */
    public Optional<SandAnalysis> update(Mat frame, List<TrackedObject> tracks, LitterBoxAnalyzer visits, Instant now) {
        if (someonePresent(tracks)) {
            lastPresenceAt = now;
            emptyFrames.clear();
            watchDuringVisit(frame, tracks, visits, now);
            return Optional.empty();
        }
        if (occupiedByImage != SandOccupancy.Reason.NONE) {
            // The detector lost the cat, but it is still on the sand: neither "before" nor "after" now.
            lastPresenceAt = now;
            emptyFrames.clear();
            return Optional.empty();
        }
        GrayImage current = toGray(frame);
        if (!emptyFrames.isEmpty() && (emptyFrames.peekLast().width() != current.width()
                || emptyFrames.peekLast().height() != current.height())) {
            emptyFrames.clear();
        }
        emptyFrames.addLast(current);
        while (emptyFrames.size() > AVERAGE_FRAMES) {
            emptyFrames.removeFirst();
        }
        if (!visits.hasOpenVisit()) {
            // Visit closed: remove what was seen from the video (it stays recorded in the visit).
            // Not cleared on a short absence within the visit: the detector loses the cat for moments.
            watchedVisitStart = null;
        }
        boolean settled = lastPresenceAt == null || Duration.between(lastPresenceAt, now).compareTo(SETTLE) >= 0;
        if (!settled || visits.hasOpenVisit()) {
            return Optional.empty();
        }

        Optional<LitterBoxVisit> pending = visits.pendingSandAnalysis();
        if (pending.isPresent()) {
            SandAnalysis analysis = analyzeVisit(frame, pending.get(), now);
            visits.attachSandAnalysis(pending.get().start(), analysis);
            log.info("Litter box: {}s visit ({}s still) -> {} | {}",
                    pending.get().totalSeconds(), pending.get().stationarySeconds(), analysis.verdict(), analysis.note());
            return Optional.of(analysis);
        }

        if (referenceAt == null || Duration.between(referenceAt, now).compareTo(REFERENCE_REFRESH) >= 0) {
            takeReference(frame, now);
        }
        return Optional.empty();
    }

    /**
     * EXPERIMENTAL: looks for poop on the visible sand while the cat is still
     * there (see LitterDuringVisitWatcher). Only records it in the visit and
     * saves the frame; it does not change the daily count.
     */
    private void watchDuringVisit(Mat frame, List<TrackedObject> tracks, LitterBoxAnalyzer visits, Instant now) {
        if (duringVisit == null) {
            return;
        }
        Optional<Instant> visitStart = visits.openVisitStart();
        // Needs the sand photo from before this visit.
        if (visitStart.isEmpty() || reference == null || referenceAt.isAfter(visitStart.get())) {
            return;
        }
        if (!visitStart.get().equals(watchedVisitStart)) {
            watchedVisitStart = visitStart.get();
            duringSnapshots = 0;
            duringVisit.reset();
        }
        List<BoundingBox> subjects = tracks.stream()
                .filter(t -> t.objectClass().isAnimal() || t.objectClass() == ObjectClass.PERSON)
                .map(TrackedObject::currentBox)
                .filter(java.util.Objects::nonNull)
                .toList();
        if (subjects.isEmpty()) {
            return;
        }
        List<LitterDuringVisitWatcher.Sighting> sightings = duringVisit.observe(
                reference, referenceHsv, toGray(frame), toHueSaturation(frame), sand, subjects, now);
        for (LitterDuringVisitWatcher.Sighting sighting : sightings) {
            String image = duringSnapshots < MAX_DURING_SNAPSHOTS
                    ? saveDuringSnapshot(frame, subjects, sighting, ++duringSnapshots)
                    : null;
            visits.recordFecesSighting(visitStart.get(), image);
            log.info("Litter box (EXPERIMENTAL): possible poop seen during the visit at ({},{}) {}x{}, "
                            + "darkening {}, {} readings, {}",
                    (int) sighting.box().x(), (int) sighting.box().y(), (int) sighting.box().width(),
                    (int) sighting.box().height(), Math.round(sighting.meanDarkening()), sighting.hits(),
                    sighting.colorUsed() ? "with color" : "no color (IR)");
        }
    }

    private String saveDuringSnapshot(Mat frame, List<BoundingBox> subjects, LitterDuringVisitWatcher.Sighting sighting,
                                      int index) {
        Mat out = frame.clone();
        try {
            Files.createDirectories(outputDir);
            drawSandOutline(out);
            for (BoundingBox subject : subjects) {
                drawBox(out, subject.expanded(Math.max(subject.width(), subject.height())
                        * LitterDuringVisitWatcher.OCCLUDER_MARGIN_FRACTION), OTHER_COLOR, 1);
            }
            drawBox(out, sighting.box().expanded(4), FECES_COLOR, 2);
            putText(out, "POOP? (EXPERIMENTAL) darkening %d, %s".formatted(
                            Math.round(sighting.meanDarkening()), sighting.colorUsed() ? "with color" : "no color (IR): poop or exposed floor"),
                    new Point(12, 28), FONT_HERSHEY_SIMPLEX, 0.7, FECES_COLOR, 2, 8, false);
            putText(out, "gray = cat (ignored in the comparison)", new Point(12, 52),
                    FONT_HERSHEY_SIMPLEX, 0.5, FECES_COLOR, 1, 8, false);
            Path path = outputDir.resolve("%s-during-%d.jpg".formatted(FILE_STAMP.format(watchedVisitStart), index));
            imwrite(path.toString(), out);
            return path.toString();
        } catch (IOException | RuntimeException e) {
            log.warn("Could not save the litter box 'during' frame: {}", e.getMessage());
            return null;
        } finally {
            out.release();
        }
    }

    private void drawSandOutline(Mat out) {
        List<Point2D> points = sand.points();
        for (int i = 0; i < points.size(); i++) {
            Point2D a = points.get(i);
            Point2D b = points.get((i + 1) % points.size());
            line(out, new Point((int) a.x(), (int) a.y()), new Point((int) b.x(), (int) b.y()), SAND_COLOR, 1, 8, 0);
        }
    }

    private static void drawBox(Mat out, BoundingBox box, Scalar color, int thickness) {
        rectangle(out, new Point((int) box.x(), (int) box.y()), new Point((int) box.right(), (int) box.bottom()),
                color, thickness, 8, 0);
    }

    private SandAnalysis analyzeVisit(Mat frame, LitterBoxVisit visit, Instant now) {
        if (reference == null || referenceAt.isAfter(visit.start())) {
            // No sand photo from before the visit (e.g. the server started with the cat inside).
            takeReference(frame, now);
            return new SandAnalysis(SandAnalysis.Verdict.INCONCLUSIVE, 0, 0, 0, 0, 0,
                    "no sand photo from before the visit", null, null, null);
        }
        GrayImage after = averagedEmptyFrames(frame);
        SandChangeAnalyzer.ColorImage afterHsv = toHueSaturation(frame);
        SandChangeAnalyzer.Result result = analyzer.analyze(reference, after, sand, referenceHsv, afterHsv, List.of());
        SandAnalysis analysis = saveImages(frame, visit.start(), result);
        analysis = applyDigHabit(analysis, result.count(Blob.Kind.EXPOSED_FLOOR));
        // The current sand is the reference for the next visit.
        replaceReference(after, afterHsv, frame, now);
        return analysis;
    }

    /**
     * Dug until the box floor showed: for some cats that is the poop pattern
     * (they bury poop deep and barely cover pee). The poop itself is not
     * visible: it is buried and, from the camera angle, the cat hides the sand
     * while doing it.
     */
    private SandAnalysis applyDigHabit(SandAnalysis analysis, long exposedFloorBlobs) {
        if (!digToFloorMeansFeces || exposedFloorBlobs == 0) {
            return analysis;
        }
        SandAnalysis.Verdict upgraded = switch (analysis.verdict()) {
            case URINE_LIKELY, URINE_AND_FECES_LIKELY -> SandAnalysis.Verdict.URINE_AND_FECES_LIKELY;
            case INCONCLUSIVE -> SandAnalysis.Verdict.INCONCLUSIVE;
            default -> SandAnalysis.Verdict.FECES_LIKELY;
        };
        return upgraded == analysis.verdict()
                ? analysis
                : analysis.withVerdict(upgraded, "dug down to the floor: this cat's poop pattern");
    }

    private SandAnalysis saveImages(Mat after, Instant visitStart, SandChangeAnalyzer.Result result) {
        try {
            Files.createDirectories(outputDir);
            String stamp = FILE_STAMP.format(visitStart);
            Path before = outputDir.resolve(stamp + "-before.jpg");
            Path afterPath = outputDir.resolve(stamp + "-after.jpg");
            Path diff = outputDir.resolve(stamp + "-diff.jpg");
            imwrite(before.toString(), referenceColor);
            imwrite(afterPath.toString(), after);
            imwrite(diff.toString(), annotate(after, result));
            return result.analysis().withImages(before.toString(), afterPath.toString(), diff.toString());
        } catch (IOException | RuntimeException e) {
            log.warn("Could not save the litter box images: {}", e.getMessage());
            return result.analysis();
        }
    }

    /** "After" with the sand outline and the spots: red = poop-like, orange = pee-like. */
    private Mat annotate(Mat after, SandChangeAnalyzer.Result result) {
        Mat out = after.clone();
        drawSandOutline(out);
        for (Blob blob : result.blobs()) {
            Scalar color = switch (blob.kind()) {
                case FECES -> FECES_COLOR;
                case URINE -> URINE_COLOR;
                case EXPOSED_FLOOR -> FLOOR_COLOR;
                case OTHER -> OTHER_COLOR;
            };
            rectangle(out, new Point((int) blob.box().x(), (int) blob.box().y()),
                    new Point((int) blob.box().right(), (int) blob.box().bottom()), color, 2, 8, 0);
        }
        putText(out, result.analysis().display(), new Point(12, 28), FONT_HERSHEY_SIMPLEX, 0.8, FECES_COLOR, 2, 8, false);
        putText(out, "red=poop orange=pee blue=exposed floor", new Point(12, 52),
                FONT_HERSHEY_SIMPLEX, 0.5, FECES_COLOR, 1, 8, false);
        return out;
    }

    private void takeReference(Mat frame, Instant now) {
        replaceReference(averagedEmptyFrames(frame), toHueSaturation(frame), frame, now);
    }

    /** Average of the latest readings with the box empty (including the current one); with none, the current frame. */
    private GrayImage averagedEmptyFrames(Mat frame) {
        if (emptyFrames.isEmpty()) {
            return toGray(frame);
        }
        return average(List.copyOf(emptyFrames));
    }

    static GrayImage average(List<GrayImage> frames) {
        GrayImage first = frames.getFirst();
        if (frames.size() == 1) {
            return first;
        }
        int n = first.pixels().length;
        int[] sum = new int[n];
        for (GrayImage frame : frames) {
            byte[] px = frame.pixels();
            for (int i = 0; i < n; i++) {
                sum[i] += px[i] & 0xFF;
            }
        }
        byte[] out = new byte[n];
        int count = frames.size();
        for (int i = 0; i < n; i++) {
            out[i] = (byte) Math.round(sum[i] / (float) count);
        }
        return new GrayImage(first.width(), first.height(), out);
    }

    private void replaceReference(GrayImage gray, SandChangeAnalyzer.ColorImage hsv, Mat frame, Instant now) {
        if (referenceColor != null) {
            referenceColor.release();
        }
        reference = gray;
        referenceHsv = hsv;
        referenceColor = frame.clone();
        referenceAt = now;
    }

    /** Hue and saturation (OpenCV HSV, hue 0-179), smoothed like the gray image. */
    static SandChangeAnalyzer.ColorImage toHueSaturation(Mat frame) {
        Mat blurred = new Mat();
        Mat hsv = new Mat();
        try {
            GaussianBlur(frame, blurred, new Size(5, 5), 0);
            cvtColor(blurred, hsv, COLOR_BGR2HSV);
            int n = hsv.cols() * hsv.rows();
            byte[] packed = new byte[n * 3];
            Mat continuous = hsv.isContinuous() ? hsv : hsv.clone();
            continuous.data().get(packed);
            if (continuous != hsv) {
                continuous.release();
            }
            byte[] hue = new byte[n];
            byte[] saturation = new byte[n];
            for (int i = 0; i < n; i++) {
                hue[i] = packed[i * 3];
                saturation[i] = packed[i * 3 + 1];
            }
            return new SandChangeAnalyzer.ColorImage(hue, saturation);
        } finally {
            blurred.release();
            hsv.release();
        }
    }

    /** Smoothed gray: the blur removes sensor noise and sand grain. */
    static GrayImage toGray(Mat frame) {
        Mat gray = new Mat();
        Mat blurred = new Mat();
        try {
            cvtColor(frame, gray, COLOR_BGR2GRAY);
            GaussianBlur(gray, blurred, new Size(5, 5), 0);
            Mat continuous = blurred.isContinuous() ? blurred : blurred.clone();
            byte[] pixels = new byte[continuous.cols() * continuous.rows()];
            continuous.data().get(pixels);
            if (continuous != blurred) {
                continuous.release();
            }
            return new GrayImage(blurred.cols(), blurred.rows(), pixels);
        } finally {
            gray.release();
            blurred.release();
        }
    }
}
