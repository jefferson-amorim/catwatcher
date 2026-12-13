package com.catwatcher.domain.port;

import com.catwatcher.domain.entity.DetectedObject;
import org.bytedeco.opencv.opencv_core.Mat;

import java.util.List;

/**
 * Object detection port. The implementation is DjlObjectDetector (YOLOv8s on
 * ONNX Runtime via DJL, see infrastructure/adapter/detector). To use another
 * model, implement this interface.
 */
public interface ObjectDetectorPort {
    List<DetectedObject> detect(Mat frame);
}
