package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.testing.StorageFactories;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

class CloudWatchLogsIndexPolicyStorageTest {
    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String GROUP = "/index/reload";
    private static final String POLICY = "{\"Fields\":[\"RequestId\"],\"FieldsV2\":{\"status\":{\"type\":\"FACET\"}}}";
    @TempDir Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void aPolicyItsTimeAndItsRemovalSurviveARestart(String mode) {
        CloudWatchLogsService.IndexPolicy held;
        try (Services first = open(mode)) {
            first.logs.createLogGroup(GROUP, null, null, REGION);
            first.logs.createLogGroup(GROUP + "-sibling", null, null, REGION);
            held = first.logs.putIndexPolicy(GROUP, POLICY, REGION);
            assertEquals(POLICY, held.policyDocument());
        }
        try (Services second = open(mode)) {
            assertEquals(List.of(held), second.logs.describeIndexPolicies(GROUP, REGION));
            assertTrue(second.logs.describeIndexPolicies(GROUP + "-sibling", REGION).isEmpty());
            second.logs.deleteIndexPolicy(GROUP, REGION);
        }
        try (Services third = open(mode)) {
            assertTrue(third.logs.describeIndexPolicies(GROUP, REGION).isEmpty());
        }
    }

    private Services open(String mode) {
        EmulatorConfig config = StorageFactories.config(directory, ACCOUNT);
        when(config.services().cloudwatchlogs().maxEventsPerQuery()).thenReturn(1000);
        when(config.services().cloudwatchlogs().maxStoredEvents()).thenReturn(1000);
        return new Services(StorageFactories.open(config, mode), config);
    }

    private static final class Services implements AutoCloseable {
        private final StorageFactory factory;
        private final CloudWatchLogsService logs;

        private Services(StorageFactory factory, EmulatorConfig config) {
            this.factory = factory;
            logs = new CloudWatchLogsService(factory, config, new RegionResolver(REGION, ACCOUNT), null, null);
        }

        @Override
        public void close() {
            factory.flushAll();
            factory.shutdownAll();
        }
    }
}
