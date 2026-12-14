package com.catwatcher.domain.port;

import com.catwatcher.domain.entity.Notification;

/**
 * A channel that delivers notifications to a person (Telegram, e-mail,
 * push...). Each implementation is a Spring bean: NotificationService finds
 * all of them and sends to every enabled one, so adding a channel does not
 * touch the application layer.
 */
public interface NotifierPort {

    /** Channel name, for the logs (e.g. "telegram"). */
    String name();

    /** False when the channel is not configured (missing token, etc.): it is skipped. */
    boolean isEnabled();

    /**
     * Delivers the notification, blocking until done. Called off the camera
     * threads. Throws a RuntimeException when delivery fails for good; the
     * message must never contain credentials.
     */
    void send(Notification notification);
}
