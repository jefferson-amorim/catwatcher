package com.catwatcher.domain.entity;

import java.util.List;

/** Snapshot of what BehaviorAnalyzer accumulated for a camera, served at /behavior. */
public record BehaviorSnapshot(
        String cameraId,
        List<SceneObject> scene,
        List<SurfaceUsage> surfaceUsage,
        List<HourlyActivity> activityByHour,
        List<CurrentOccupancy> current
) {

    /** How long (and how many visits) each subject spent on each surface. */
    public record SurfaceUsage(
            ObjectClass subject,
            ObjectClass surface,
            double totalSeconds,
            int visits
    ) {
    }

    /**
     * Activity aggregated by hour of day, to see routine - cats are
     * crepuscular, so peaks at dawn and dusk are expected.
     */
    public record HourlyActivity(
            ObjectClass subject,
            int hour,
            double activeSeconds,
            double restingSeconds
    ) {
    }

    /** What is happening now, per live track. */
    public record CurrentOccupancy(
            long trackId,
            ObjectClass subject,
            ObjectClass surface,
            double onSurfaceSeconds,
            boolean moving
    ) {
    }
}
