package com.catwatcher.application.service;

import com.catwatcher.domain.entity.BehaviorSnapshot;
import com.catwatcher.domain.entity.BoundingBox;
import com.catwatcher.domain.entity.ObjectClass;
import com.catwatcher.domain.entity.SceneObject;
import com.catwatcher.domain.entity.PetEvent;
import com.catwatcher.domain.entity.PetEventType;
import com.catwatcher.domain.entity.SurfaceRule;
import com.catwatcher.domain.entity.TrackedObject;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Accounts for behavior from the tracks and the room's semantic map
 * (SceneMap): time on each surface, visits, activity x rest and rhythm over
 * the day. Also raises a PetEvent when a subject stays on a surface
 * that is forbidden to it.
 *
 * One instance per camera. Methods are synchronized because the camera thread
 * writes while the API thread reads the snapshot.
 *
 * What can and cannot be inferred here: position and dwell are reliable;
 * posture, interaction and action (eating, grooming, scratching) are NOT -
 * they would need pose estimation, not a bounding box. "Ate" can only be
 * inferred as a proxy ("stayed still over the bowl"), never stated.
 */
public class BehaviorAnalyzer {

    /**
     * Above this the subject counts as "moving". Expressed as a fraction of the
     * frame width per second so the threshold keeps its meaning when the
     * working resolution changes.
     */
    private static final double ACTIVITY_THRESHOLD_FRACTION = 0.015;
    /** Gaps longer than this (reconnect, stall) are not accounted for. */
    private static final Duration MAX_FRAME_GAP = Duration.ofSeconds(5);
    /** Minimum stay to count as a visit - avoids inflating the count with detection jitter. */
    private static final Duration VISIT_DEBOUNCE = Duration.ofSeconds(3);
    /**
     * How long the alert stays on screen after the subject was last seen on
     * the forbidden surface. At night the detector loses the cat for several
     * seconds in a row; without this the banner flickered and vanished before
     * anyone saw it.
     */
    private static final Duration ALERT_HOLD = Duration.ofSeconds(20);

    /** Last violation seen of a rule (key subject|surface), so the alert persists. */
    private record HeldAlert(String title, AlertLevel level, Instant lastSeen) {
    }

    /** ALERT: forbidden surface (red, raises an event). INFO: notice only (black). */
    public enum AlertLevel { ALERT, INFO }

    private record Stay(ObjectClass surface, String sceneObjectId, Instant since, boolean visitCounted) {
    }

    /**
     * Subject on a forbidden surface for longer than the rule time, right now.
     * Unlike the PetEvent (which has a cooldown and serves as history),
     * it lasts as long as the situation - it is what the live video shows.
     */
    public record ActiveAlert(long trackId, BoundingBox subjectBox, String message, AlertLevel level) {
    }

    private final String cameraId;
    private final List<SurfaceRule> forbiddenSurfaces;
    private final List<SurfaceRule> infoSurfaces;

    private final Map<String, Double> secondsOnSurface = new HashMap<>();
    private final Map<String, Integer> visitsOnSurface = new HashMap<>();
    private final Map<ObjectClass, double[]> activeSecondsByHour = new HashMap<>();
    private final Map<ObjectClass, double[]> restingSecondsByHour = new HashMap<>();
    private final Map<Long, Stay> stayByTrack = new HashMap<>();

    private Instant lastUpdate;
    private List<BehaviorSnapshot.CurrentOccupancy> currentOccupancy = List.of();
    private volatile List<ActiveAlert> activeAlerts = List.of();
    private final Map<String, HeldAlert> heldAlerts = new HashMap<>();

    public BehaviorAnalyzer(String cameraId, List<SurfaceRule> forbiddenSurfaces) {
        this(cameraId, forbiddenSurfaces, List.of());
    }

    public BehaviorAnalyzer(String cameraId, List<SurfaceRule> forbiddenSurfaces, List<SurfaceRule> infoSurfaces) {
        this.infoSurfaces = infoSurfaces == null ? List.of() : List.copyOf(infoSurfaces);
        this.cameraId = cameraId;
        this.forbiddenSurfaces = forbiddenSurfaces == null ? List.of() : List.copyOf(forbiddenSurfaces);
    }

    public synchronized List<PetEvent> update(List<TrackedObject> subjects, SceneMap scene,
                                                       int frameWidth, Instant now) {
        double deltaSeconds = secondsSinceLastUpdate(now);
        lastUpdate = now;

        List<PetEvent> events = new ArrayList<>();
        List<ActiveAlert> alerts = new ArrayList<>();
        List<BehaviorSnapshot.CurrentOccupancy> occupancy = new ArrayList<>();
        Set<Long> liveTrackIds = new HashSet<>();
        double movementThreshold = frameWidth * ACTIVITY_THRESHOLD_FRACTION;

        for (TrackedObject track : subjects) {
            liveTrackIds.add(track.trackId());
            boolean moving = track.instantSpeedPixelsPerSecond() > movementThreshold;
            accumulateActivity(track.objectClass(), moving, deltaSeconds, now);

            Optional<SceneObject> surface = scene.surfaceUnder(track.currentBox());
            Stay stay = updateStay(track, surface, now);
            if (stay != null) {
                accumulateSurfaceTime(track.objectClass(), stay.surface(), deltaSeconds);
                activeAlert(track, stay, now, forbiddenSurfaces, AlertLevel.ALERT, events).ifPresent(alerts::add);
                activeAlert(track, stay, now, infoSurfaces, AlertLevel.INFO, events).ifPresent(alerts::add);
            }

            occupancy.add(new BehaviorSnapshot.CurrentOccupancy(
                    track.trackId(),
                    track.objectClass(),
                    stay == null ? null : stay.surface(),
                    stay == null ? 0 : Duration.between(stay.since(), now).toMillis() / 1000.0,
                    moving));
        }

        stayByTrack.keySet().removeIf(trackId -> !liveTrackIds.contains(trackId));
        currentOccupancy = List.copyOf(occupancy);
        activeAlerts = withHeldAlerts(alerts, now);
        return events;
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

    private void accumulateActivity(ObjectClass subject, boolean moving, double deltaSeconds, Instant now) {
        if (deltaSeconds <= 0) {
            return;
        }
        int hour = now.atZone(ZoneId.systemDefault()).getHour();
        Map<ObjectClass, double[]> target = moving ? activeSecondsByHour : restingSecondsByHour;
        target.computeIfAbsent(subject, k -> new double[24])[hour] += deltaSeconds;
    }

    private void accumulateSurfaceTime(ObjectClass subject, ObjectClass surface, double deltaSeconds) {
        if (deltaSeconds <= 0) {
            return;
        }
        secondsOnSurface.merge(key(subject, surface), deltaSeconds, Double::sum);
    }

    /** Keeps/switches the track's current stay and counts the visit once it settles. */
    private Stay updateStay(TrackedObject track, Optional<SceneObject> surface, Instant now) {
        Stay previous = stayByTrack.get(track.trackId());

        if (surface.isEmpty()) {
            stayByTrack.remove(track.trackId());
            return null;
        }

        SceneObject current = surface.get();
        if (previous == null || !previous.sceneObjectId().equals(current.id())) {
            Stay fresh = new Stay(current.objectClass(), current.id(), now, false);
            stayByTrack.put(track.trackId(), fresh);
            return fresh;
        }

        if (!previous.visitCounted()
                && Duration.between(previous.since(), now).compareTo(VISIT_DEBOUNCE) >= 0) {
            visitsOnSurface.merge(key(track.objectClass(), previous.surface()), 1, Integer::sum);
            Stay counted = new Stay(previous.surface(), previous.sceneObjectId(), previous.since(), true);
            stayByTrack.put(track.trackId(), counted);
            return counted;
        }
        return previous;
    }

    private static Optional<SurfaceRule> matchingRule(List<SurfaceRule> rules, TrackedObject track, Stay stay,
                                                      Instant now) {
        long onSurfaceSeconds = Duration.between(stay.since(), now).getSeconds();
        // sameKindAs: a CAT rule also applies when the detector calls the cat a DOG.
        return rules.stream()
                .filter(r -> r.subject().sameKindAs(track.objectClass()) && r.surface() == stay.surface())
                .filter(r -> onSurfaceSeconds >= r.afterSeconds())
                .findFirst();
    }

    /**
     * Ongoing alert/notice for the track, if some rule matches. At the start
     * of each episode (a rule that was neither active nor "seen recently") it
     * raises a PetEvent - one per episode, not one per minute, so the
     * event log does not fill up while the cat sleeps on the couch.
     */
    private Optional<ActiveAlert> activeAlert(TrackedObject track, Stay stay, Instant now,
                                              List<SurfaceRule> rules, AlertLevel level,
                                              List<PetEvent> events) {
        return matchingRule(rules, track, stay, now).map(rule -> {
            String title = alertTitle(rule, level);
            String ruleKey = key(rule.subject(), rule.surface());
            if (!heldAlerts.containsKey(ruleKey)) {
                events.add(new PetEvent(
                        level == AlertLevel.ALERT ? PetEventType.FORBIDDEN_SURFACE
                                : PetEventType.PET_ON_SURFACE,
                        cameraId, stay.sceneObjectId(), List.of(track.trackId()), now, null, title));
            }
            heldAlerts.put(ruleKey, new HeldAlert(title, level, now));
            return new ActiveAlert(track.trackId(), track.currentBox(),
                    "%s (%ds)".formatted(title, Duration.between(stay.since(), now).getSeconds()), level);
        });
    }

    private static String alertTitle(SurfaceRule rule, AlertLevel level) {
        String subject = rule.subject().displayName();
        return level == AlertLevel.ALERT
                ? "ALERT: %s ON %s".formatted(subject, rule.surface().withArticle())
                : "%s %s".formatted(subject, rule.surface().locationPhrase());
    }

    /**
     * Adds to the ongoing alerts the ones seen recently (within ALERT_HOLD)
     * but not in this frame - without a box, since the subject is not being
     * detected right now.
     */
    private List<ActiveAlert> withHeldAlerts(List<ActiveAlert> current, Instant now) {
        heldAlerts.values().removeIf(h -> Duration.between(h.lastSeen(), now).compareTo(ALERT_HOLD) > 0);
        List<ActiveAlert> result = new ArrayList<>(current);
        for (HeldAlert held : heldAlerts.values()) {
            boolean showingNow = current.stream().anyMatch(a -> a.message().startsWith(held.title()));
            if (!showingNow) {
                long agoSeconds = Duration.between(held.lastSeen(), now).getSeconds();
                result.add(new ActiveAlert(-1, null, "%s (seen %ds ago)".formatted(held.title(), agoSeconds),
                        held.level()));
            }
        }
        return List.copyOf(result);
    }

    /**
     * Pet presumed on a surface without being detected (see
     * PresumedPetPresence): keeps the alert/notice of that surface's rule,
     * saying how long it has not been detected. Replaces the "seen Ns ago" of
     * the same rule. Call right after {@link #update}.
     *
     * <p>If the episode has not been logged yet (the detector saw the pet there
     * for less than the rule's {@code afterSeconds} and lost it, or it vanished
     * near the surface), logs the entry once the presumption reaches
     * {@code afterSeconds} - only if the detector did see the pet ON it.
     * Vanishing nearby is not enough to log: a child, called a dog by the
     * detector, walking next to the table, became "left the table". Before,
     * the presumption marked the episode as ongoing without raising an event -
     * and when the detector found the pet again the event did not come out
     * either, because the episode was already ongoing. Result: the log only
     * had the exits ("LEFT ... UNDETECTED"), never the entry.
     */
    public synchronized Optional<PetEvent> applyPresumed(Optional<PresumedPetPresence.Presumed> presumed,
                                                                  Instant now) {
        if (presumed.isEmpty()) {
            return Optional.empty();
        }
        PresumedPetPresence.Presumed p = presumed.get();
        Optional<RuleMatch> match = ruleFor(p);
        if (match.isEmpty()) {
            return Optional.empty();
        }
        SurfaceRule rule = match.get().rule();
        AlertLevel level = match.get().level();
        String title = alertTitle(rule, level);
        String ruleKey = key(rule.subject(), rule.surface());
        long seconds = Duration.between(p.lastSeen(), now).getSeconds();
        String state = p.confirmedByImage() ? "SHAPE STILL THERE" : "PRESUMED";

        Optional<PetEvent> event = Optional.empty();
        if (heldAlerts.containsKey(ruleKey)) {
            heldAlerts.put(ruleKey, new HeldAlert(title, level, now));
        } else if (p.seenOnSurface() && seconds >= rule.afterSeconds()) {
            heldAlerts.put(ruleKey, new HeldAlert(title, level, now));
            event = Optional.of(new PetEvent(
                    level == AlertLevel.ALERT ? PetEventType.FORBIDDEN_SURFACE
                            : PetEventType.PET_ON_SURFACE,
                    cameraId, null, List.of(), now, null,
                    "%s (NOT DETECTED, %s)".formatted(title, state)));
        }

        String ago = seconds < 60 ? "%dS".formatted(seconds) : "%d MIN".formatted(seconds / 60);
        String message = "%s (NOT DETECTED FOR %s, %s)".formatted(title, ago, state);
        List<ActiveAlert> result = new ArrayList<>(activeAlerts.stream()
                .filter(a -> !a.message().startsWith(title))
                .toList());
        result.add(new ActiveAlert(-1, p.lastBox(), message, level));
        activeAlerts = List.copyOf(result);
        return event;
    }

    /**
     * The presumed pet left without being detected. Raises the exit event
     * only if the episode was logged - a 1s disappearance next to the table
     * does not become "LEFT THE TABLE" without the matching entry. The name
     * comes from the rule (CAT), not from the class the detector guessed
     * (sometimes DOG).
     */
    public synchronized Optional<PetEvent> presumedLeft(PresumedPetPresence.Presumed gone, Instant now) {
        return ruleFor(gone)
                .filter(match -> heldAlerts.containsKey(key(match.rule().subject(), match.rule().surface())))
                .map(match -> new PetEvent(PetEventType.PET_ON_SURFACE, cameraId, null,
                        List.of(), now, null, "%s LEFT %s UNDETECTED".formatted(
                        match.rule().subject().displayName(), gone.surface().withArticle())));
    }

    private record RuleMatch(SurfaceRule rule, AlertLevel level) {
    }

    private Optional<RuleMatch> ruleFor(PresumedPetPresence.Presumed p) {
        Optional<RuleMatch> forbidden = forbiddenSurfaces.stream()
                .filter(r -> r.subject().sameKindAs(p.subject()) && r.surface() == p.surface()).findFirst()
                .map(r -> new RuleMatch(r, AlertLevel.ALERT));
        return forbidden.or(() -> infoSurfaces.stream()
                .filter(r -> r.subject().sameKindAs(p.subject()) && r.surface() == p.surface()).findFirst()
                .map(r -> new RuleMatch(r, AlertLevel.INFO)));
    }

    /** Ongoing alerts on this camera, for the video overlay. */
    public List<ActiveAlert> activeAlerts() {
        return activeAlerts;
    }

    public synchronized BehaviorSnapshot snapshot(SceneMap scene) {
        List<BehaviorSnapshot.SurfaceUsage> usage = secondsOnSurface.entrySet().stream()
                .map(entry -> {
                    String[] parts = entry.getKey().split("\\|");
                    ObjectClass subject = ObjectClass.valueOf(parts[0]);
                    ObjectClass surface = ObjectClass.valueOf(parts[1]);
                    return new BehaviorSnapshot.SurfaceUsage(subject, surface, round(entry.getValue()),
                            visitsOnSurface.getOrDefault(entry.getKey(), 0));
                })
                .sorted(Comparator.comparingDouble(BehaviorSnapshot.SurfaceUsage::totalSeconds).reversed())
                .toList();

        List<BehaviorSnapshot.HourlyActivity> hourly = new ArrayList<>();
        Set<ObjectClass> subjects = new HashSet<>(activeSecondsByHour.keySet());
        subjects.addAll(restingSecondsByHour.keySet());
        for (ObjectClass subject : subjects) {
            double[] active = activeSecondsByHour.getOrDefault(subject, new double[24]);
            double[] resting = restingSecondsByHour.getOrDefault(subject, new double[24]);
            for (int hour = 0; hour < 24; hour++) {
                if (active[hour] == 0 && resting[hour] == 0) {
                    continue;
                }
                hourly.add(new BehaviorSnapshot.HourlyActivity(subject, hour, round(active[hour]), round(resting[hour])));
            }
        }
        hourly.sort(Comparator.comparing((BehaviorSnapshot.HourlyActivity h) -> h.subject().name())
                .thenComparingInt(BehaviorSnapshot.HourlyActivity::hour));

        return new BehaviorSnapshot(cameraId, scene.stableObjects(), usage, hourly, currentOccupancy);
    }

    private static String key(ObjectClass subject, ObjectClass surface) {
        return subject.name() + "|" + surface.name();
    }

    private static double round(double value) {
        return Math.round(value * 10.0) / 10.0;
    }
}
