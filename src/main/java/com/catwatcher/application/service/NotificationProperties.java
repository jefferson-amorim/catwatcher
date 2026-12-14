package com.catwatcher.application.service;

import com.catwatcher.domain.entity.PetEventType;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.EnumSet;
import java.util.Set;

/**
 * {@code catwatcher.notifications.*}: which event types become a notification.
 * Absent = the ones that call for a look ({@link #DEFAULT_EVENTS}); the
 * frequent, informational ones (pet on the couch, every litter box visit) stay
 * only in the event log unless listed.
 */
@ConfigurationProperties("catwatcher.notifications")
public record NotificationProperties(Set<PetEventType> events) {

    public static final Set<PetEventType> DEFAULT_EVENTS = Set.copyOf(EnumSet.of(
            PetEventType.FORBIDDEN_SURFACE,
            PetEventType.LITTER_BOX_FREQUENCY,
            PetEventType.LITTER_BOX_ELIMINATION));

    public NotificationProperties {
        events = events == null ? DEFAULT_EVENTS : Set.copyOf(events);
    }
}
