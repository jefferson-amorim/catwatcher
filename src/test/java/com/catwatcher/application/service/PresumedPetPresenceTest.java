package com.catwatcher.application.service;

import com.catwatcher.application.service.SandChangeAnalyzer.GrayImage;
import com.catwatcher.domain.entity.BoundingBox;
import com.catwatcher.domain.entity.ObjectClass;
import com.catwatcher.domain.entity.PetEvent;
import com.catwatcher.domain.entity.PetEventType;
import com.catwatcher.domain.entity.SurfaceRule;
import com.catwatcher.domain.entity.TrackedObject;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Synthetic gray room (like at night) with a real couch seat outline
 * (x 82-208, y 240-287). The curled-up cat is a lump slightly lighter than
 * the seat - as in a real night frame.
 */
class PresumedPetPresenceTest {

    private static final int W = 960;
    private static final int H = 540;
    private static final Instant T0 = Instant.parse("2026-12-12T03:00:00Z");
    private static final BoundingBox CAT_ON_COUCH = new BoundingBox(120, 225, 55, 35);
    private static final BoundingBox CAT_ON_FLOOR = new BoundingBox(400, 400, 60, 40);
    private static final BoundingBox COUCH_SEAT = new BoundingBox(82, 240, 126, 47);

    private static final Function<BoundingBox, Optional<ObjectClass>> SURFACE_UNDER =
            box -> COUCH_SEAT.expanded(5).contains(box.bottomCenter())
                    ? Optional.of(ObjectClass.COUCH) : Optional.empty();

    private final PresumedPetPresence presence = new PresumedPetPresence(Set.of(ObjectClass.COUCH));

    private static GrayImage room(long seed, boolean catLump) {
        Random random = new Random(seed);
        byte[] px = new byte[W * H];
        for (int i = 0; i < px.length; i++) {
            px[i] = (byte) (110 + random.nextInt(5) - 2);
        }
        if (catLump) {
            for (int y = 232; y < 258; y++) {
                for (int x = 125; x < 170; x++) {
                    px[y * W + x] = (byte) (140 + random.nextInt(9) - 4); // fur: lighter and textured
                }
            }
        }
        return new GrayImage(W, H, px);
    }

    private static TrackedObject cat(BoundingBox box, Instant seenAt) {
        return new TrackedObject(1, "cam-02", ObjectClass.CAT, box.centroid(), box, seenAt);
    }

    private Optional<PresumedPetPresence.Presumed> tick(int second, boolean lump, List<TrackedObject> tracks) {
        return presence.update(room(second, lump), true, tracks, SURFACE_UNDER, T0.plusSeconds(second));
    }

    /** Empty room for more than a minute: reference taken. */
    private void quietRoom() {
        for (int second = 0; second <= 70; second += 10) {
            tick(second, false, List.of());
        }
    }

    @Test
    void catThatLaysDownOnTheCouchStaysPresumedWhileTheLumpIsThere() {
        quietRoom();
        TrackedObject cat = cat(CAT_ON_COUCH, T0.plusSeconds(100));
        assertTrue(tick(100, true, List.of(cat)).isEmpty(), "seen: the normal notice handles it");

        // Curled up: the detector loses it. Much later, the lump is still there.
        for (int second = 101; second <= 3600; second += 300) {
            Optional<PresumedPetPresence.Presumed> presumed = tick(second, true, List.of(cat));
            assertTrue(presumed.isPresent(), "presumed at t=" + second);
            assertEquals(ObjectClass.COUCH, presumed.get().surface());
            assertTrue(presumed.get().confirmedByImage());
        }
    }

    @Test
    void presumptionEndsWhenTheLumpIsGone() {
        quietRoom();
        TrackedObject cat = cat(CAT_ON_COUCH, T0.plusSeconds(100));
        tick(100, true, List.of(cat));
        assertTrue(tick(101, true, List.of(cat)).isPresent());

        // Left unseen: the seat matches the reference again.
        assertTrue(tick(102, false, List.of()).isPresent(), "a single reading is not enough");
        tick(103, false, List.of());
        assertFalse(tick(104, false, List.of()).isPresent(), "3 readings without the lump: it left");
        assertFalse(tick(110, true, List.of()).isPresent(), "does not presume again without seeing the cat");
    }

    @Test
    void catLostOnTheFloorIsNotPresumed() {
        quietRoom();
        TrackedObject cat = cat(CAT_ON_FLOOR, T0.plusSeconds(100));
        tick(100, false, List.of(cat));
        assertFalse(tick(101, false, List.of(cat)).isPresent());
    }

    @Test
    void seeingTheCatAgainEndsThePresumption() {
        quietRoom();
        tick(100, true, List.of(cat(CAT_ON_COUCH, T0.plusSeconds(100))));
        assertTrue(tick(101, true, List.of()).isPresent());
        assertFalse(tick(102, false, List.of(cat(CAT_ON_FLOOR, T0.plusSeconds(102)))).isPresent());
    }

    @Test
    void withoutReferenceMemoryAloneLastsTenMinutes() {
        // Server just started: no photo of the empty room.
        tick(0, true, List.of(cat(CAT_ON_COUCH, T0)));
        assertTrue(tick(5, true, List.of()).isPresent());
        Optional<PresumedPetPresence.Presumed> later = tick(9 * 60, true, List.of());
        assertTrue(later.isPresent());
        assertFalse(later.get().confirmedByImage());
        assertFalse(tick(11 * 60, true, List.of()).isPresent(), "memory only: expires in 10 min");
    }

    @Test
    void lightsSwitchingKeepsMemoryButCannotConfirm() {
        quietRoom();
        tick(100, true, List.of(cat(CAT_ON_COUCH, T0.plusSeconds(100))));
        // Lights on: day mode, the (night) reference does not apply.
        Optional<PresumedPetPresence.Presumed> presumed = presence.update(room(101, true), false, List.of(),
                SURFACE_UNDER, T0.plusSeconds(101));
        assertTrue(presumed.isPresent());
        assertFalse(presumed.get().confirmedByImage());
    }

    @Test
    void behaviorAnalyzerKeepsTheCouchNoticeWithHowLongAgo() {
        BehaviorAnalyzer analyzer = new BehaviorAnalyzer("cam-02", List.of(),
                List.of(new SurfaceRule(ObjectClass.CAT, ObjectClass.COUCH, 2)));
        Instant now = T0.plusSeconds(300);
        analyzer.applyPresumed(Optional.of(new PresumedPetPresence.Presumed(ObjectClass.DOG, ObjectClass.COUCH,
                CAT_ON_COUCH, T0, true, 0.4, true)), now);

        List<BehaviorAnalyzer.ActiveAlert> alerts = analyzer.activeAlerts();
        assertEquals(1, alerts.size());
        assertEquals(BehaviorAnalyzer.AlertLevel.INFO, alerts.getFirst().level());
        assertTrue(alerts.getFirst().message().contains("NOT DETECTED FOR 5 MIN"), alerts.getFirst().message());
        assertTrue(alerts.getFirst().message().contains("SHAPE STILL THERE"));
    }

    private static final BoundingBox CAT_ON_TABLE = new BoundingBox(600, 150, 80, 60);

    private static Optional<PresumedPetPresence.Presumed> onTable(boolean confirmed) {
        // The detector sometimes calls the cat a dog: the CAT rule still applies.
        return Optional.of(new PresumedPetPresence.Presumed(ObjectClass.DOG, ObjectClass.DINING_TABLE,
                CAT_ON_TABLE, T0, confirmed, 0.3, true));
    }

    /** Vanished next to the table (a person the detector calls a dog also falls here): not logged as an alert. */
    @Test
    void vanishingNextToTheTableIsNotLoggedAsBeingOnIt() {
        BehaviorAnalyzer analyzer = new BehaviorAnalyzer("cam-02",
                List.of(new SurfaceRule(ObjectClass.CAT, ObjectClass.DINING_TABLE, 2)), List.of());
        Optional<PresumedPetPresence.Presumed> near = Optional.of(new PresumedPetPresence.Presumed(
                ObjectClass.DOG, ObjectClass.DINING_TABLE, CAT_ON_TABLE, T0, true, 0.5, false));

        assertTrue(analyzer.applyPresumed(near, T0.plusSeconds(30)).isEmpty());
        assertTrue(analyzer.presumedLeft(near.orElseThrow(), T0.plusSeconds(40)).isEmpty());
        assertEquals(1, analyzer.activeAlerts().size(), "the notice stays on the video");
    }

    /**
     * Real case: the detector saw the cat on the table for less than
     * afterSeconds and lost it. The presumption held the episode without
     * logging the entry, and the log only showed "LEFT THE TABLE UNDETECTED".
     */
    @Test
    void presumedPresenceLogsTheEntryOnceItLastsTheRuleTime() {
        BehaviorAnalyzer analyzer = new BehaviorAnalyzer("cam-02",
                List.of(new SurfaceRule(ObjectClass.CAT, ObjectClass.DINING_TABLE, 2)), List.of());

        assertTrue(analyzer.applyPresumed(onTable(true), T0.plusSeconds(1)).isEmpty(), "not 2s yet");
        Optional<PetEvent> entry = analyzer.applyPresumed(onTable(true), T0.plusSeconds(3));
        assertTrue(entry.isPresent());
        assertEquals(PetEventType.FORBIDDEN_SURFACE, entry.get().type());
        assertEquals("ALERT: CAT ON THE TABLE (NOT DETECTED, SHAPE STILL THERE)", entry.get().details());
        assertTrue(analyzer.applyPresumed(onTable(true), T0.plusSeconds(10)).isEmpty(), "one event per episode");

        Optional<PetEvent> exit = analyzer.presumedLeft(onTable(true).orElseThrow(), T0.plusSeconds(20));
        assertEquals("CAT LEFT THE TABLE UNDETECTED", exit.orElseThrow().details());
    }

    @Test
    void briefPresumptionLogsNeitherEntryNorExit() {
        BehaviorAnalyzer analyzer = new BehaviorAnalyzer("cam-02",
                List.of(new SurfaceRule(ObjectClass.CAT, ObjectClass.DINING_TABLE, 2)), List.of());

        assertTrue(analyzer.applyPresumed(onTable(false), T0.plusSeconds(1)).isEmpty());
        assertTrue(analyzer.presumedLeft(onTable(false).orElseThrow(), T0.plusSeconds(1)).isEmpty(),
                "no logged entry, no exit");
    }

    /** Last seen mid-jump, in front of the couch (bottom of the box below the seat). */
    private static final BoundingBox CAT_JUMPING = new BoundingBox(110, 250, 60, 70);

    private final PresumedPetPresence withBounds = new PresumedPetPresence(Set.of(ObjectClass.COUCH),
            java.util.Map.of(ObjectClass.COUCH, COUCH_SEAT));

    private Optional<PresumedPetPresence.Presumed> tickWithBounds(int second, boolean lump, List<TrackedObject> tracks) {
        return withBounds.update(room(second, lump), true, tracks, SURFACE_UNDER, T0.plusSeconds(second));
    }

    @Test
    void lostWhileJumpingOntoTheCouchIsPresumedWhenTheSeatChanged() {
        for (int second = 0; second <= 70; second += 10) {
            tickWithBounds(second, false, List.of());
        }
        tickWithBounds(100, false, List.of(cat(CAT_JUMPING, T0.plusSeconds(100))));
        Optional<PresumedPetPresence.Presumed> presumed = tickWithBounds(101, true, List.of());
        assertTrue(presumed.isPresent(), "vanished nearby and the seat changed");
        assertEquals(ObjectClass.COUCH, presumed.get().surface());
        assertTrue(withBounds.takeVanishReport().orElseThrow().contains("presumed"));
    }

    @Test
    void lostNearTheCouchWithoutChangeIsNotPresumed() {
        for (int second = 0; second <= 70; second += 10) {
            tickWithBounds(second, false, List.of());
        }
        tickWithBounds(100, false, List.of(cat(CAT_JUMPING, T0.plusSeconds(100))));
        assertFalse(tickWithBounds(101, false, List.of()).isPresent(), "walked by and left");
        assertTrue(withBounds.takeVanishReport().orElseThrow().contains("discarded"));
    }

    @Test
    void lostNearTheCouchWithoutReferenceIsNotPresumed() {
        tickWithBounds(0, false, List.of(cat(CAT_JUMPING, T0)));
        assertFalse(tickWithBounds(1, true, List.of()).isPresent(), "without a reference it cannot confirm");
    }
}
