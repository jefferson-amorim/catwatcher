package com.catwatcher.api.controller;

import com.catwatcher.application.service.CameraOrchestrator;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** No authentication yet - see the README. */
@RestController
public class CameraController {

    private final CameraOrchestrator orchestrator;

    public CameraController(CameraOrchestrator orchestrator) {
        this.orchestrator = orchestrator;
    }

    @GetMapping("/cameras")
    public List<CameraSummaryDto> listCameras() {
        return orchestrator.cameras().stream().map(CameraSummaryDto::from).toList();
    }
}
