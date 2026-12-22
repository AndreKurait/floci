package com.floci.test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.cloudwatch.model.Datapoint;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("CloudWatch Logs metric filter waiter")
class CloudWatchLogsMetricFilterWaiterTest {

    @Test
    void waitsForTheSecondBatchAfterTheFirstNonemptyAggregate() throws Exception {
        JsonNode expected = new ObjectMapper().readTree("{\"Sum\":10,\"SampleCount\":2}");
        AtomicInteger reads = new AtomicInteger();
        List<Datapoint> points = CloudWatchLogsMetricFilterTest.awaitSeries(
                () -> reads.incrementAndGet() == 1 ? series(3, 1) : series(10, 2), expected, Duration.ofSeconds(1));
        assertThat(reads.get()).isEqualTo(2);
        assertThat(points.get(0).sum()).isEqualTo(10);
        assertThat(points.get(0).sampleCount()).isEqualTo(2);
    }

    @Test
    void waitsForStatisticsEvenWhenTheSampleCountIsAlreadyVisible() throws Exception {
        JsonNode expected = new ObjectMapper().readTree("{\"Sum\":10,\"SampleCount\":2}");
        AtomicInteger reads = new AtomicInteger();
        List<Datapoint> points = CloudWatchLogsMetricFilterTest.awaitSeries(
                () -> reads.incrementAndGet() == 1 ? series(3, 2) : series(10, 2), expected, Duration.ofSeconds(1));
        assertThat(reads.get()).isEqualTo(2);
        assertThat(points.get(0).sum()).isEqualTo(10);
    }

    @Test
    void rejectsTheIncompleteAggregateAtTheDeadline() throws Exception {
        JsonNode expected = new ObjectMapper().readTree("{\"Sum\":10,\"SampleCount\":2}");
        AtomicInteger reads = new AtomicInteger();
        List<Datapoint> points = series(3, 1);
        assertThatThrownBy(() -> CloudWatchLogsMetricFilterTest.awaitSeries(() -> {
            reads.incrementAndGet();
            return points;
        }, expected, Duration.ZERO))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("timed out waiting for all recorded statistics")
                .hasMessageContaining("last read:");
        assertThat(reads.get()).isEqualTo(1);
    }

    @Test
    void absentSeriesIsReadOnceAfterTheCallersPositiveControl() throws Exception {
        AtomicInteger reads = new AtomicInteger();
        List<Datapoint> points = CloudWatchLogsMetricFilterTest.awaitSeries(() -> {
            reads.incrementAndGet();
            return List.of();
        }, null, Duration.ofSeconds(1));
        assertThat(points).isEmpty();
        assertThat(reads.get()).isEqualTo(1);
    }

    @Test
    void waitsThroughAnInitiallyAbsentSeriesUntilItIsPublished() throws Exception {
        JsonNode expected = new ObjectMapper().readTree("{\"Sum\":13,\"SampleCount\":3}");
        AtomicInteger reads = new AtomicInteger();
        List<Datapoint> points = CloudWatchLogsMetricFilterTest.awaitSeries(
                () -> reads.incrementAndGet() == 1 ? List.of() : series(13, 3), expected, Duration.ofSeconds(1));
        assertThat(reads.get()).isEqualTo(2);
        assertThat(points).hasSize(1);
        assertThat(points.get(0).sum()).isEqualTo(13);
        assertThat(points.get(0).sampleCount()).isEqualTo(3);
    }

    @Test
    void theExactAggregateIsReturnedAfterOneRead() throws Exception {
        JsonNode expected = new ObjectMapper().readTree("{\"Sum\":13,\"SampleCount\":3}");
        AtomicInteger reads = new AtomicInteger();
        List<Datapoint> points = CloudWatchLogsMetricFilterTest.awaitSeries(() -> {
            reads.incrementAndGet();
            return series(13, 3);
        }, expected, Duration.ZERO);
        assertThat(points).hasSize(1);
        assertThat(reads.get()).isEqualTo(1);
    }

    /**
     * A wrong sum, an excess of samples and several series are never the expected aggregate, so the waiter does not
     * return them as complete: it runs to its deadline and reports the last read, where the exact assertions
     * that follow a match would otherwise have been left to name them.
     */
    @Test
    void aWrongSumAnExcessOfSamplesAndSeveralSeriesAreNeverTakenForTheExpectedAggregate() throws Exception {
        JsonNode expected = new ObjectMapper().readTree("{\"Sum\":13,\"SampleCount\":3}");
        List<Datapoint> wrongSum = series(99, 3);
        List<Datapoint> excess = series(20, 4);
        List<Datapoint> several = List.of(wrongSum.get(0), excess.get(0));
        for (List<Datapoint> read : List.of(wrongSum, excess, several)) {
            AtomicInteger reads = new AtomicInteger();
            assertThatThrownBy(() -> CloudWatchLogsMetricFilterTest.awaitSeries(() -> {
                reads.incrementAndGet();
                return read;
            }, expected, Duration.ZERO))
                    .isInstanceOf(AssertionError.class)
                    .hasMessageContaining("timed out waiting for all recorded statistics")
                    .hasMessageContaining("last read:");
            assertThat(reads.get()).isEqualTo(1);
        }
    }

    private static List<Datapoint> series(double sum, double count) {
        return List.of(Datapoint.builder().sum(sum).sampleCount(count).build());
    }
}
