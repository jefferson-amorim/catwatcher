package com.catwatcher.domain.entity;

import java.util.List;

public record Camera(
        String id,
        String name,
        CameraConnectionConfig connection,

        /**
         * Forbidden surfaces per subject (e.g. cat on the table). Optional in the
         * YAML - absent becomes an empty list. No coordinates: the area is the
         * furniture detected by SceneMap (or a hand-marked fixedSurface).
         */
        List<SurfaceRule> forbiddenSurfaces,

        /**
         * Which furniture really exists in this camera's framing. Works as a
         * SceneMap filter: the generic detector invents furniture that is not
         * there (seen: two "toilet" in a living room), and listing what exists
         * removes those ghosts without going back to pixel coordinates.
         * Empty/absent = accepts any detected furniture.
         */
        List<ObjectClass> expectedSurfaces,

        /**
         * Present = this camera watches a litter box (tight framing, from
         * above). In this mode the sand outline is the area of interest and
         * SceneMap is not used. Absent = monitoring off.
         */
        LitterBoxConfig litterBox,

        /**
         * How many times per second to run detection. The video is still read
         * and streamed at full rate - only inference (the expensive part) runs
         * slower, reusing the latest boxes in between.
         *
         * Absent/zero = detect on every frame. Lowering it to 2-3 cuts CPU
         * almost proportionally and is what makes weak hardware viable; it
         * costs a little reaction latency, irrelevant for a pet's routine.
         */
        Double detectionFps,

        /**
         * Hand-marked surfaces (e.g. the tabletop), for when the detector does
         * not reliably recognize the furniture. They replace the detections of
         * the same class on this camera. Absent = detection only. See FixedSurface.
         */
        List<FixedSurface> fixedSurfaces,

        /**
         * Informational surfaces per subject (e.g. cat on the couch - allowed,
         * but good to know). Same format as forbiddenSurfaces; shown on the video
         * with a black banner instead of red.
         */
        List<SurfaceRule> infoSurfaces,

        /**
         * In night mode (infrared, colorless image), enhances the contrast
         * (CLAHE) of the image sent to the detector - the video and the sand
         * comparison do not change. Absent/false = off. See NightContrast.
         */
        Boolean nightContrastBoost
) {

    public boolean nightContrastBoostOrDefault() {
        return Boolean.TRUE.equals(nightContrastBoost);
    }

    public List<SurfaceRule> infoSurfaces() {
        return infoSurfaces == null ? List.of() : infoSurfaces;
    }

    public List<FixedSurface> fixedSurfaces() {
        return fixedSurfaces == null ? List.of() : fixedSurfaces;
    }

    public List<SurfaceRule> forbiddenSurfaces() {
        return forbiddenSurfaces == null ? List.of() : forbiddenSurfaces;
    }

    public List<ObjectClass> expectedSurfaces() {
        return expectedSurfaces == null ? List.of() : expectedSurfaces;
    }
}
