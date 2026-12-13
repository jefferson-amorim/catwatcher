package com.catwatcher.domain.entity;

/**
 * Surface rule, configured per camera in cameras.yaml: "cat on the dining
 * table for more than N seconds raises an event".
 *
 * Removes the need to draw a polygon over the table - the area is the detected
 * piece of furniture itself, so the rule keeps working if the table moves or
 * the camera resolution changes.
 */
public record SurfaceRule(
        ObjectClass subject,
        ObjectClass surface,
        long afterSeconds
) {
}
