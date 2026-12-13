package com.catwatcher.infrastructure.adapter.detector;

import ai.djl.Model;
import ai.djl.inference.Predictor;
import ai.djl.ndarray.NDArray;
import ai.djl.ndarray.NDList;
import ai.djl.ndarray.NDManager;
import ai.djl.ndarray.types.Shape;
import ai.djl.translate.NoopTranslator;
import com.catwatcher.domain.entity.DetectedObject;
import com.catwatcher.domain.entity.ObjectClass;
import com.catwatcher.domain.port.ObjectDetectorPort;
import jakarta.annotation.PreDestroy;
import org.bytedeco.javacpp.FloatPointer;
import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.Rect;
import org.bytedeco.opencv.opencv_core.Scalar;
import org.bytedeco.opencv.opencv_core.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import static org.bytedeco.opencv.global.opencv_core.CV_32F;
import static org.bytedeco.opencv.global.opencv_dnn.blobFromImage;
import static org.bytedeco.opencv.global.opencv_imgproc.resize;

/**
 * Real detector based on YOLOv8s (Ultralytics, official ONNX weights trained
 * on COCO), running on DJL's ONNX Runtime engine. Pre/post-processing is
 * done by hand because DJL has no such model in its model zoo (out of the box
 * it only supports older architectures such as SSD/Faster-RCNN via
 * torchvision): we decode the raw [1,84,8400] tensor (4 coords + 80 COCO
 * classes per candidate box) and apply per-class NMS.
 *
 * Replaced an SSD-ResNet50 (torchvision) that produced NO "person" proposal
 * at all for partially occluded/reclining people under infrared light;
 * YOLOv8 generalizes much better there thanks to heavier occlusion
 * augmentation in training.
 */
@Component
public class DjlObjectDetector implements ObjectDetectorPort {

    private static final Logger log = LoggerFactory.getLogger(DjlObjectDetector.class);

    private static final int INPUT_SIZE = 640;
    private static final double CONFIDENCE_THRESHOLD = 0.28;
    private static final double NMS_IOU_THRESHOLD = 0.45;
    private static final Scalar LETTERBOX_PAD_COLOR = new Scalar(114, 114, 114, 0);

    /** Official order of the 80 COCO classes in YOLOv8's ONNX export (index = position in the output tensor). */
    private static final String[] COCO_CLASS_NAMES = {
            "person", "bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck", "boat",
            "traffic light", "fire hydrant", "stop sign", "parking meter", "bench", "bird", "cat", "dog",
            "horse", "sheep", "cow", "elephant", "bear", "zebra", "giraffe", "backpack", "umbrella",
            "handbag", "tie", "suitcase", "frisbee", "skis", "snowboard", "sports ball", "kite",
            "baseball bat", "baseball glove", "skateboard", "surfboard", "tennis racket", "bottle",
            "wine glass", "cup", "fork", "knife", "spoon", "bowl", "banana", "apple", "sandwich",
            "orange", "broccoli", "carrot", "hot dog", "pizza", "donut", "cake", "chair", "couch",
            "potted plant", "bed", "dining table", "toilet", "tv", "laptop", "mouse", "remote",
            "keyboard", "cell phone", "microwave", "oven", "toaster", "sink", "refrigerator", "book",
            "clock", "vase", "scissors", "teddy bear", "hair drier", "toothbrush"
    };

    private static final Map<String, ObjectClass> INTERESTING_CLASSES = Map.ofEntries(
            // Tracked subjects
            Map.entry("person", ObjectClass.PERSON),
            Map.entry("dog", ObjectClass.DOG),
            Map.entry("cat", ObjectClass.CAT),
            // Scenery: becomes semantic surfaces/zones in the SceneMap. Furniture is
            // large, static and well represented in COCO, so confidence here is
            // much higher than for subjects (tv/chair reach 0.8+ in a typical room).
            Map.entry("couch", ObjectClass.COUCH),
            Map.entry("bed", ObjectClass.BED),
            Map.entry("chair", ObjectClass.CHAIR),
            Map.entry("dining table", ObjectClass.DINING_TABLE),
            Map.entry("tv", ObjectClass.TV),
            Map.entry("refrigerator", ObjectClass.REFRIGERATOR),
            Map.entry("sink", ObjectClass.SINK),
            Map.entry("oven", ObjectClass.OVEN),
            Map.entry("microwave", ObjectClass.MICROWAVE),
            Map.entry("toilet", ObjectClass.TOILET),
            Map.entry("bowl", ObjectClass.BOWL),
            Map.entry("potted plant", ObjectClass.POTTED_PLANT));

    private final Model model;
    private final ThreadLocal<Predictor<NDList, NDList>> predictors;

    public DjlObjectDetector() throws IOException, ai.djl.MalformedModelException {
        log.info("Loading object detection model (YOLOv8s via ONNX Runtime)...");
        Path modelPath = extractModelToTempFile();
        this.model = Model.newInstance("yolov8s", "OnnxRuntime");
        model.load(modelPath);
        this.predictors = ThreadLocal.withInitial(() -> model.newPredictor(new NoopTranslator()));
        log.info("Object detection model loaded");
    }

    /** DJL/ONNX Runtime needs a real Path on disk; the .onnx comes from the classpath (packaged in the jar in production). */
    private Path extractModelToTempFile() throws IOException {
        ClassPathResource resource = new ClassPathResource("models/yolov8s.onnx");
        Path tempFile = Files.createTempFile("yolov8s", ".onnx");
        tempFile.toFile().deleteOnExit();
        try (var in = resource.getInputStream()) {
            Files.copy(in, tempFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        return tempFile;
    }

    @Override
    public List<DetectedObject> detect(Mat frame) {
        int origWidth = frame.cols();
        int origHeight = frame.rows();
        try {
            Letterbox letterbox = letterbox(frame);
            // blobFromImage does BGR->RGB, /255 normalization and NCHW reordering
            // in native code in one go. It replaced a Java loop of 640*640*3
            // iterations per frame, irrelevant on a desktop but costly on weak
            // hardware (Raspberry Pi and the like).
            Mat blob = blobFromImage(letterbox.canvas(), 1.0 / 255.0,
                    new Size(INPUT_SIZE, INPUT_SIZE), new Scalar(0.0, 0.0, 0.0, 0.0), true, false, CV_32F);
            letterbox.canvas().release();

            List<Candidate> candidates;
            try (NDManager manager = NDManager.newBaseManager()) {
                FloatPointer blobData = new FloatPointer(blob.data());
                blobData.capacity(3L * INPUT_SIZE * INPUT_SIZE);
                NDArray input = manager.create(blobData.asBuffer(), new Shape(1, 3, INPUT_SIZE, INPUT_SIZE));
                NDList output = predictors.get().predict(new NDList(input));
                float[] raw = output.singletonOrThrow().toFloatArray();
                candidates = decode(raw, letterbox, origWidth, origHeight);
            } finally {
                blob.release();
            }

            List<Candidate> afterNms = nonMaxSuppression(candidates);
            return afterNms.stream()
                    .map(c -> new DetectedObject(c.objectClass, c.score, c.x, c.y, c.width, c.height))
                    .toList();
        } catch (Exception e) {
            log.warn("Object detection failed on frame: {}", e.getMessage());
            return List.of();
        }
    }

    private record Letterbox(Mat canvas, double scale, double padX, double padY) {
    }

    /** Resizes keeping the aspect ratio and pads the rest with gray (114,114,114),
     * exactly like YOLOv8's training preprocessing, so the image is not distorted. */
    private Letterbox letterbox(Mat frame) {
        int origWidth = frame.cols();
        int origHeight = frame.rows();
        double scale = Math.min(INPUT_SIZE / (double) origWidth, INPUT_SIZE / (double) origHeight);
        int newWidth = (int) Math.round(origWidth * scale);
        int newHeight = (int) Math.round(origHeight * scale);
        double padX = (INPUT_SIZE - newWidth) / 2.0;
        double padY = (INPUT_SIZE - newHeight) / 2.0;

        Mat resized = new Mat();
        resize(frame, resized, new Size(newWidth, newHeight));
        Mat canvas = new Mat(INPUT_SIZE, INPUT_SIZE, frame.type(), LETTERBOX_PAD_COLOR);
        Mat roi = new Mat(canvas, new Rect((int) Math.round(padX), (int) Math.round(padY), newWidth, newHeight));
        resized.copyTo(roi);
        resized.release();
        roi.release();
        return new Letterbox(canvas, scale, padX, padY);
    }

    private record Candidate(ObjectClass objectClass, double score, double x, double y, double width, double height) {
    }

    /** Flattened raw [1,84,8400] tensor: rows 0-3 = cx,cy,w,h (640x640 letterboxed space),
     * rows 4-83 = score per COCO class, for each of the 8400 candidate boxes. */
    private List<Candidate> decode(float[] raw, Letterbox letterbox, int origWidth, int origHeight) {
        int numBoxes = 8400;
        List<Candidate> candidates = new ArrayList<>();
        for (int b = 0; b < numBoxes; b++) {
            double bestScore = -1;
            int bestClass = -1;
            for (int c = 0; c < COCO_CLASS_NAMES.length; c++) {
                double score = raw[(4 + c) * numBoxes + b];
                if (score > bestScore) {
                    bestScore = score;
                    bestClass = c;
                }
            }
            if (bestScore < CONFIDENCE_THRESHOLD) {
                continue;
            }
            ObjectClass objectClass = INTERESTING_CLASSES.get(COCO_CLASS_NAMES[bestClass]);
            if (objectClass == null) {
                continue;
            }
            double cx = raw[b];
            double cy = raw[numBoxes + b];
            double w = raw[2 * numBoxes + b];
            double h = raw[3 * numBoxes + b];

            double x1 = (cx - w / 2.0 - letterbox.padX()) / letterbox.scale();
            double y1 = (cy - h / 2.0 - letterbox.padY()) / letterbox.scale();
            double x2 = (cx + w / 2.0 - letterbox.padX()) / letterbox.scale();
            double y2 = (cy + h / 2.0 - letterbox.padY()) / letterbox.scale();

            x1 = clamp(x1, 0, origWidth);
            y1 = clamp(y1, 0, origHeight);
            x2 = clamp(x2, 0, origWidth);
            y2 = clamp(y2, 0, origHeight);
            if (x2 <= x1 || y2 <= y1) {
                continue;
            }

            candidates.add(new Candidate(objectClass, bestScore, x1, y1, x2 - x1, y2 - y1));
        }
        return candidates;
    }

    private double clamp(double v, double min, double max) {
        return Math.max(min, Math.min(max, v));
    }

    /** Per-class NMS: among heavily overlapping boxes (high IoU) of the same class, keep only the highest score. */
    private List<Candidate> nonMaxSuppression(List<Candidate> candidates) {
        List<Candidate> sorted = new ArrayList<>(candidates);
        sorted.sort(Comparator.comparingDouble(Candidate::score).reversed());
        List<Candidate> kept = new ArrayList<>();
        boolean[] suppressed = new boolean[sorted.size()];
        for (int i = 0; i < sorted.size(); i++) {
            if (suppressed[i]) {
                continue;
            }
            Candidate a = sorted.get(i);
            kept.add(a);
            for (int j = i + 1; j < sorted.size(); j++) {
                if (suppressed[j] || sorted.get(j).objectClass() != a.objectClass()) {
                    continue;
                }
                if (iou(a, sorted.get(j)) > NMS_IOU_THRESHOLD) {
                    suppressed[j] = true;
                }
            }
        }
        return kept;
    }

    private double iou(Candidate a, Candidate b) {
        double interX1 = Math.max(a.x(), b.x());
        double interY1 = Math.max(a.y(), b.y());
        double interX2 = Math.min(a.x() + a.width(), b.x() + b.width());
        double interY2 = Math.min(a.y() + a.height(), b.y() + b.height());
        double interArea = Math.max(0, interX2 - interX1) * Math.max(0, interY2 - interY1);
        double union = a.width() * a.height() + b.width() * b.height() - interArea;
        return union <= 0 ? 0 : interArea / union;
    }

    @PreDestroy
    public void close() {
        predictors.remove();
        model.close();
    }
}
