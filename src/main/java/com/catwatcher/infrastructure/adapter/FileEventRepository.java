package com.catwatcher.infrastructure.adapter;

import com.catwatcher.domain.entity.PetEvent;
import com.catwatcher.domain.port.EventRepositoryPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * File-based event log: one JSON line per event in
 * {@code data/events/events.jsonl} (append), reloaded on startup - the
 * history survives restarts. Each event's image goes to
 * {@code data/events/images/} (see FrameIngestionService).
 *
 * TODO(production): a real database (SQLite/Postgres) with rotation; here the
 * file only grows and memory keeps the latest {@link #MAX_IN_MEMORY}.
 */
@Component
public class FileEventRepository implements EventRepositoryPort {

    private static final Logger log = LoggerFactory.getLogger(FileEventRepository.class);
    private static final int MAX_IN_MEMORY = 10_000;

    private final JsonMapper json = JsonMapper.builder().build();
    private final Path file;
    private final List<PetEvent> events = new ArrayList<>();

    public FileEventRepository(@Value("${catwatcher.events-dir:data/events}") String eventsDir) {
        this.file = Path.of(eventsDir, "events.jsonl");
        load();
    }

    private void load() {
        if (!Files.exists(file)) {
            return;
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank()) {
                    continue;
                }
                try {
                    events.add(json.readValue(line, PetEvent.class));
                } catch (RuntimeException e) {
                    log.warn("Skipping invalid line in the event log: {}", e.getMessage());
                }
            }
            trim();
            log.info("Event log: {} event(s) loaded from {}", events.size(), file);
        } catch (IOException e) {
            log.warn("Could not read the event log {}: {}", file, e.getMessage());
        }
    }

    @Override
    public synchronized void save(PetEvent event) {
        events.add(event);
        trim();
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, json.writeValueAsString(event) + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException e) {
            log.warn("Could not write the event to {}: {}", file, e.getMessage());
        }
    }

    @Override
    public synchronized List<PetEvent> findByCamera(String cameraId) {
        return events.stream()
                .filter(e -> cameraId == null || e.cameraId().equals(cameraId))
                .toList();
    }

    @Override
    public synchronized List<PetEvent> recent(int limit) {
        List<PetEvent> recent = new ArrayList<>();
        for (int i = events.size() - 1; i >= 0 && recent.size() < limit; i--) {
            recent.add(events.get(i));
        }
        return recent;
    }

    private void trim() {
        while (events.size() > MAX_IN_MEMORY) {
            events.removeFirst();
        }
    }
}
