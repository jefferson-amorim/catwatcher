package com.catwatcher.domain.entity;

import java.util.EnumSet;
import java.util.Set;

public enum ObjectClass {
    // Subjects: things that move and are tracked over time. PERSON is not
    // watched for its own sake: a person in the image means "do not photograph
    // the sand now" or "someone is in front of the couch, cannot judge".
    PERSON,
    DOG,
    CAT,

    // Scenery: furniture and appliances, treated as "semantic areas". Instead
    // of drawing polygons in pixel coordinates (which break on every
    // resolution/angle change), the area of interest is the detected piece of
    // furniture itself - "the cat got on the table" instead of "the cat
    // entered polygon (200,200)-(440,400)".
    COUCH,
    /**
     * Top strip of the couch backrest. Not in COCO: it only comes from a
     * hand-marked surface (fixedSurfaces), never from detection.
     */
    COUCH_BACKREST,
    BED,
    CHAIR,
    DINING_TABLE,
    TV,
    REFRIGERATOR,
    SINK,
    OVEN,
    MICROWAVE,
    TOILET,
    BOWL,
    POTTED_PLANT,

    UNKNOWN;

    private static final Set<ObjectClass> SCENERY = EnumSet.of(
            COUCH, COUCH_BACKREST, BED, CHAIR, DINING_TABLE, TV, REFRIGERATOR, SINK, OVEN, MICROWAVE, TOILET, BOWL, POTTED_PLANT);

    private static final Set<ObjectClass> ANIMALS = EnumSet.of(DOG, CAT);

    /** Static object in the room, used as a surface/zone - not tracked as a subject. */
    public boolean isScenery() {
        return SCENERY.contains(this);
    }

    public boolean isAnimal() {
        return ANIMALS.contains(this);
    }

    /**
     * Whether a detection of this class can be the same subject as another.
     * Cat and dog count as the same animal: YOLO flips between the two on the
     * same animal from one frame to the next, and the home has a single pet.
     * Without this every label flip opened a new track and reset the time on
     * the table.
     */
    public boolean sameKindAs(ObjectClass other) {
        return this == other || (isAnimal() && other.isAnimal());
    }

    /** Short label drawn on the video (Hershey font: ASCII only). */
    public String displayLabel() {
        return isAnimal() ? "PET" : name();
    }

    /** Name for alert messages (ASCII only, same reason). */
    public String displayName() {
        return switch (this) {
            case PERSON -> "PERSON";
            case DOG -> "DOG";
            case CAT -> "CAT";
            case COUCH -> "COUCH";
            case COUCH_BACKREST -> "COUCH BACKREST";
            case BED -> "BED";
            case CHAIR -> "CHAIR";
            case DINING_TABLE -> "TABLE";
            case TV -> "TV";
            case REFRIGERATOR -> "FRIDGE";
            case SINK -> "SINK";
            case OVEN -> "STOVE";
            case MICROWAVE -> "MICROWAVE";
            case TOILET -> "TOILET";
            case BOWL -> "BOWL";
            case POTTED_PLANT -> "POTTED PLANT";
            default -> name();
        };
    }

    /**
     * Where the subject is, for the informational notice: couch seat and
     * backrest both count as "on the couch" (the backrest only as a detail).
     */
    public String locationPhrase() {
        return switch (this) {
            case COUCH -> "ON THE COUCH";
            case COUCH_BACKREST -> "ON THE COUCH (BACKREST)";
            default -> "ON " + withArticle();
        };
    }

    /** "THE TABLE", "THE COUCH": the name as used in "on ___" / "left ___". */
    public String withArticle() {
        return "THE " + displayName();
    }
}
