package com.catwatcher.application.service;

import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.Scalar;
import org.bytedeco.opencv.opencv_core.Size;
import org.bytedeco.opencv.opencv_imgproc.CLAHE;

import static org.bytedeco.opencv.global.opencv_core.mean;
import static org.bytedeco.opencv.global.opencv_imgproc.COLOR_BGR2GRAY;
import static org.bytedeco.opencv.global.opencv_imgproc.COLOR_BGR2HSV;
import static org.bytedeco.opencv.global.opencv_imgproc.COLOR_GRAY2BGR;
import static org.bytedeco.opencv.global.opencv_imgproc.INTER_AREA;
import static org.bytedeco.opencv.global.opencv_imgproc.createCLAHE;
import static org.bytedeco.opencv.global.opencv_imgproc.cvtColor;
import static org.bytedeco.opencv.global.opencv_imgproc.resize;

/**
 * Contrast enhancement for DETECTION in night mode (infrared).
 *
 * In IR the image is gray with little contrast: an orange cat becomes light
 * gray on light gray sand/couch. CLAHE (local histogram equalization with a
 * clip limit) stretches contrast region by region without blowing up noise,
 * which usually helps the detector.
 *
 * Detector only: the sand comparison does NOT use it - CLAHE adapts to the
 * content of each image, so the cat walking in would change the sand around
 * it and create false differences. Inverting the image would not help either:
 * the comparison only flips sign and the detector, trained on normal photos,
 * gets worse.
 *
 * One instance per camera (OpenCV's CLAHE keeps state).
 */
public class NightContrast {

    /** Mean saturation below this = colorless image = camera in infrared. */
    private static final double INFRARED_MAX_MEAN_SATURATION = 12;
    private static final double CLIP_LIMIT = 2.0;
    private static final int TILES = 8;

    private final CLAHE clahe = createCLAHE(CLIP_LIMIT, new Size(TILES, TILES));

    /** Camera in night mode: an almost colorless image (measured: mean S 0-3 in IR). */
    public static boolean isInfrared(Mat frame) {
        if (frame.channels() < 3) {
            return true;
        }
        Mat small = new Mat();
        Mat hsv = new Mat();
        try {
            resize(frame, small, new Size(96, 54), 0, 0, INTER_AREA);
            cvtColor(small, hsv, COLOR_BGR2HSV);
            Scalar means = mean(hsv);
            return means.get(1) < INFRARED_MAX_MEAN_SATURATION;
        } finally {
            small.release();
            hsv.release();
        }
    }

    /** Enhanced copy (BGR, same size); the caller releases it. */
    public Mat enhance(Mat frame) {
        Mat gray = new Mat();
        Mat equalized = new Mat();
        Mat out = new Mat();
        try {
            cvtColor(frame, gray, COLOR_BGR2GRAY);
            clahe.apply(gray, equalized);
            cvtColor(equalized, out, COLOR_GRAY2BGR);
            return out;
        } finally {
            gray.release();
            equalized.release();
        }
    }
}
