package com.catwatcher.application.service;

import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.opencv.opencv_core.Mat;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.bytedeco.opencv.global.opencv_imgcodecs.imencode;

/**
 * Keeps in memory the latest frame (already annotated with the detections) of
 * each camera, JPEG-encoded, so the live view at /live can serve it as MJPEG
 * without re-reading the RTSP stream per connected client.
 */
@Component
public class LiveFrameBroadcaster {

    private static final Logger log = LoggerFactory.getLogger(LiveFrameBroadcaster.class);

    /** Frame dimensions: what the camera sends (source) or what the pipeline publishes
     * after scaling down to the working width (published). */
    public record FrameSize(int width, int height) {
    }

    private final Map<String, byte[]> latestJpegByCamera = new ConcurrentHashMap<>();
    private final Map<String, Instant> lastUpdatedByCamera = new ConcurrentHashMap<>();
    private final Map<String, FrameSize> frameSizeByCamera = new ConcurrentHashMap<>();
    private final Map<String, FrameSize> sourceSizeByCamera = new ConcurrentHashMap<>();

    /** Resolution the camera sends, before scaling down to the working width. */
    public void recordSourceSize(String cameraId, int width, int height) {
        sourceSizeByCamera.put(cameraId, new FrameSize(width, height));
    }

    /** @return the camera resolution, or empty if no frame has arrived yet. */
    public java.util.Optional<FrameSize> sourceSize(String cameraId) {
        return java.util.Optional.ofNullable(sourceSizeByCamera.get(cameraId));
    }

    public void publish(String cameraId, Mat frame) {
        BytePointer encoded = new BytePointer();
        try {
            if (imencode(".jpg", frame, encoded)) {
                byte[] bytes = new byte[(int) encoded.limit()];
                encoded.get(bytes);
                latestJpegByCamera.put(cameraId, bytes);
                lastUpdatedByCamera.put(cameraId, Instant.now());
                frameSizeByCamera.put(cameraId, new FrameSize(frame.cols(), frame.rows()));
            }
        } catch (Exception e) {
            log.warn("Failed to JPEG-encode a frame for camera {}: {}", cameraId, e.getMessage());
        } finally {
            encoded.deallocate();
        }
    }

    public byte[] latestJpeg(String cameraId) {
        return latestJpegByCamera.get(cameraId);
    }

    /** @return the size of the latest published frame, or empty if no frame has arrived yet. */
    public java.util.Optional<FrameSize> frameSize(String cameraId) {
        return java.util.Optional.ofNullable(frameSizeByCamera.get(cameraId));
    }

    public Instant lastUpdated(String cameraId) {
        return lastUpdatedByCamera.get(cameraId);
    }

    public boolean isLive(String cameraId) {
        Instant last = lastUpdatedByCamera.get(cameraId);
        return last != null && last.isAfter(Instant.now().minusSeconds(5));
    }
}
