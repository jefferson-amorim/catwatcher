package com.catwatcher.infrastructure.adapter.camera;

import com.catwatcher.domain.entity.CameraConnectionConfig;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class IntelbrasMiboUrlBuilderTest {

    @Test
    void buildsRtspUrlWithDefaultsWhenExtraOmitsChannelAndSubtype() {
        CameraConnectionConfig conn = new CameraConnectionConfig(
                "intelbras_mibo", "192.168.1.50", 554, "admin", "PASSWORD123", Map.of());

        String url = IntelbrasMiboUrlBuilder.build(conn);

        assertEquals("rtsp://admin:PASSWORD123@192.168.1.50:554/cam/realmonitor?channel=1&subtype=1&unicast=true&proto=Onvif", url);
    }

    @Test
    void buildsRtspUrlRespectingExplicitChannelAndSubtype() {
        CameraConnectionConfig conn = new CameraConnectionConfig(
                "intelbras_mibo", "10.0.0.5", 554, "admin", "ABC", Map.of("channel", 2, "subtype", 0));

        String url = IntelbrasMiboUrlBuilder.build(conn);

        assertEquals("rtsp://admin:ABC@10.0.0.5:554/cam/realmonitor?channel=2&subtype=0&unicast=true&proto=Onvif", url);
    }
}
