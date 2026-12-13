package com.catwatcher.infrastructure.factory;

import com.catwatcher.domain.entity.CameraConnectionConfig;
import com.catwatcher.domain.port.CameraStreamPort;
import com.catwatcher.infrastructure.adapter.camera.IntelbrasMiboUrlBuilder;
import com.catwatcher.infrastructure.adapter.camera.MockCameraAdapter;
import com.catwatcher.infrastructure.adapter.camera.RtspCameraAdapter;
import org.springframework.stereotype.Component;

/**
 * The only place that maps "vendor" -> CameraStreamPort implementation.
 * Adding a vendor = adding a case here (and, if it does not speak RTSP, a new
 * adapter in infrastructure/adapter/camera) - nothing else in the pipeline
 * changes.
 */
@Component
public class CameraAdapterFactory {

    public CameraStreamPort create(CameraConnectionConfig conn) {
        return switch (conn.vendor()) {
            case "intelbras_mibo" -> new RtspCameraAdapter(IntelbrasMiboUrlBuilder.build(conn));
            case "generic_rtsp" -> new RtspCameraAdapter((String) conn.extra("rtsp_url", null));
            case "mock" -> new MockCameraAdapter(
                    ((Number) conn.extra("width", 640)).intValue(),
                    ((Number) conn.extra("height", 480)).intValue());
            default -> throw new IllegalArgumentException("Unsupported camera vendor: " + conn.vendor());
        };
    }
}
