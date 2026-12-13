package com.catwatcher.infrastructure.config;

import com.catwatcher.domain.entity.Camera;
import com.catwatcher.domain.entity.ObjectClass;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Checks that the camera config files deserialize: any syntax or structure
 * error in the YAML breaks "mvn test".
 */
class CameraConfigLoaderTest {

    private final CameraConfigLoader loader = new CameraConfigLoader();

    @Test
    void exampleConfigLoads() {
        List<Camera> cameras = loader.load(new FileSystemResource("config/cameras.example.yaml"));

        assertEquals(2, cameras.size());

        Camera room = cameras.get(0);
        assertEquals("cam-01", room.id());
        assertEquals("intelbras_mibo", room.connection().vendor());
        assertEquals(554, room.connection().port());
        assertEquals(ObjectClass.DINING_TABLE, room.forbiddenSurfaces().getFirst().surface());
        assertEquals(3, room.fixedSurfaces().size());
        assertEquals(2, room.infoSurfaces().size());

        Camera litter = cameras.get(1);
        assertEquals("cam-02", litter.id());
        assertNotNull(litter.litterBox(), "the litter box camera needs the litterBox block");
        assertEquals(4, litter.litterBox().sandArea().size());
    }

    @Test
    void builtInMockConfigLoads() {
        List<Camera> cameras = loader.load(new ClassPathResource("cameras.yaml"));

        assertEquals(1, cameras.size());
        assertEquals("mock", cameras.getFirst().connection().vendor());
    }

    /** The real config/cameras.yaml stays out of git: it is only checked where it exists. */
    @Test
    void localConfigLoadsIfPresent() {
        assumeTrue(Files.exists(Path.of("config/cameras.yaml")), "no local config/cameras.yaml");

        List<Camera> cameras = loader.load(new FileSystemResource("config/cameras.yaml"));

        assertFalse(cameras.isEmpty());
    }
}
