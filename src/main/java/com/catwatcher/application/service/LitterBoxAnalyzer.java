package com.catwatcher.application.service;

import com.catwatcher.domain.entity.LitterBoxConfig;
import com.catwatcher.domain.entity.LitterBoxVisit;
import com.catwatcher.domain.entity.Point2D;
import com.catwatcher.domain.entity.SandAnalysis;
import com.catwatcher.domain.entity.SurfacePolygon;
import com.catwatcher.domain.entity.PetEvent;
import com.catwatcher.domain.entity.PetEventType;
import com.catwatcher.domain.entity.TrackedObject;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * State machine for a camera dedicated to the litter box: detects entry,
 * measures the visit duration, classifies phases by movement and raises an
 * alert when visits cluster too much in a short window.
 *
 * What can and cannot be claimed: entry, exit and duration are reliable;
 * "still" and "agitated" are reasonable inferences from the motion signature.
 * Feces vs. urine do not come from movement: they come from comparing the sand
 * before vs. after (SandChangeAnalyzer, via LitterSandMonitor), attached to the
 * visit when it ends, and it is still an estimate.
 *
 * One instance per camera; synchronized because the camera thread writes
 * while the API thread reads.
 */
public class LitterBoxAnalyzer {

    /** Below this (fraction of the frame width per second) counts as still. */
    private static final double STATIONARY_THRESHOLD_FRACTION = 0.004;
    /** Window used to measure agitation (path vs. net displacement). */
    private static final Duration AGITATION_WINDOW = Duration.ofSeconds(2);
    /** Path/displacement ratio above this = back and forth in place, not walking. */
    private static final double AGITATION_RATIO_THRESHOLD = 2.5;
    /** Gaps longer than this (reconnection) are not counted. */
    private static final Duration MAX_FRAME_GAP = Duration.ofSeconds(5);
    private static final Duration ALERT_COOLDOWN = Duration.ofMinutes(15);
    private static final int MAX_STORED_VISITS = 500;

    private static final class OpenVisit {
        long trackId;
        final Instant start;
        Instant lastSeen;
        double stationarySeconds;
        double diggingSeconds;
        double totalSeconds;
        /** EXPERIMENTAL: poop seen on the sand during the visit (LitterDuringVisitWatcher). */
        int fecesSightings;
        String fecesImage;
        /** Visit event already emitted (once minVisitSeconds is reached). */
        boolean announced;

        OpenVisit(long trackId, Instant start) {
            this.trackId = trackId;
            this.start = start;
            this.lastSeen = start;
        }
    }

    private final String cameraId;
    private final LitterBoxConfig config;
    private final List<LitterBoxVisit> visits = new ArrayList<>();

    private OpenVisit openVisit;
    private Instant lastUpdate;
    private Instant lastAlertAt;

    public LitterBoxAnalyzer(String cameraId, LitterBoxConfig config) {
        this.cameraId = cameraId;
        this.config = config;
    }

    /**
     * @return events generated in this frame (frequency alert), possibly empty.
     */
    public synchronized List<PetEvent> update(List<TrackedObject> tracks, int frameWidth, Instant now) {
        return update(tracks, frameWidth, now, false);
    }

    /**
     * @param presentByImage the image shows something on the sand even without a
     *                       detection (LitterSandMonitor.observeSand): keeps the
     *                       visit open, since the detector loses a cat curled up in the box.
     */
    public synchronized List<PetEvent> update(List<TrackedObject> tracks, int frameWidth, Instant now,
                                                      boolean presentByImage) {
        double deltaSeconds = secondsSinceLastUpdate(now);
        lastUpdate = now;

        // sameKindAs: the detector flips between cat/dog for the same animal.
        Optional<TrackedObject> subject = tracks.stream()
                .filter(t -> t.objectClass().sameKindAs(config.subjectOrDefault()))
                .filter(this::insideBox)
                .max(Comparator.comparingDouble(t -> boxArea(t)));

        if (subject.isPresent()) {
            accumulate(subject.get(), deltaSeconds, frameWidth, now);
            // Visit confirmed: one event while the cat is still there (the image shows it in the box).
            if (!openVisit.announced
                    && Duration.between(openVisit.start, now).getSeconds() >= config.minVisitSecondsOrDefault()) {
                openVisit.announced = true;
                return List.of(new PetEvent(PetEventType.LITTER_BOX_VISIT, cameraId, null,
                        List.of(subject.get().trackId()), now, null, "CAT IN THE LITTER BOX"));
            }
            return List.of();
        }

        if (openVisit != null && presentByImage) {
            openVisit.lastSeen = now;
            return List.of();
        }

        // No animal in the frame: close the visit if the absence exceeded the grace period.
        if (openVisit != null
                && Duration.between(openVisit.lastSeen, now).getSeconds() >= config.absenceGraceSecondsOrDefault()) {
            return closeVisit(now);
        }
        return List.of();
    }

    private void accumulate(TrackedObject subject, double deltaSeconds, int frameWidth, Instant now) {
        if (openVisit == null) {
            openVisit = new OpenVisit(subject.trackId(), now);
            return;
        }
        // A visit is about presence, not about a track: while digging the cat moves
        // fast and the tracker loses it and recreates it with another id. Closing
        // the visit on that switch split one trip into several (observed: one 80s
        // visit became 5). Only an absence beyond absenceGraceSeconds closes it.
        openVisit.trackId = subject.trackId();

        openVisit.lastSeen = now;
        if (deltaSeconds <= 0) {
            return;
        }
        openVisit.totalSeconds += deltaSeconds;

        double speed = subject.instantSpeedPixelsPerSecond();
        if (speed < frameWidth * STATIONARY_THRESHOLD_FRACTION) {
            openVisit.stationarySeconds += deltaSeconds;
        } else if (subject.agitationRatioSince(now.minus(AGITATION_WINDOW)) >= AGITATION_RATIO_THRESHOLD) {
            openVisit.diggingSeconds += deltaSeconds;
        }
    }

    private List<PetEvent> closeVisit(Instant now) {
        OpenVisit visit = openVisit;
        openVisit = null;
        if (visit == null) {
            return List.of();
        }
        double duration = Duration.between(visit.start, visit.lastSeen).toMillis() / 1000.0;
        if (duration < config.minVisitSecondsOrDefault()) {
            return List.of(); // presence too short: detection noise, not a visit
        }

        visits.add(new LitterBoxVisit(cameraId, visit.trackId, visit.start, visit.lastSeen,
                round(duration), round(visit.stationarySeconds), round(visit.diggingSeconds), null,
                visit.fecesSightings, visit.fecesImage));
        while (visits.size() > MAX_STORED_VISITS) {
            visits.remove(0);
        }
        return frequencyAlert(now).map(List::of).orElseGet(List::of);
    }

    private Optional<PetEvent> frequencyAlert(Instant now) {
        Instant windowStart = now.minus(Duration.ofMinutes(config.frequencyAlertWindowMinutesOrDefault()));
        long recentVisits = visits.stream()
                .filter(v -> v.end().isAfter(windowStart))
                .count();
        if (recentVisits < config.frequencyAlertVisitsOrDefault()) {
            return Optional.empty();
        }
        if (lastAlertAt != null && Duration.between(lastAlertAt, now).compareTo(ALERT_COOLDOWN) < 0) {
            return Optional.empty();
        }
        lastAlertAt = now;
        return Optional.of(new PetEvent(
                PetEventType.LITTER_BOX_FREQUENCY,
                cameraId,
                null,
                List.of(),
                now,
                null,
                "%d litter box visits in %d min - worth watching (not a diagnosis)"
                        .formatted(recentVisits, config.frequencyAlertWindowMinutesOrDefault())));
    }

    private double secondsSinceLastUpdate(Instant now) {
        if (lastUpdate == null) {
            return 0;
        }
        Duration elapsed = Duration.between(lastUpdate, now);
        if (elapsed.isNegative() || elapsed.compareTo(MAX_FRAME_GAP) > 0) {
            return 0;
        }
        return elapsed.toMillis() / 1000.0;
    }

    /**
     * Margin around the sand for counting presence: a cat crouched against the
     * box wall has its center slightly outside the visible sand.
     */
    private static final double PRESENCE_MARGIN_PX = 20;

    /** Animal center over the sand, with margin (no outline: whole frame). */
    private boolean insideBox(TrackedObject track) {
        Optional<SurfacePolygon> polygon = config.sandPolygon();
        if (polygon.isEmpty()) {
            return true;
        }
        Point2D center = track.currentBox() != null
                ? new Point2D(track.currentBox().x() + track.currentBox().width() / 2,
                        track.currentBox().y() + track.currentBox().height() / 2)
                : track.currentPosition();
        return polygon.get().containsWithin(center, PRESENCE_MARGIN_PX);
    }

    public synchronized boolean hasOpenVisit() {
        return openVisit != null;
    }

    /** Start of the ongoing visit, if any. */
    public synchronized Optional<Instant> openVisitStart() {
        return openVisit == null ? Optional.empty() : Optional.of(openVisit.start);
    }

    /**
     * EXPERIMENTAL: poop seen during the ongoing visit (started at
     * {@code visitStart}). Ignored if that visit has already closed.
     */
    public synchronized void recordFecesSighting(Instant visitStart, String image) {
        if (openVisit == null || !openVisit.start.equals(visitStart)) {
            return;
        }
        openVisit.fecesSightings++;
        if (openVisit.fecesImage == null) {
            openVisit.fecesImage = image;
        }
    }

    /** EXPERIMENTAL: poop sightings in the ongoing visit (0 without a visit). */
    public synchronized int ongoingFecesSightings() {
        return openVisit == null ? 0 : openVisit.fecesSightings;
    }

    /** Most recent visit still without a sand analysis, if any. */
    public synchronized Optional<LitterBoxVisit> pendingSandAnalysis() {
        if (visits.isEmpty()) {
            return Optional.empty();
        }
        LitterBoxVisit last = visits.getLast();
        return last.sandAnalysis() == null ? Optional.of(last) : Optional.empty();
    }

    public synchronized void attachSandAnalysis(Instant visitStart, SandAnalysis analysis) {
        for (int i = visits.size() - 1; i >= 0; i--) {
            if (visits.get(i).start().equals(visitStart)) {
                visits.set(i, visits.get(i).withSandAnalysis(analysis));
                return;
            }
        }
    }

    /**
     * Today's count (since local midnight) for the video panel. Pee and poop
     * come from the sand verdict; "covered" = churned sand with no visible spot
     * (may have gone and covered it); visits still without an analysis count as
     * a visit, but not as an elimination.
     */
    public record DailyCounts(int visits, int urine, int feces, int coveredNotVisible) {
    }

    public synchronized DailyCounts todayCounts(Instant now) {
        Instant midnight = now.atZone(ZoneId.systemDefault()).toLocalDate()
                .atStartOfDay(ZoneId.systemDefault()).toInstant();
        int total = 0, urine = 0, feces = 0, covered = 0;
        for (LitterBoxVisit visit : visits) {
            if (visit.start().isBefore(midnight)) {
                continue;
            }
            total++;
            if (visit.sandAnalysis() == null) {
                continue;
            }
            switch (visit.sandAnalysis().verdict()) {
                case URINE_LIKELY -> urine++;
                case FECES_LIKELY -> feces++;
                case URINE_AND_FECES_LIKELY -> {
                    urine++;
                    feces++;
                }
                case COVERED_NOT_VISIBLE -> covered++;
                default -> { }
            }
        }
        return new DailyCounts(total, urine, feces, covered);
    }

    /** Last analyzed visit, for the notice on the video. */
    public synchronized Optional<LitterBoxVisit> lastAnalyzedVisit() {
        for (int i = visits.size() - 1; i >= 0; i--) {
            if (visits.get(i).sandAnalysis() != null) {
                return Optional.of(visits.get(i));
            }
        }
        return Optional.empty();
    }

    private static double boxArea(TrackedObject track) {
        return track.currentBox() == null ? 0 : track.currentBox().area();
    }

    public synchronized List<LitterBoxVisit> visits() {
        return List.copyOf(visits);
    }

    /** Ongoing visit, if any (seconds elapsed). */
    public synchronized Optional<Double> ongoingVisitSeconds(Instant now) {
        return openVisit == null
                ? Optional.empty()
                : Optional.of(round(Duration.between(openVisit.start, now).toMillis() / 1000.0));
    }

    private static double round(double value) {
        return Math.round(value * 10.0) / 10.0;
    }
}
