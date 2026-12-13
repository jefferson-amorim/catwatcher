package com.catwatcher.domain.entity;

import java.time.Instant;
import java.util.List;

/**
 * Something worth recording about the pet (alert, notice, litter box visit or
 * result). {@code surfaceId} is the surface involved (e.g. "dining_table-fixed"),
 * null for litter box events.
 */
public record PetEvent(
        PetEventType type,
        String cameraId,
        String surfaceId,
        List<Long> trackIds,
        Instant timestamp,
        String snapshotPath,
        String details
) {
}
