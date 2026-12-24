package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.services.cloudwatch.logs.model.LogEvent;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class CloudWatchLogsEmbeddedMetricsTest {

    private static final Instant NOW = Instant.parse("2026-12-24T07:00:10Z");

    private final CloudWatchMetricsService metrics = mock(CloudWatchMetricsService.class);

    /** A container's log can belong to another account than the default one. */
    @Test
    void metricsGoToTheAccountAndRegionOfTheLogGroup() {
        embeddedMetrics(true, 1000, NOW).onLogEventsIngested(ingested("111122223333", 1));

        verify(metrics).putMetricDataForAccount(eq("111122223333"), eq("MyApp"), anyList(), eq("eu-west-1"));
    }

    @Test
    void aNamespaceIsHeldToTheCeilingOnceAMinute() {
        CloudWatchLogsEmbeddedMetrics embeddedMetrics = embeddedMetrics(true, 1000, NOW);

        embeddedMetrics.onLogEventsIngested(ingested(null, 3));
        embeddedMetrics.onLogEventsIngested(ingested(null, 1));

        verify(metrics, times(4)).putMetricDataForAccount(any(), eq("MyApp"), anyList(), anyString());
        verify(metrics).deleteOldestMetricData("MyApp", 1000);
    }

    @Test
    void withoutACeilingNothingIsDropped() {
        embeddedMetrics(true, 0, NOW).onLogEventsIngested(ingested(null, 1));

        verify(metrics, never()).deleteOldestMetricData(anyString(), anyInt());
    }

    @Test
    void aFailureLosesTheMetricsOfOneEventAlone() {
        doThrow(new IllegalStateException("full")).doNothing()
                .when(metrics).putMetricDataForAccount(any(), anyString(), anyList(), anyString());

        assertDoesNotThrow(() -> embeddedMetrics(true, 1000, NOW).onLogEventsIngested(ingested(null, 2)));

        verify(metrics, times(2)).putMetricDataForAccount(any(), anyString(), anyList(), anyString());
    }

    @Test
    void withoutTheMetricsServiceNothingIsRead() {
        embeddedMetrics(false, 1000, NOW).onLogEventsIngested(ingested(null, 1));

        verifyNoInteractions(metrics);
    }

    private CloudWatchLogsEmbeddedMetrics embeddedMetrics(boolean enabled, int ceiling, Instant now) {
        return new CloudWatchLogsEmbeddedMetrics(metrics, enabled, ceiling, Clock.fixed(now, ZoneOffset.UTC));
    }

    private static LogEventsIngested ingested(String account, int events) {
        LogEvent event = new LogEvent();
        event.setMessage("""
                {"_aws": {"Timestamp": %d, "CloudWatchMetrics": [{"Namespace": "MyApp", "Dimensions": [[]],
                  "Metrics": [{"Name": "Latency"}]}]}, "Latency": 1}
                """.formatted(NOW.toEpochMilli()));
        return new LogEventsIngested(account, "eu-west-1", "/app/api", "stream", Collections.nCopies(events, event));
    }
}
