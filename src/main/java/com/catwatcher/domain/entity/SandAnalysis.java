package com.catwatcher.domain.entity;

/**
 * Result of comparing the sand before x after a litter box visit.
 *
 * It is a visual estimate, never a statement: cats usually cover what they
 * did, the light changes, and a pee clump and a covered poop can look the
 * same from above. The metrics and saved images exist to check the result
 * and to recalibrate the thresholds with real visits.
 */
public record SandAnalysis(
        Verdict verdict,
        /** Sand pixels that got darker (global light change already discounted). */
        int darkenedPixels,
        /** Fraction of the sand with any relevant change (lighter or darker): disturbed sand. */
        double disturbedFraction,
        /** Dark spots that look like poop (small, elongated, very dark). */
        int fecesLikeBlobs,
        /** Dark spots that look like pee (bigger clump, rounded, moderately darker). */
        int urineLikeBlobs,
        /** Global brightness change discounted (after - before, median). */
        double illuminationShift,
        /** Short explanation, for log/API. */
        String note,
        String beforeImage,
        String afterImage,
        String diffImage
) {

    public enum Verdict {
        URINE_LIKELY,
        FECES_LIKELY,
        URINE_AND_FECES_LIKELY,
        /** Disturbed sand with no visible spot: dug/covered - may have eliminated and covered it. */
        COVERED_NOT_VISIBLE,
        NO_CHANGE,
        /** The light changed too much between before and after (e.g. switch to infrared). */
        INCONCLUSIVE
    }

    /** Short text for the video (Hershey font: ASCII only). */
    public String display() {
        return switch (verdict) {
            case URINE_LIKELY -> "LIKELY PEE";
            case FECES_LIKELY -> "LIKELY POOP";
            case URINE_AND_FECES_LIKELY -> "LIKELY PEE AND POOP";
            case COVERED_NOT_VISIBLE -> "DUG/COVERED (NOT VISIBLE)";
            case NO_CHANGE -> "NO SIGN IN THE SAND";
            case INCONCLUSIVE -> "INCONCLUSIVE (LIGHT CHANGED)";
        };
    }

    public SandAnalysis withVerdict(Verdict newVerdict, String extraNote) {
        return new SandAnalysis(newVerdict, darkenedPixels, disturbedFraction, fecesLikeBlobs, urineLikeBlobs,
                illuminationShift, note + "; " + extraNote, beforeImage, afterImage, diffImage);
    }

    public SandAnalysis withImages(String before, String after, String diff) {
        return new SandAnalysis(verdict, darkenedPixels, disturbedFraction, fecesLikeBlobs, urineLikeBlobs,
                illuminationShift, note, before, after, diff);
    }
}
