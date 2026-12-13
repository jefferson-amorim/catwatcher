package com.catwatcher.infrastructure.adapter.camera;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RtspCameraAdapterTest {

    private String mask(String text) throws Exception {
        Method method = RtspCameraAdapter.class.getDeclaredMethod("maskCredentials", String.class);
        method.setAccessible(true);
        return (String) method.invoke(null, text);
    }

    @Test
    void masksPasswordInRtspUrl() throws Exception {
        String masked = mask("rtsp://admin:PASSWORD123@192.168.1.50:554/cam/realmonitor?channel=1");

        assertFalse(masked.contains("PASSWORD123"), "the password must never reach the log");
        assertEquals("rtsp://admin:***@192.168.1.50:554/cam/realmonitor?channel=1", masked);
    }

    @Test
    void masksPasswordEmbeddedInExceptionMessage() throws Exception {
        String masked = mask("avformat_open_input() error -858797304: "
                + "Could not open input \"rtsp://admin:PASSWORD123@192.168.1.50:554/cam\".");

        assertFalse(masked.contains("PASSWORD123"));
    }

    @Test
    void recognizesAuthFailuresByFfmpegErrorCode() {
        assertTrue(RtspCameraAdapter.isAuthFailure(new Exception(
                "avformat_open_input() error -825242872: Could not open input")), "401");
        assertTrue(RtspCameraAdapter.isAuthFailure(new Exception(
                "avformat_open_input() error -858797304: Could not open input")), "403");
        assertFalse(RtspCameraAdapter.isAuthFailure(new Exception(
                "avformat_open_input() error -60: Could not open input")), "a network timeout is not a password problem");
        assertFalse(RtspCameraAdapter.isAuthFailure(new Exception((String) null)));
    }

    @Test
    void leavesTextWithoutCredentialsUntouched() throws Exception {
        assertEquals("generic network failure", mask("generic network failure"));
        assertEquals(null, mask(null));
    }
}
