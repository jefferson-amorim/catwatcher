package com.catwatcher.application.service;

import com.catwatcher.domain.entity.Notification;
import com.catwatcher.domain.entity.PetEvent;
import com.catwatcher.domain.entity.PetEventType;
import com.catwatcher.domain.port.NotifierPort;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * Turns saved events into notifications and hands them to every enabled
 * {@link NotifierPort}.
 *
 * Delivery runs on a single background thread: a slow or unreachable channel
 * (Telegram retrying, Wi-Fi down) must never hold a camera thread, and one
 * thread keeps the notifications in the order the events happened. A failing
 * channel does not stop the others.
 */
@Component
public class NotificationService {

    private static final Logger log = LoggerFactory.getLogger(NotificationService.class);
    private static final long SHUTDOWN_TIMEOUT_SECONDS = 5;

    private final List<NotifierPort> notifiers;
    private final Set<PetEventType> events;
    private final Executor executor;

    @Autowired
    public NotificationService(List<NotifierPort> notifiers, NotificationProperties properties) {
        this(notifiers, properties,
                Executors.newSingleThreadExecutor(Thread.ofVirtual().name("notifications").factory()));
    }

    NotificationService(List<NotifierPort> notifiers, NotificationProperties properties, Executor executor) {
        this.notifiers = notifiers.stream().filter(NotifierPort::isEnabled).toList();
        this.events = properties.events();
        this.executor = executor;
        if (this.notifiers.isEmpty()) {
            log.info("Notifications: no channel configured");
        } else {
            log.info("Notifications: {} for {}",
                    this.notifiers.stream().map(NotifierPort::name).toList(), events);
        }
    }

    /** Queues the event for delivery if its type is one that notifies. Never blocks. */
    public void publish(PetEvent event, String cameraName) {
        if (notifiers.isEmpty() || !events.contains(event.type())) {
            return;
        }
        Notification notification = new Notification(event.type(), event.type().label(), event.cameraId(), cameraName,
                event.timestamp(), event.details(),
                event.snapshotPath() == null ? null : Path.of(event.snapshotPath()));
        submit(notification);
    }

    /**
     * Sends a text-only test notification to every enabled channel, right
     * away, and returns the names of the channels that failed.
     */
    public List<String> sendTest() {
        Notification test = new Notification(null, "Test notification", "test", "catwatcher",
                Instant.now(), "Test notification: if you can read this, notifications work.", null);
        return notifiers.stream().filter(n -> !deliver(n, test)).map(NotifierPort::name).toList();
    }

    public List<String> channels() {
        return notifiers.stream().map(NotifierPort::name).toList();
    }

    private void submit(Notification notification) {
        try {
            executor.execute(() -> notifiers.forEach(n -> deliver(n, notification)));
        } catch (RejectedExecutionException e) {
            log.warn("Notification of {} dropped: shutting down", notification.type());
        }
    }

    private boolean deliver(NotifierPort notifier, Notification notification) {
        try {
            notifier.send(notification);
            return true;
        } catch (RuntimeException e) {
            log.warn("Could not send the {} notification via {}: {}",
                    notification.type(), notifier.name(), e.getMessage());
            return false;
        }
    }

    /** Gives notifications already queued a few seconds to go out. */
    @PreDestroy
    public void stop() {
        if (executor instanceof ExecutorService service) {
            service.shutdown();
            try {
                if (!service.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    service.shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                service.shutdownNow();
            }
        }
    }
}
