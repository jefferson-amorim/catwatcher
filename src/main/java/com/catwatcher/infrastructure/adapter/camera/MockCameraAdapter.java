package com.catwatcher.infrastructure.adapter.camera;

import com.catwatcher.domain.port.CameraStreamPort;
import org.bytedeco.opencv.opencv_core.Mat;

/**
 * Fake adapter for development/tests without real hardware: produces black
 * frames of the given size. Useful to check the pipeline (orchestrator,
 * detector, rules) before plugging in a physical camera.
 */
public class MockCameraAdapter implements CameraStreamPort {

    private final int width;
    private final int height;
    private boolean connected = false;

    public MockCameraAdapter(int width, int height) {
        this.width = width;
        this.height = height;
    }

    @Override
    public void connect() {
        connected = true;
    }

    @Override
    public Mat readFrame() {
        if (!connected) {
            return null;
        }
        return new Mat(height, width, org.bytedeco.opencv.global.opencv_core.CV_8UC3);
    }

    @Override
    public boolean isConnected() {
        return connected;
    }

    @Override
    public void disconnect() {
        connected = false;
    }
}
