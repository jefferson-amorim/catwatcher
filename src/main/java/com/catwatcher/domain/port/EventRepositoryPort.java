package com.catwatcher.domain.port;

import com.catwatcher.domain.entity.PetEvent;

import java.util.List;

/**
 * Event persistence port. The current implementation writes to a file (see
 * infrastructure/adapter FileEventRepository) - switching to JPA/SQLite later
 * does not touch any consumer of this interface.
 */
public interface EventRepositoryPort {
    void save(PetEvent event);

    List<PetEvent> findByCamera(String cameraId);

    /** The {@code limit} most recent events, newest first. */
    default List<PetEvent> recent(int limit) {
        List<PetEvent> all = findByCamera(null);
        return all.reversed().stream().limit(limit).toList();
    }
}
