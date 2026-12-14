package com.catwatcher.domain.entity;

import java.nio.file.Path;
import java.time.Instant;

/**
 * What a notification channel delivers about a {@link PetEvent}: already
 * resolved for a human (camera name instead of id), with the image of the
 * moment when there is one. {@code image} is null for a text-only notice;
 * {@code type} is null for a test notification.
 */
public record Notification(
        PetEventType type,
        String title,
        String cameraId,
        String cameraName,
        Instant timestamp,
        String details,
        Path image
) {
}
