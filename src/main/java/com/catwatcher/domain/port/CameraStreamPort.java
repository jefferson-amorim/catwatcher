package com.catwatcher.domain.port;

import org.bytedeco.opencv.opencv_core.Mat;

/**
 * Port the core uses to read frames from any camera, regardless of vendor or
 * protocol. Each vendor implements it in infrastructure/adapter/camera.
 */
public interface CameraStreamPort {

    void connect();

    /** @return the frame read, or {@code null} if no frame is available right now. */
    Mat readFrame();

    boolean isConnected();

    void disconnect();
}
