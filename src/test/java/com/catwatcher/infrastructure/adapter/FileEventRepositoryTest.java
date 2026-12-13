package com.catwatcher.infrastructure.adapter;

import com.catwatcher.domain.entity.PetEvent;
import com.catwatcher.domain.entity.PetEventType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class FileEventRepositoryTest {

    @TempDir
    Path dir;

    @Test
    void eventsSurviveRestartAndComeNewestFirst() {
        FileEventRepository repository = new FileEventRepository(dir.toString());
        Instant t0 = Instant.parse("2026-12-12T03:50:07Z");
        repository.save(new PetEvent(PetEventType.PET_ON_SURFACE, "cam-02", "couch-fixed",
                List.of(3L), t0, "data/events/images/a.jpg", "CAT ON COUCH"));
        repository.save(new PetEvent(PetEventType.LITTER_BOX_VISIT, "cam-03", null,
                List.of(), t0.plusSeconds(65), null, "CAT IN THE LITTER BOX"));

        FileEventRepository reloaded = new FileEventRepository(dir.toString());
        List<PetEvent> recent = reloaded.recent(10);

        assertEquals(2, recent.size());
        assertEquals(PetEventType.LITTER_BOX_VISIT, recent.get(0).type());
        assertEquals(t0, recent.get(1).timestamp());
        assertEquals("data/events/images/a.jpg", recent.get(1).snapshotPath());
        assertEquals(List.of(3L), recent.get(1).trackIds());
    }
}
