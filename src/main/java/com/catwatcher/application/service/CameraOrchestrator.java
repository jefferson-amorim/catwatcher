package com.catwatcher.application.service;

import com.catwatcher.domain.entity.Camera;
import com.catwatcher.domain.port.CameraStreamPort;
import com.catwatcher.domain.port.EventRepositoryPort;
import com.catwatcher.domain.port.ObjectDetectorPort;
import com.catwatcher.infrastructure.config.CameraConfigLoader;
import com.catwatcher.infrastructure.factory.CameraAdapterFactory;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Starts one FrameIngestionService per camera declared in cameras.yaml, each
 * on its own thread. A failing camera (RTSP down, etc.) does not affect the
 * others, since each worker reconnects independently.
 */
@Component
public class CameraOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(CameraOrchestrator.class);

    /** Maximum wait for the camera threads to finish before forcing them. */
    private static final long SHUTDOWN_TIMEOUT_SECONDS = 10;

    private final CameraAdapterFactory cameraAdapterFactory;
    private final CameraConfigLoader cameraConfigLoader;
    private final ObjectDetectorPort objectDetector;
    private final EventRepositoryPort eventRepository;
    private final LiveFrameBroadcaster liveFrameBroadcaster;
    private final NotificationService notificationService;
    private final ResourceLoader resourceLoader;

    @Value("${catwatcher.cameras-config:classpath:cameras.yaml}")
    private String camerasConfigLocation;

    private ExecutorService executor;
    private final Map<String, FrameIngestionService> runningServices = new ConcurrentHashMap<>();
    private List<Camera> cameras = List.of();

    public CameraOrchestrator(CameraAdapterFactory cameraAdapterFactory, CameraConfigLoader cameraConfigLoader,
                               ObjectDetectorPort objectDetector,
                               EventRepositoryPort eventRepository, LiveFrameBroadcaster liveFrameBroadcaster,
                               NotificationService notificationService, ResourceLoader resourceLoader) {
        this.cameraAdapterFactory = cameraAdapterFactory;
        this.cameraConfigLoader = cameraConfigLoader;
        this.objectDetector = objectDetector;
        this.eventRepository = eventRepository;
        this.liveFrameBroadcaster = liveFrameBroadcaster;
        this.notificationService = notificationService;
        this.resourceLoader = resourceLoader;
    }

    public void start() {
        cameras = cameraConfigLoader.load(resourceLoader.getResource(camerasConfigLocation));
        executor = Executors.newFixedThreadPool(Math.max(1, cameras.size()));
        for (Camera camera : cameras) {
            CameraStreamPort stream = cameraAdapterFactory.create(camera.connection());
            FrameIngestionService service = new FrameIngestionService(camera, stream, objectDetector,
                    eventRepository, liveFrameBroadcaster, notificationService);
            runningServices.put(camera.id(), service);
            executor.submit(service);
            log.info("Camera {} ({}) started", camera.id(), camera.name());
        }
    }

    public List<Camera> cameras() {
        return cameras;
    }

    /** A camera's live pipeline, if it is running (used by the behavior API). */
    public Optional<FrameIngestionService> pipelineOf(String cameraId) {
        return Optional.ofNullable(runningServices.get(cameraId));
    }

    /**
     * Waits for the camera threads to finish the frame in progress before
     * releasing the executor.
     *
     * Interrupting right away (shutdownNow) killed the thread in the middle of
     * {@code predictor.predict()}, and the ONNX model was closed with inference
     * in flight - the JVM crashed with SIGSEGV inside libonnxruntime on every
     * shutdown. Spring destroys this bean before the detector (constructor
     * dependency), so blocking here guarantees the right order.
     */
    @PreDestroy
    public void stop() {
        runningServices.values().forEach(FrameIngestionService::stop);
        if (executor == null) {
            return;
        }
        executor.shutdown();
        try {
            if (!executor.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                log.warn("Camera threads did not finish within {}s, forcing", SHUTDOWN_TIMEOUT_SECONDS);
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            executor.shutdownNow();
        }
    }
}
