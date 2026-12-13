package com.catwatcher.domain.entity;

public enum PetEventType {
    /** Subject stayed on a surface that is forbidden to it (see SurfaceRule). */
    FORBIDDEN_SURFACE,
    /**
     * Too many litter box visits within a short window. It is the classic
     * pattern of urinary obstruction (FLUTD) in male cats, a veterinary
     * emergency - the event means "something changed, go look", never a
     * diagnosis.
     */
    LITTER_BOX_FREQUENCY,

    /** Result of comparing the sand after a visit (likely pee/poop). An estimate, not certainty. */
    LITTER_BOX_ELIMINATION,

    /** Pet on an informational surface (e.g. cat on the couch) - start of the episode, or leaving unseen. */
    PET_ON_SURFACE,

    /** Cat in the litter box (confirmed visit: lasted more than minVisitSeconds). */
    LITTER_BOX_VISIT;

    /** Short label for the event log on the page. */
    public String label() {
        return switch (this) {
            case FORBIDDEN_SURFACE -> "Alert: forbidden surface";
            case PET_ON_SURFACE -> "Notice: pet on surface";
            case LITTER_BOX_FREQUENCY -> "Litter box: frequency";
            case LITTER_BOX_ELIMINATION -> "Litter box: result";
            case LITTER_BOX_VISIT -> "Litter box: visit";
        };
    }
}
