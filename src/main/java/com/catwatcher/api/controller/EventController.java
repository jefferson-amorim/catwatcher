package com.catwatcher.api.controller;

import com.catwatcher.application.service.CameraOrchestrator;
import com.catwatcher.domain.entity.Camera;
import com.catwatcher.domain.entity.PetEvent;
import com.catwatcher.domain.port.EventRepositoryPort;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** No authentication yet - see the README. */
@RestController
public class EventController {

    private static final DateTimeFormatter DISPLAY =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());
    /** Only serves images from inside data/ (no "../" escaping it). */
    private static final Path DATA_DIR = Path.of("data").toAbsolutePath().normalize();

    private final EventRepositoryPort eventRepository;
    private final CameraOrchestrator orchestrator;

    public EventController(EventRepositoryPort eventRepository, CameraOrchestrator orchestrator) {
        this.eventRepository = eventRepository;
        this.orchestrator = orchestrator;
    }

    /** Raw events (all, or one camera's), oldest first. */
    @GetMapping("/events")
    public List<PetEvent> events(@RequestParam(required = false) String cameraId) {
        return eventRepository.findByCamera(cameraId);
    }

    /** One event log line, ready for the /live page. */
    public record EventLogEntry(
            String dateTime,
            String timestamp,
            String cameraId,
            String cameraName,
            String type,
            String typeLabel,
            String details,
            String imageUrl
    ) {
    }

    /** Event log, newest first. */
    @GetMapping("/events/log")
    public List<EventLogEntry> log(@RequestParam(defaultValue = "100") int limit) {
        Map<String, String> names = orchestrator.cameras().stream()
                .collect(Collectors.toMap(Camera::id, Camera::name, (a, b) -> a));
        return eventRepository.recent(Math.max(1, Math.min(limit, 1000))).stream()
                .map(e -> new EventLogEntry(
                        DISPLAY.format(e.timestamp()),
                        e.timestamp().toString(),
                        e.cameraId(),
                        names.getOrDefault(e.cameraId(), e.cameraId()),
                        e.type().name(),
                        e.type().label(),
                        e.details(),
                        e.snapshotPath() == null ? null
                                : "/events/image?path=" + UriUtils.encodeQueryParam(e.snapshotPath(), StandardCharsets.UTF_8)))
                .toList();
    }

    /** An event's image (JPEG inside data/). */
    @GetMapping("/events/image")
    public ResponseEntity<byte[]> image(@RequestParam String path) throws IOException {
        Path file = Path.of(path).toAbsolutePath().normalize();
        if (!file.startsWith(DATA_DIR) || !file.getFileName().toString().toLowerCase().endsWith(".jpg")
                || !Files.isRegularFile(file)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Image not found");
        }
        return ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG).body(Files.readAllBytes(file));
    }
}
