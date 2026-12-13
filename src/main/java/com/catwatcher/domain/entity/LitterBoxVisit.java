package com.catwatcher.domain.entity;

import java.time.Instant;

/**
 * A complete litter box visit.
 *
 * The phases are inferred from the bounding box motion signature, not from
 * the animal's posture (a bounding box shows neither paws nor hips):
 *  - {@code stationarySeconds}: nearly still - likely eliminating
 *  - {@code diggingSeconds}: a lot of path travelled with little net
 *    displacement, i.e. fidgeting in place - likely digging/covering
 *
 * Known limit: cats also dig BEFORE eliminating (to make the hole), so
 * {@code diggingSeconds} adds up both phases and cannot mark "covered at the
 * end". Nor can it tell feces from urine.
 */
public record LitterBoxVisit(
        String cameraId,
        long trackId,
        Instant start,
        Instant end,
        double totalSeconds,
        double stationarySeconds,
        double diggingSeconds,
        /** Sand comparison before x after; null until the analysis runs (or without sandArea). */
        SandAnalysis sandAnalysis,
        /**
         * EXPERIMENTAL: how many times poop was seen on the sand during the
         * visit, before being covered (0 = not seen or watching disabled).
         * Not counted in the daily totals until validated with real visits.
         */
        int experimentalFecesSightings,
        /** Frame saved the first time poop was seen; null if it was not. */
        String experimentalFecesImage
) {

    public LitterBoxVisit withSandAnalysis(SandAnalysis analysis) {
        return new LitterBoxVisit(cameraId, trackId, start, end, totalSeconds, stationarySeconds, diggingSeconds,
                analysis, experimentalFecesSightings, experimentalFecesImage);
    }
}
