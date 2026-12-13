package com.catwatcher.domain.entity;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * A detected object that persists across frames with the same id (produced
 * by the tracker). It is the basis of every behavior rule,
 * since they need to know that "this cat in frame 100" is the same "cat in
 * frame 130".
 */
public class TrackedObject {

    /**
     * Samples older than this are dropped. A track can live for hours (a
     * sleeping cat keeps being detected), so the history needs a cap - the
     * windows used today are a few seconds long, with plenty of slack here.
     */
    private static final Duration HISTORY_RETENTION = Duration.ofMinutes(2);
    private static final int MIN_HISTORY_SAMPLES = 2;

    public record PositionSample(Point2D position, Instant timestamp) {
    }

    private final long trackId;
    private final String cameraId;
    private final ObjectClass objectClass;
    private final List<PositionSample> history = new ArrayList<>();
    private final Instant firstSeen;
    private Instant lastSeen;
    private BoundingBox currentBox;

    public TrackedObject(long trackId, String cameraId, ObjectClass objectClass, Point2D initialPosition, Instant now) {
        this(trackId, cameraId, objectClass, initialPosition, null, now);
    }

    public TrackedObject(long trackId, String cameraId, ObjectClass objectClass, Point2D initialPosition,
                          BoundingBox initialBox, Instant now) {
        this.trackId = trackId;
        this.cameraId = cameraId;
        this.objectClass = objectClass;
        this.firstSeen = now;
        this.lastSeen = now;
        this.currentBox = initialBox;
        this.history.add(new PositionSample(initialPosition, now));
    }

    public void addObservation(Point2D position, Instant now) {
        addObservation(position, null, now);
    }

    public void addObservation(Point2D position, BoundingBox box, Instant now) {
        this.history.add(new PositionSample(position, now));
        this.lastSeen = now;
        if (box != null) {
            this.currentBox = box;
        }
        trimHistory(now);
    }

    private void trimHistory(Instant now) {
        Instant cutoff = now.minus(HISTORY_RETENTION);
        while (history.size() > MIN_HISTORY_SAMPLES && history.get(0).timestamp().isBefore(cutoff)) {
            history.remove(0);
        }
    }

    public long trackId() {
        return trackId;
    }

    public String cameraId() {
        return cameraId;
    }

    public ObjectClass objectClass() {
        return objectClass;
    }

    public Instant firstSeen() {
        return firstSeen;
    }

    public Instant lastSeen() {
        return lastSeen;
    }

    public Point2D currentPosition() {
        return history.get(history.size() - 1).position();
    }

    /** Last known box, or {@code null} if the tracker did not provide one. */
    public BoundingBox currentBox() {
        return currentBox;
    }

    public List<PositionSample> history() {
        return List.copyOf(history);
    }

    /**
     * Instant speed in pixels per second, measured between the last two
     * samples. Basis of the activity index (still x moving).
     */
    public double instantSpeedPixelsPerSecond() {
        if (history.size() < 2) {
            return 0;
        }
        PositionSample previous = history.get(history.size() - 2);
        PositionSample current = history.get(history.size() - 1);
        double seconds = Duration.between(previous.timestamp(), current.timestamp()).toMillis() / 1000.0;
        if (seconds <= 0) {
            return 0;
        }
        double dx = current.position().x() - previous.position().x();
        double dy = current.position().y() - previous.position().y();
        return Math.sqrt(dx * dx + dy * dy) / seconds;
    }

    /**
     * Path travelled (sum of the steps between samples) since {@code since}.
     *
     * Combined with {@link #displacementSincePixels}, it separates "fidgeting
     * in place" from "walking": digging produces a long path with little net
     * displacement, walking produces both high.
     */
    public double pathLengthSincePixels(Instant since) {
        double total = 0;
        PositionSample previous = null;
        for (PositionSample sample : history) {
            if (sample.timestamp().isBefore(since)) {
                previous = sample;
                continue;
            }
            if (previous != null) {
                total += distance(previous.position(), sample.position());
            }
            previous = sample;
        }
        return total;
    }

    /**
     * Ratio between path travelled and net displacement since {@code since}.
     * Near 1 = straight-line motion; high values = back and forth in the same
     * place (the digging/covering signature in the litter box).
     */
    public double agitationRatioSince(Instant since) {
        double path = pathLengthSincePixels(since);
        double net = displacementSincePixels(since);
        return path / Math.max(net, 1.0);
    }

    private static double distance(Point2D a, Point2D b) {
        double dx = a.x() - b.x();
        double dy = a.y() - b.y();
        return Math.sqrt(dx * dx + dy * dy);
    }

    /**
     * Net displacement (in pixels) since {@code since}. See
     * {@link #agitationRatioSince}.
     */
    public double displacementSincePixels(Instant since) {
        Point2D reference = null;
        for (PositionSample sample : history) {
            if (!sample.timestamp().isBefore(since)) {
                reference = sample.position();
                break;
            }
        }
        if (reference == null) {
            reference = history.get(0).position();
        }
        Point2D current = currentPosition();
        double dx = current.x() - reference.x();
        double dy = current.y() - reference.y();
        return Math.sqrt(dx * dx + dy * dy);
    }
}
