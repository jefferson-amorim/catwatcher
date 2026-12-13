package com.catwatcher.infrastructure.adapter.camera;

import com.catwatcher.domain.entity.CameraConnectionConfig;

/**
 * Builds the RTSP URL in the Dahua OEM format used by the Intelbras Mibo line
 * (confirmed for the iM4 model through the official docs/forum). One-time
 * field setup, through the Mibo app, before using this:
 *  - fixed IP (disable DHCP on the camera)
 *  - the camera password must be the original factory key (the device
 *    label) - if it was changed in the app, ONVIF/RTSP stop accepting it until
 *    the camera is factory reset
 *
 * This is the ONLY class in the project that knows anything specific about
 * the Mibo. The rest of the pipeline only knows CameraStreamPort.
 */
public final class IntelbrasMiboUrlBuilder {

    private IntelbrasMiboUrlBuilder() {
    }

    public static String build(CameraConnectionConfig conn) {
        int channel = ((Number) conn.extra("channel", 1)).intValue();
        int subtype = ((Number) conn.extra("subtype", 1)).intValue(); // 1 = substream (4:3, distorted - prefer 0)
        return "rtsp://%s:%s@%s:%d/cam/realmonitor?channel=%d&subtype=%d&unicast=true&proto=Onvif"
                .formatted(conn.username(), conn.password(), conn.ip(), conn.port(), channel, subtype);
    }
}
