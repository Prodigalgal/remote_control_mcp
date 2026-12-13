package com.prodigalgal.remotecontrolmcp.center;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.prodigalgal.remotecontrolmcp.protocol.AgentTelemetry;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class AgentTelemetryHistoryServiceTest {
    @Test
    void downsamplesToFiveMinuteBucketsAndDeduplicatesWithinBucket() {
        var service = new AgentTelemetryHistoryService((org.springframework.jdbc.core.JdbcTemplate) null);
        var base = Instant.now().minusSeconds(900);
        // Align to a 5-minute boundary for deterministic bucketing
        var bucket0 = Instant.ofEpochSecond((base.getEpochSecond() / 300) * 300);
        var bucket1 = bucket0.plusSeconds(300);

        service.record("machine_1", sample(bucket0.plusSeconds(10), 32_000_000L, 95, 10L, 20L));
        // Second sample within the same 5-minute bucket must be skipped
        service.record("machine_1", sample(bucket0.plusSeconds(120), 64_000_000L, 120, 12L, 30L));
        // Next 5-minute bucket is recorded
        service.record("machine_1", sample(bucket1.plusSeconds(15), 34_000_000L, 105, 15L, 25L));

        var response = service.history("machine_1", 24);
        assertEquals("machine_1", response.machineId());
        assertEquals(24, response.hours());
        assertEquals(300, response.bucketSeconds());
        assertEquals(2, response.points().size());
        assertEquals(bucket0, response.points().get(0).bucketAt());
        assertEquals(32_000_000L, response.points().get(0).agentRssBytes());
        assertEquals(bucket1, response.points().get(1).bucketAt());
        assertEquals(34_000_000L, response.points().get(1).agentRssBytes());
    }

    @Test
    void clampsRequestedHoursAndFiltersOutsideWindow() {
        var service = new AgentTelemetryHistoryService((org.springframework.jdbc.core.JdbcTemplate) null);
        var now = Instant.now();
        var oldBucket = Instant.ofEpochSecond(((now.minusSeconds(3 * 3600).getEpochSecond()) / 300) * 300);
        var recentBucket = Instant.ofEpochSecond(((now.minusSeconds(600).getEpochSecond()) / 300) * 300);

        service.record("machine_2", sample(oldBucket, 20_000_000L, 80, 1L, 5L));
        service.record("machine_2", sample(recentBucket, 24_000_000L, 90, 2L, 8L));

        var oneHour = service.history("machine_2", 1);
        assertEquals(1, oneHour.hours());
        assertEquals(1, oneHour.points().size());
        assertEquals(24_000_000L, oneHour.points().get(0).agentRssBytes());

        var clampedHigh = service.history("machine_2", 999);
        assertEquals(48, clampedHigh.hours());
        assertTrue(clampedHigh.points().size() >= 2);
    }

    private static AgentTelemetry sample(Instant sampledAt, long rss, int rtt, long gcCount, long gcMs) {
        return new AgentTelemetry(
                12.5, 4_000_000_000L, 16_000_000_000L, 80_000_000_000L, 100_000_000_000L, sampledAt,
                rss, 6_000_000L, 64_000_000L, 0.2, 600L, 8,
                0.45, 4, 86400L, 0, 0, "websocket", rtt, gcCount, gcMs);
    }
}
