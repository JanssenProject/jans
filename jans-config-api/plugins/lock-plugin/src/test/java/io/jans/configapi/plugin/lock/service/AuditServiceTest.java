package io.jans.configapi.plugin.lock.service;

import static org.testng.Assert.assertEquals;

import org.testng.annotations.Test;

public class AuditServiceTest {

    @Test
    public void telemetryRangeIncludesBothCreationDateBounds() {
        String start = "2026-12-27T19:00:00.000";
        String end = "2026-12-28T12:09:59.999";

        assertEquals(AuditService.telemetryRangeFilter(start, end).toString(),
                "(&(creationDate>=" + start + ")(creationDate<=" + end + "))");
    }
}
