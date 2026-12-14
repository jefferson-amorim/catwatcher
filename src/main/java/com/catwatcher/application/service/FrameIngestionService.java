package com.catwatcher.application.service;

import com.catwatcher.domain.entity.BoundingBox;
import com.catwatcher.domain.entity.Camera;
import com.catwatcher.domain.entity.DetectedObject;
import com.catwatcher.domain.entity.Point2D;
import com.catwatcher.domain.entity.ObjectClass;
import com.catwatcher.domain.entity.SceneObject;
import com.catwatcher.domain.entity.PetEvent;
import com.catwatcher.domain.entity.PetEventType;
import com.catwatcher.domain.entity.SurfacePolygon;
import com.catwatcher.domain.entity.TrackedObject;
import com.catwatcher.domain.port.CameraStreamPort;
import com.catwatcher.domain.port.EventRepositoryPort;
import com.catwatcher.domain.port.ObjectDetectorPort;
import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.Point;
import org.bytedeco.opencv.opencv_core.Scalar;
import org.bytedeco.opencv.opencv_core.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;

import static org.bytedeco.opencv.global.opencv_imgproc.FONT_HERSHEY_SIMPLEX;
import static org.bytedeco.opencv.global.opencv_imgproc.line;
import static org.bytedeco.opencv.global.opencv_imgproc.putText;
import static org.bytedeco.opencv.global.opencv_imgproc.rectangle;
import static org.bytedeco.opencv.global.opencv_imgproc.resize;

/**
 * Full pipeline for a single camera: read frame -> detect objects ->
 * update tracks -> evaluate the surface and litter box rules ->
 * persist events.
 *
 * Runs on its own thread (see CameraOrchestrator). Reconnects automatically
 * if the stream drops, which is common with consumer Wi-Fi cameras like the
 * Mibo.
 */
public class FrameIngestionService implements Runnable {

    private static final Logger log = LoggerFactory.getLogger(FrameIngestionService.class);
    private static final long RECONNECT_DELAY_MS = 5000;

    /** Maximum working width of the pipeline (detection + live view). Larger frames
     * (e.g. the 1920x1080 mainstream) are downscaled keeping the aspect ratio, so we do
     * not pay the CPU cost of running detection at high resolution for nothing, nor
     * distort the image as happened with the camera's 4:3 substream. */
    private static final int MAX_FRAME_WIDTH = 960;

    /** BGR colors: detected subjects in green, room surfaces in blue. */
    private static final Scalar SUBJECT_COLOR = new Scalar(0, 255, 0, 0);
    private static final Scalar SCENE_COLOR = new Scalar(255, 160, 0, 0);
    /** Red (BGR) for the forbidden surface alert. */
    private static final Scalar ALERT_COLOR = new Scalar(0, 0, 255, 0);
    private static final Scalar ALERT_TEXT_COLOR = new Scalar(255, 255, 255, 0);
    /** Informational notice: black background, white text/box. */
    private static final Scalar INFO_COLOR = new Scalar(0, 0, 0, 0);
    private static final Scalar INFO_BOX_COLOR = new Scalar(255, 255, 255, 0);
    /** How long the result of the last litter box visit stays on the video. */
    private static final Duration LITTER_RESULT_DISPLAY = Duration.ofMinutes(5);
    private static final java.time.format.DateTimeFormatter LITTER_TIME =
            java.time.format.DateTimeFormatter.ofPattern("HH:mm").withZone(java.time.ZoneId.systemDefault());

    private final Camera camera;
    private final CameraStreamPort cameraStream;
    private final ObjectDetectorPort objectDetector;
    private final EventRepositoryPort eventRepository;
    private final LiveFrameBroadcaster liveFrameBroadcaster;
    private final NotificationService notificationService;
    private final CentroidTracker tracker;
    private final SceneMap sceneMap;
    private final BehaviorAnalyzer behaviorAnalyzer;
    /** Null when the camera does not watch a litter box (the usual case). */
    private final LitterBoxAnalyzer litterBoxAnalyzer;
    /** Null without a litter box or without a configured sandArea. */
    private final LitterSandMonitor litterSandMonitor;

    /** A lying pet the detector lost on a watched surface; null without pet rules. */
    private final PresumedPetPresence presumedPresence;
    private static final java.time.format.DateTimeFormatter EVENT_STAMP =
            java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").withZone(java.time.ZoneId.systemDefault());
    private static final java.time.format.DateTimeFormatter FILE_STAMP =
            java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(java.time.ZoneId.systemDefault());

    /** Null when nightContrastBoost is off. */
    private final NightContrast nightContrast;
    private Boolean lastInfrared;

    private volatile boolean running = true;
    private Instant lastDetectionAt;
    private List<DetectedObject> lastSubjectDetections = List.of();

    public FrameIngestionService(Camera camera, CameraStreamPort cameraStream, ObjectDetectorPort objectDetector,
                                  EventRepositoryPort eventRepository,
                                  LiveFrameBroadcaster liveFrameBroadcaster,
                                  NotificationService notificationService) {
        this.camera = camera;
        this.cameraStream = cameraStream;
        this.objectDetector = objectDetector;
        this.eventRepository = eventRepository;
        this.liveFrameBroadcaster = liveFrameBroadcaster;
        this.notificationService = notificationService;
        this.tracker = new CentroidTracker(camera.id());
        this.sceneMap = new SceneMap(camera.id(), camera.expectedSurfaces(), camera.fixedSurfaces());
        this.behaviorAnalyzer = new BehaviorAnalyzer(camera.id(), camera.forbiddenSurfaces(), camera.infoSurfaces());
        this.nightContrast = camera.nightContrastBoostOrDefault() ? new NightContrast() : null;
        java.util.Set<ObjectClass> watched = java.util.stream.Stream
                .concat(camera.forbiddenSurfaces().stream(), camera.infoSurfaces().stream())
                .filter(rule -> rule.subject().isAnimal())
                .map(com.catwatcher.domain.entity.SurfaceRule::surface)
                .collect(java.util.stream.Collectors.toSet());
        this.presumedPresence = camera.litterBox() != null || watched.isEmpty()
                ? null
                : new PresumedPetPresence(watched, camera.fixedSurfaces().stream()
                        .filter(f -> watched.contains(f.surface()))
                        .collect(java.util.stream.Collectors.toMap(
                                com.catwatcher.domain.entity.FixedSurface::surface, f -> f.area().bounds(),
                                (a, b) -> a)));
        this.litterBoxAnalyzer = camera.litterBox() == null
                ? null
                : new LitterBoxAnalyzer(camera.id(), camera.litterBox());
        this.litterSandMonitor = camera.litterBox() == null
                ? null
                : camera.litterBox().sandPolygon()
                        .map(sand -> new LitterSandMonitor(sand, Path.of("data", "litterbox", camera.id()),
                                camera.litterBox().digToFloorMeansFecesOrDefault(),
                                camera.litterBox().watchDuringVisitOrDefault()))
                        .orElse(null);
    }

    public SceneMap sceneMap() {
        return sceneMap;
    }

    public BehaviorAnalyzer behaviorAnalyzer() {
        return behaviorAnalyzer;
    }

    /** {@code null} if this camera does not watch a litter box. */
    public LitterBoxAnalyzer litterBoxAnalyzer() {
        return litterBoxAnalyzer;
    }

    @Override
    public void run() {
        cameraStream.connect();
        while (running) {
            if (!cameraStream.isConnected()) {
                log.warn("Camera {} disconnected, trying to reconnect in {}ms", camera.id(), RECONNECT_DELAY_MS);
                sleep(RECONNECT_DELAY_MS);
                cameraStream.connect();
                continue;
            }

            Mat frame = cameraStream.readFrame();
            if (frame == null) {
                continue;
            }
            liveFrameBroadcaster.recordSourceSize(camera.id(), frame.cols(), frame.rows());
            frame = downscale(frame, MAX_FRAME_WIDTH);

            Instant now = Instant.now();

            if (!shouldDetect(now)) {
                // Between inferences: the video keeps the full frame rate,
                // reusing the last boxes so the overlay does not flicker.
                drawScene(frame);
                drawDetections(frame, lastSubjectDetections);
                drawAlerts(frame);
                liveFrameBroadcaster.publish(camera.id(), frame);
                continue;
            }
            lastDetectionAt = now;

            boolean infrared = NightContrast.isInfrared(frame);
            List<DetectedObject> detections = detect(frame, infrared);

            // Furniture is not tracked as a subject: it feeds the semantic map of
            // the room (only those listed in expectedSurfaces, see SceneMap). The
            // litter box camera has no map: the detector called the box a
            // "microwave".
            List<DetectedObject> scenery = litterBoxAnalyzer != null ? List.of() : detections.stream()
                    .filter(d -> d.objectClass().isScenery())
                    .toList();
            // Subjects: only the pet and people. Everything else COCO finds in a
            // home (backpack, car, bus...) was noise.
            List<DetectedObject> subjects = detections.stream()
                    .filter(d -> d.objectClass().isAnimal() || d.objectClass() == ObjectClass.PERSON)
                    .toList();
            lastSubjectDetections = subjects;

            sceneMap.update(scenery, now);
            List<TrackedObject> tracks = tracker.update(subjects, now);

            // Events of this reading: saved after drawing, with the image of the moment.
            List<PetEvent> readingEvents = new java.util.ArrayList<>();
            readingEvents.addAll(behaviorAnalyzer.update(tracks, sceneMap, frame.cols(), now));
            if (presumedPresence != null) {
                updatePresumedPresence(frame, tracks, now).ifPresent(readingEvents::add);
            }

            if (litterBoxAnalyzer != null) {
                boolean sandOccupied = litterSandMonitor != null && litterSandMonitor.observeSand(frame, tracks, now);
                readingEvents.addAll(litterBoxAnalyzer.update(tracks, frame.cols(), now, sandOccupied));
                if (litterSandMonitor != null) {
                    // This event's image is the diff one (sand before vs. after, spots marked).
                    litterSandMonitor.update(frame, tracks, litterBoxAnalyzer, now)
                            .ifPresent(analysis -> readingEvents.add(new PetEvent(
                                    PetEventType.LITTER_BOX_ELIMINATION, camera.id(), null, List.of(), now,
                                    analysis.diffImage(), analysis.display() + " - " + analysis.note())));
                }
            }

            drawScene(frame);
            drawDetections(frame, subjects);
            drawAlerts(frame);
            liveFrameBroadcaster.publish(camera.id(), frame);
            saveEvents(readingEvents, frame, now);
        }
        cameraStream.disconnect();
    }

    public void stop() {
        running = false;
    }

    /**
     * Runs the detector; in night mode, with nightContrastBoost, on a copy with
     * enhanced contrast (the boxes apply to the original frame: same size).
     */
    private boolean lastFrameInfrared;

    private List<DetectedObject> detect(Mat frame, boolean infrared) {
        lastFrameInfrared = infrared;
        if (nightContrast == null) {
            return objectDetector.detect(frame);
        }
        if (!Boolean.valueOf(infrared).equals(lastInfrared)) {
            log.info("Camera {}: {}", camera.id(), infrared
                    ? "night mode (infrared) - enhancing contrast for the detector"
                    : "color mode - detection without enhancement");
            lastInfrared = infrared;
        }
        if (!infrared) {
            return objectDetector.detect(frame);
        }
        Mat enhanced = nightContrast.enhance(frame);
        try {
            return objectDetector.detect(enhanced);
        } finally {
            enhanced.release();
        }
    }

    /**
     * A pet that lay down and vanished for the detector on a watched surface:
     * keeps the notice while the shape is still there. Saves images at the start
     * and end of each presumption (data/presence/<camera>/) to calibrate thresholds.
     */
    private java.util.Optional<PetEvent> updatePresumedPresence(Mat frame, List<TrackedObject> tracks,
                                                                        Instant now) {
        java.util.Optional<PresumedPetPresence.Presumed> before = presumedPresence.current();
        boolean wasPresumed = presumedPresence.current().isPresent();
        java.util.Optional<PresumedPetPresence.Presumed> presumed = presumedPresence.update(
                LitterSandMonitor.toGray(frame), lastFrameInfrared, tracks, sceneMap::surfaceClassUnder, now);
        boolean petVisible = tracks.stream().anyMatch(t -> t.objectClass().isAnimal() && now.equals(t.lastSeen()));
        java.util.Optional<String> vanish = presumedPresence.takeVanishReport();
        if (vanish.isPresent()) {
            // Every vanish near/on a watched surface: log + images, presumed or not.
            log.info("Camera {}: pet {}", camera.id(), vanish.get());
            if (!vanish.get().startsWith("vanished far")) {
                saveCalibration(frame, presumed.isPresent() ? "vanished-presumed" : "vanished-discarded", true);
            }
        }
        java.util.Optional<PetEvent> event = java.util.Optional.empty();
        if (wasPresumed && presumed.isEmpty() && !petVisible) {
            log.info("Camera {}: shape left the surface - pet left undetected", camera.id());
            saveCalibration(frame, "end", false);
            event = behaviorAnalyzer.presumedLeft(before.orElseThrow(), now);
        }
        java.util.Optional<PetEvent> entered = behaviorAnalyzer.applyPresumed(presumed, now);
        return event.or(() -> entered);
    }

    /**
     * Saves the reading's events to the log, with the video image of that
     * moment (with boxes, outlines and banners) in data/events/images/, and
     * hands them to the notifications (which pick the types that notify).
     * An event that already has its own image (e.g. the sand diff) keeps it.
     */
    private void saveEvents(List<PetEvent> events, Mat frame, Instant now) {
        if (events.isEmpty()) {
            return;
        }
        String snapshot = null;
        if (events.stream().anyMatch(e -> e.snapshotPath() == null)) {
            try {
                Path dir = Path.of("data", "events", "images");
                java.nio.file.Files.createDirectories(dir);
                Path file = dir.resolve("%s-%s.jpg".formatted(EVENT_STAMP.format(now), camera.id()));
                if (org.bytedeco.opencv.global.opencv_imgcodecs.imwrite(file.toString(), frame)) {
                    snapshot = file.toString();
                }
            } catch (java.io.IOException | RuntimeException e) {
                log.warn("Could not save the event image: {}", e.getMessage());
            }
        }
        for (PetEvent event : events) {
            PetEvent withImage = event.snapshotPath() != null ? event : new PetEvent(
                    event.type(), event.cameraId(), event.surfaceId(), event.trackIds(), event.timestamp(),
                    snapshot, event.details());
            log.info("Event {} on camera {}: {}", event.type(), camera.id(), event.details());
            eventRepository.save(withImage);
            notificationService.publish(withImage, camera.name());
        }
    }

    private void saveCalibration(Mat frame, String label, boolean withReference) {
        try {
            Path dir = Path.of("data", "presence", camera.id());
            java.nio.file.Files.createDirectories(dir);
            String stamp = FILE_STAMP.format(Instant.now());
            org.bytedeco.opencv.global.opencv_imgcodecs.imwrite(
                    dir.resolve(stamp + "-" + label + ".jpg").toString(), frame);
            SandChangeAnalyzer.GrayImage reference = presumedPresence.reference();
            if (withReference && reference != null) {
                Mat gray = new Mat(reference.height(), reference.width(),
                        org.bytedeco.opencv.global.opencv_core.CV_8UC1);
                try {
                    gray.data().put(reference.pixels());
                    org.bytedeco.opencv.global.opencv_imgcodecs.imwrite(
                            dir.resolve(stamp + "-reference.jpg").toString(), gray);
                } finally {
                    gray.release();
                }
            }
        } catch (java.io.IOException | RuntimeException e) {
            log.warn("Could not save the presence calibration image: {}", e.getMessage());
        }
    }

    /**
     * Honors the configured {@code detectionFps}. Without it, detects on every
     * frame.
     */
    private boolean shouldDetect(Instant now) {
        Double fps = camera.detectionFps();
        // Litter box: more readings during the visit; the window in which poop
        // is exposed before being covered is only a few seconds.
        if (litterBoxAnalyzer != null && camera.litterBox().visitDetectionFps() != null
                && litterBoxAnalyzer.hasOpenVisit()) {
            fps = camera.litterBox().visitDetectionFps();
        }
        if (fps == null || fps <= 0) {
            return true;
        }
        if (lastDetectionAt == null) {
            return true;
        }
        long minIntervalMillis = (long) (1000.0 / fps);
        return Duration.between(lastDetectionAt, now).toMillis() >= minIntervalMillis;
    }

    /** Downscales the frame to at most {@code maxWidth} wide, keeping the aspect ratio
     * (no distortion). Frames already below the limit pass through. */
    private Mat downscale(Mat frame, int maxWidth) {
        if (frame.cols() <= maxWidth) {
            return frame;
        }
        double scale = maxWidth / (double) frame.cols();
        int newHeight = (int) Math.round(frame.rows() * scale);
        Mat resized = new Mat();
        resize(frame, resized, new Size(maxWidth, newHeight));
        return resized;
    }

    /** Draws the consolidated surfaces (blue), so you can check by eye what the system takes as "couch", "table", etc. */
    private void drawScene(Mat frame) {
        if (litterBoxAnalyzer != null) {
            drawLitterBox(frame);
            return;
        }
        for (SceneObject object : sceneMap.stableObjects()) {
            BoundingBox box = object.box();
            if (object.outline() != null) {
                drawOutline(frame, object.outline());
            } else {
                Point topLeft = new Point((int) box.x(), (int) box.y());
                Point bottomRight = new Point((int) box.right(), (int) box.bottom());
                rectangle(frame, topLeft, bottomRight, SCENE_COLOR, 1, 8, 0);
            }
            putText(frame, object.objectClass().name(), new Point((int) box.x(), Math.max(10, (int) box.y() - 4)),
                    FONT_HERSHEY_SIMPLEX, 0.4, SCENE_COLOR, 1, 8, false);
        }
    }

    /**
     * Litter box camera: sand outline, and a black banner with the ongoing
     * visit or the result of the last one (for LITTER_RESULT_DISPLAY).
     */
    private void drawLitterBox(Mat frame) {
        camera.litterBox().sandPolygon().ifPresent(p -> drawOutline(frame, p));
        Instant now = Instant.now();

        // Fixed top panel: today's count, always visible (even at zero).
        LitterBoxAnalyzer.DailyCounts today = litterBoxAnalyzer.todayCounts(now);
        String counts = "TODAY: %d VISIT%s | PEE: %d | POOP: %d".formatted(
                today.visits(), today.visits() == 1 ? "" : "S", today.urine(), today.feces());
        if (today.coveredNotVisible() > 0) {
            counts += " | COVERED: %d".formatted(today.coveredNotVisible());
        }
        rectangle(frame, new Point(0, 0), new Point(frame.cols(), 34), INFO_COLOR, -1, 8, 0);
        putText(frame, counts, new Point(12, 24), FONT_HERSHEY_SIMPLEX, 0.75, ALERT_TEXT_COLOR, 2, 8, false);

        // EXPERIMENTAL: poop seen during the visit - thin red box where it was seen.
        if (litterSandMonitor != null) {
            for (BoundingBox seen : litterSandMonitor.duringVisitSightings()) {
                BoundingBox box = seen.expanded(4);
                rectangle(frame, new Point((int) box.x(), (int) box.y()),
                        new Point((int) box.right(), (int) box.bottom()), ALERT_COLOR, 2, 8, 0);
                putText(frame, "POOP? (EXP)", new Point((int) box.x(), Math.max(46, (int) box.y() - 4)),
                        FONT_HERSHEY_SIMPLEX, 0.45, ALERT_COLOR, 1, 8, false);
            }
        }
        String seenDuring = " | POOP SEEN (EXP)";
        String status = litterBoxAnalyzer.ongoingVisitSeconds(now)
                .map(seconds -> "CAT IN THE LITTER BOX (%.0fs)".formatted(seconds)
                        + (litterBoxAnalyzer.ongoingFecesSightings() > 0 ? seenDuring : ""))
                .orElseGet(() -> litterBoxAnalyzer.lastAnalyzedVisit()
                        .filter(v -> Duration.between(v.end(), now).compareTo(LITTER_RESULT_DISPLAY) < 0)
                        .map(v -> "LAST VISIT %s: %s".formatted(
                                LITTER_TIME.format(v.start()), v.sandAnalysis().display())
                                + (v.experimentalFecesSightings() > 0 ? seenDuring : ""))
                        .orElse(null));
        if (status != null) {
            int top = frame.rows() - 34;
            rectangle(frame, new Point(0, top), new Point(frame.cols(), frame.rows()), INFO_COLOR, -1, 8, 0);
            putText(frame, status, new Point(12, top + 24), FONT_HERSHEY_SIMPLEX, 0.75, ALERT_TEXT_COLOR, 2, 8, false);
        }
    }

    /** Outline of a hand-marked surface, edge by edge. */
    private void drawOutline(Mat frame, SurfacePolygon outline) {
        List<Point2D> points = outline.points();
        for (int i = 0; i < points.size(); i++) {
            Point2D a = points.get(i);
            Point2D b = points.get((i + 1) % points.size());
            line(frame, new Point((int) a.x(), (int) a.y()), new Point((int) b.x(), (int) b.y()), SCENE_COLOR, 2, 8, 0);
        }
    }

    private void drawDetections(Mat frame, List<DetectedObject> detections) {
        for (DetectedObject detection : detections) {
            Point topLeft = new Point((int) detection.x(), (int) detection.y());
            Point bottomRight = new Point((int) (detection.x() + detection.width()), (int) (detection.y() + detection.height()));
            rectangle(frame, topLeft, bottomRight, SUBJECT_COLOR, 2, 8, 0);
            String label = String.format(Locale.ROOT, "%s %.0f%%", detection.objectClass().displayLabel(), detection.confidence() * 100);
            putText(frame, label, new Point((int) detection.x(), Math.max(0, (int) detection.y() - 6)),
                    FONT_HERSHEY_SIMPLEX, 0.5, SUBJECT_COLOR, 1, 8, false);
        }
    }

    /**
     * Alerts (red, forbidden surface) and notices (black, informational): a box on the
     * subject and a banner at the top of the video with the message. Drawn on every
     * frame (including between inferences) while the alert is active.
     */
    private void drawAlerts(Mat frame) {
        List<BehaviorAnalyzer.ActiveAlert> alerts = behaviorAnalyzer.activeAlerts();
        if (alerts.isEmpty()) {
            return;
        }
        int bannerHeight = 34;
        int y = 0;
        // Alert (red) always above notice (black).
        List<BehaviorAnalyzer.ActiveAlert> ordered = alerts.stream()
                .sorted(java.util.Comparator.comparing(BehaviorAnalyzer.ActiveAlert::level))
                .toList();
        for (BehaviorAnalyzer.ActiveAlert alert : ordered) {
            boolean critical = alert.level() == BehaviorAnalyzer.AlertLevel.ALERT;
            BoundingBox box = alert.subjectBox();
            if (box != null) {
                rectangle(frame, new Point((int) box.x(), (int) box.y()),
                        new Point((int) box.right(), (int) box.bottom()),
                        critical ? ALERT_COLOR : INFO_BOX_COLOR, critical ? 4 : 2, 8, 0);
            }
            rectangle(frame, new Point(0, y), new Point(frame.cols(), y + bannerHeight),
                    critical ? ALERT_COLOR : INFO_COLOR, -1, 8, 0);
            putText(frame, alert.message(), new Point(12, y + 24),
                    FONT_HERSHEY_SIMPLEX, 0.75, ALERT_TEXT_COLOR, 2, 8, false);
            y += bannerHeight;
        }
    }

    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            running = false;
        }
    }
}
