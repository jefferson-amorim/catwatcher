package com.catwatcher.api.controller;

import com.catwatcher.domain.entity.Camera;

/**
 * Camera projection without credentials - never expose CameraConnectionConfig
 * (it has the username/password) through the API.
 */
public record CameraSummaryDto(String id, String name, String vendor) {

    public static CameraSummaryDto from(Camera camera) {
        return new CameraSummaryDto(camera.id(), camera.name(), camera.connection().vendor());
    }
}
