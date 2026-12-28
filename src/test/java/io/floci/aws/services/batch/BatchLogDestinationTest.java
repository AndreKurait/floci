package io.floci.aws.services.batch;

import io.floci.aws.services.batch.model.BatchContainerProperties;
import io.floci.aws.services.batch.model.BatchJob;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BatchLogDestinationTest {

    private static final BatchLogDestination BATCHS_OWN =
            new BatchLogDestination("/aws/batch/job", "generated", "us-east-1");

    @Test
    void aContainerThatSaysNothingOfItsLogsWritesToBatchsOwnGroup() {
        assertEquals(Optional.of(BATCHS_OWN), destination(null));
        assertEquals(Optional.of(BATCHS_OWN), destination(Map.of("logDriver", "awslogs")));
        assertEquals(Optional.of(BATCHS_OWN), destination(Map.of("logDriver", "awslogs", "options",
                Map.of("awslogs-group", " ", "awslogs-region", "", "awslogs-stream-prefix", ""))));
    }

    @Test
    void theOptionsNameTheGroupTheRegionAndTheStreamsPrefix() {
        assertEquals(Optional.of(new BatchLogDestination("awslogs-mysql", "awslogs-example/default/job-1",
                "eu-west-1")), destination(Map.of("logDriver", "awslogs", "options", Map.of(
                "awslogs-group", "awslogs-mysql", "awslogs-region", "eu-west-1",
                "awslogs-stream-prefix", "awslogs-example"))));
        assertEquals(Optional.of(new BatchLogDestination("awslogs-mysql", "generated", "us-east-1")),
                destination(Map.of("logDriver", "awslogs", "options", Map.of("awslogs-group", "awslogs-mysql"))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"json-file", "splunk", "awsfirelens"})
    void anotherDriverSendsNothingToCloudWatchLogs(String driver) {
        assertEquals(Optional.empty(), destination(Map.of("logDriver", driver, "options",
                Map.of("awslogs-group", "awslogs-mysql"))));
    }

    private static Optional<BatchLogDestination> destination(Map<String, Object> logConfiguration) {
        BatchJob job = new BatchJob();
        job.setRegion("us-east-1");
        BatchContainerProperties container = new BatchContainerProperties();
        container.setLogConfiguration(logConfiguration);
        return BatchLogDestination.of(job, container, "generated", "job-1");
    }
}
