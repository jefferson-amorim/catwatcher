package com.catwatcher.api.controller;

import com.catwatcher.application.service.CameraOrchestrator;
import com.catwatcher.application.service.FrameIngestionService;
import com.catwatcher.domain.entity.BehaviorSnapshot;
import com.catwatcher.domain.entity.SceneObject;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

/**
 * Behavior observed per camera: surfaces discovered in the room, time/visits
 * per surface and activity over the day.
 *
 * No authentication yet - see the README.
 */
@RestController
public class BehaviorController {

    private final CameraOrchestrator orchestrator;

    public BehaviorController(CameraOrchestrator orchestrator) {
        this.orchestrator = orchestrator;
    }

    @GetMapping("/behavior/{cameraId}")
    public BehaviorSnapshot behavior(@PathVariable String cameraId) {
        FrameIngestionService pipeline = pipeline(cameraId);
        return pipeline.behaviorAnalyzer().snapshot(pipeline.sceneMap());
    }

    /** Semantic map of the room: what the camera understands as couch, table, bed... */
    @GetMapping("/behavior/{cameraId}/scene")
    public List<SceneObject> scene(@PathVariable String cameraId) {
        return pipeline(cameraId).sceneMap().stableObjects();
    }

    /** Includes what has not stabilized yet, with the sighting count - useful for calibration. */
    @GetMapping("/behavior/{cameraId}/scene/all")
    public List<SceneObject> sceneAll(@PathVariable String cameraId) {
        return pipeline(cameraId).sceneMap().allObjects();
    }

    private FrameIngestionService pipeline(String cameraId) {
        return orchestrator.pipelineOf(cameraId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "Camera not found or not started: " + cameraId));
    }
}
