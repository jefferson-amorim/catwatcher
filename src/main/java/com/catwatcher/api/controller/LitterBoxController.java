package com.catwatcher.api.controller;

import com.catwatcher.application.service.CameraOrchestrator;
import com.catwatcher.application.service.LitterBoxAnalyzer;
import com.catwatcher.domain.entity.LitterBoxVisit;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Litter box history. What matters clinically is frequency and duration -
 * not "pee or poop", which a bounding box cannot tell. It means "something
 * changed, go look", never a diagnosis.
 */
@RestController
public class LitterBoxController {

    private final CameraOrchestrator orchestrator;

    public LitterBoxController(CameraOrchestrator orchestrator) {
        this.orchestrator = orchestrator;
    }

    public record LitterBoxReport(
            String cameraId,
            int totalVisits,
            Double ongoingVisitSeconds,
            List<DailySummary> byDay,
            List<LitterBoxVisit> visits
    ) {
    }

    public record DailySummary(
            String date,
            int visits,
            double averageDurationSeconds,
            double totalStationarySeconds
    ) {
    }

    @GetMapping("/litterbox/{cameraId}")
    public LitterBoxReport report(@PathVariable String cameraId) {
        LitterBoxAnalyzer analyzer = analyzer(cameraId);
        List<LitterBoxVisit> visits = analyzer.visits();
        return new LitterBoxReport(
                cameraId,
                visits.size(),
                analyzer.ongoingVisitSeconds(Instant.now()).orElse(null),
                summarizeByDay(visits),
                visits);
    }

    private List<DailySummary> summarizeByDay(List<LitterBoxVisit> visits) {
        Map<LocalDate, List<LitterBoxVisit>> byDay = new LinkedHashMap<>();
        for (LitterBoxVisit visit : visits) {
            LocalDate day = visit.start().atZone(ZoneId.systemDefault()).toLocalDate();
            byDay.computeIfAbsent(day, k -> new ArrayList<>()).add(visit);
        }
        List<DailySummary> summaries = new ArrayList<>();
        byDay.forEach((day, dayVisits) -> {
            double averageDuration = dayVisits.stream().mapToDouble(LitterBoxVisit::totalSeconds).average().orElse(0);
            double stationary = dayVisits.stream().mapToDouble(LitterBoxVisit::stationarySeconds).sum();
            summaries.add(new DailySummary(day.toString(), dayVisits.size(),
                    Math.round(averageDuration * 10.0) / 10.0, Math.round(stationary * 10.0) / 10.0));
        });
        return summaries;
    }

    private LitterBoxAnalyzer analyzer(String cameraId) {
        LitterBoxAnalyzer analyzer = orchestrator.pipelineOf(cameraId)
                .map(pipeline -> pipeline.litterBoxAnalyzer())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "Camera not found or not started: " + cameraId));
        if (analyzer == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "Camera " + cameraId + " is not set up to watch a litter box (no litterBox in cameras.yaml)");
        }
        return analyzer;
    }
}
