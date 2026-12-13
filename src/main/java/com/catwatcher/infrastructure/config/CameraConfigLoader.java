package com.catwatcher.infrastructure.config;

import com.catwatcher.domain.entity.Camera;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

/** Reads the camera list (config/cameras.yaml) and deserializes it into Camera. */
@Component
public class CameraConfigLoader {

    private final ObjectMapper yamlMapper = YAMLMapper.builder().build();

    public List<Camera> load(Resource resource) {
        try (InputStream in = resource.getInputStream()) {
            return yamlMapper.readValue(in,
                    yamlMapper.getTypeFactory().constructCollectionType(List.class, Camera.class));
        } catch (IOException | JacksonException e) {
            // JacksonException is unchecked in Jackson 3, but it is caught here too so
            // that malformed YAML still becomes the same explicit failure.
            throw new IllegalStateException("Failed to load camera config: " + resource, e);
        }
    }
}
