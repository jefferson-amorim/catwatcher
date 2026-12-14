package com.catwatcher.api.controller;

import com.catwatcher.application.service.NotificationService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** Checks the notification setup without waiting for the cat. */
@RestController
public class NotificationController {

    private final NotificationService notifications;

    public NotificationController(NotificationService notifications) {
        this.notifications = notifications;
    }

    /** Sends a test message to every configured channel. */
    @PostMapping("/notifications/test")
    public ResponseEntity<Map<String, List<String>>> test() {
        List<String> channels = notifications.channels();
        if (channels.isEmpty()) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("channels", channels, "failed", List.of()));
        }
        List<String> failed = notifications.sendTest();
        return ResponseEntity.status(failed.isEmpty() ? HttpStatus.OK : HttpStatus.BAD_GATEWAY)
                .body(Map.of("channels", channels, "failed", failed));
    }
}
